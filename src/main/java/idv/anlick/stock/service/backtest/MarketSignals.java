package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.CloseSignal;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.CheapZone;
import idv.anlick.stock.service.CloseSignalDetector;
import idv.anlick.stock.service.PaperAccount;
import idv.anlick.stock.service.PaperAccount.SignalInfo;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.TradeSignal;
import idv.anlick.stock.service.backtest.BacktestEngine.BuySignal;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 用日 K 重算三種買進訊號，算法比照主程式：
 * <ul>
 *   <li>便宜區（CheapZoneScheduler）：{@link CheapZone#entered}，強度含「同日收盤賣出訊號 −1」。</li>
 *   <li>收盤訊號（DailyCloseAlertScheduler）：{@link CloseSignalDetector#detect} 的買進方向。</li>
 *   <li>觀察買點（PortfolioSignalEvaluator）：{@link CandidateApprox} 的日 K 近似。</li>
 * </ul>
 * 第 D 天收盤判斷只用 (D − 1 年, D] 的日 K，盤中判斷只用 (D − 1 年, D) 的日 K 加上 D 的開高低。
 */
public final class MarketSignals implements BacktestEngine.SignalSource {

    static final LocalTime CLOSE_TIME = LocalTime.of(16, 30);
    static final LocalTime CHEAP_ZONE_TIME = LocalTime.of(16, 31);
    static final LocalTime INTRADAY_TIME = LocalTime.of(9, 30);
    static final String CLOSE_SESSION = "收盤";
    static final String INTRADAY_SESSION = "盤中";

    /** 收盤訊號、便宜區、回檔的參數（application.yml 目前的值）。 */
    public record Rules(CheapZone.Rules cheapZone, int breakoutDays, List<Integer> maPeriods,
                        BigDecimal pullbackAtr) {

        public Rules {
            maPeriods = maPeriods.stream().distinct().sorted().toList();
        }
    }

    private final MarketData market;
    private final EarningsBook earnings;
    private final Rules rules;
    private final Set<String> cheapZone;
    private final Set<String> close;
    private final Set<String> candidate;
    private final Set<String> afterCloseSymbols;

    /**
     * @param cheapZone 便宜區檢查的代號
     * @param close     收盤訊號檢查的代號
     * @param candidate 觀察買點檢查的代號
     */
    public MarketSignals(MarketData market, EarningsBook earnings, Rules rules,
                         Set<String> cheapZone, Set<String> close, Set<String> candidate) {
        this.market = market;
        this.earnings = earnings;
        this.rules = rules;
        this.cheapZone = Set.copyOf(cheapZone);
        this.close = Set.copyOf(close);
        this.candidate = new TreeSet<>(candidate);
        Set<String> union = new TreeSet<>(cheapZone);
        union.addAll(close);
        this.afterCloseSymbols = union;
    }

    @Override
    public List<BuySignal> afterClose(LocalDate day) {
        List<BuySignal> signals = new ArrayList<>();
        for (String symbol : afterCloseSymbols) {
            BarSeries series = market.series(symbol);
            DailyBar today = series == null ? null : series.on(day);
            if (today == null) {
                continue;
            }
            List<DailyBar> window = series.window(day);
            List<CloseSignal> detected = CloseSignalDetector.detect(symbol, window, day, rules.breakoutDays(),
                    rules.maPeriods());
            SignalStrength.Inputs inputs = null;
            BigDecimal price = PaperAccount.money(today.close());
            if (close.contains(symbol)) {
                for (CloseSignal signal : detected) {
                    if (!signal.type().bullish()) {
                        continue;
                    }
                    if (inputs == null) {
                        inputs = inputs(symbol, window, day);
                    }
                    SignalStrength.Result strength = CloseSignalDetector.strength(signal, inputs);
                    signals.add(new BuySignal(symbol, new SignalInfo(TradeSignal.CLOSE, strength.level(),
                            CLOSE_SESSION, day.atTime(CLOSE_TIME), price), null, null));
                }
            }
            if (cheapZone.contains(symbol) && CheapZone.entered(symbol, window, rules.cheapZone())) {
                CheapZone.Reading reading = CheapZone.read(symbol, window, rules.cheapZone()).orElseThrow();
                if (inputs == null) {
                    inputs = inputs(symbol, window, day);
                }
                // 和 CheapZoneScheduler 相同：同一天收盤也出現賣出訊號時扣 1 分
                List<String> sameDaySells = detected.stream()
                        .filter(signal -> !signal.type().bullish())
                        .map(signal -> signal.type().title(signal.period()))
                        .toList();
                SignalStrength.Result strength = CheapZone.strength(reading, inputs, sameDaySells);
                signals.add(new BuySignal(symbol, new SignalInfo(TradeSignal.CHEAP_ZONE, strength.level(),
                        CLOSE_SESSION, day.atTime(CHEAP_ZONE_TIME), price), null, null));
            }
        }
        return signals;
    }

    @Override
    public List<BuySignal> intraday(LocalDate day) {
        List<BuySignal> signals = new ArrayList<>();
        for (String symbol : candidate) {
            BarSeries series = market.series(symbol);
            DailyBar today = series == null ? null : series.on(day);
            if (today == null) {
                continue;
            }
            List<DailyBar> before = series.windowBefore(day);
            CandidateApprox.Levels levels = CandidateApprox.levels(before,
                    market.statsBefore(symbol, day).orElse(null));
            Optional<CandidateApprox.Result> result = CandidateApprox.evaluate(levels, today, rules.pullbackAtr(),
                    earnings.daysUntilWithin(symbol, day, SignalStrength.BUY_EARNINGS_DAYS));
            result.ifPresent(found -> signals.add(new BuySignal(symbol,
                    new SignalInfo(TradeSignal.CANDIDATE, found.strength().level(), INTRADAY_SESSION,
                            day.atTime(INTRADAY_TIME), found.price()),
                    found.price(), found.kind().fillMethod())));
        }
        return signals;
    }

    private SignalStrength.Inputs inputs(String symbol, List<DailyBar> window, LocalDate day) {
        return CloseSignalDetector.strengthInputs(symbol, window,
                earnings.daysUntilWithin(symbol, day, SignalStrength.BUY_EARNINGS_DAYS));
    }
}
