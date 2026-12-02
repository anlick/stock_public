package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.service.PaperAccount;
import idv.anlick.stock.service.PaperAccount.Decision;
import idv.anlick.stock.service.PaperAccount.ExitReason;
import idv.anlick.stock.service.PaperAccount.NavRow;
import idv.anlick.stock.service.PaperAccount.Pending;
import idv.anlick.stock.service.PaperAccount.Position;
import idv.anlick.stock.service.PaperAccount.SignalInfo;
import idv.anlick.stock.service.PaperAccount.SkipReason;
import idv.anlick.stock.service.PaperAccount.Trade;
import idv.anlick.stock.service.PaperGroup;
import idv.anlick.stock.service.PaperSettings;
import idv.anlick.stock.service.TradingCalendar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 回測引擎：一段期間、兩組，逐個交易日照 §2.10 的規則用日 K 模擬買賣。帳戶計算直接用 {@link PaperAccount}。
 *
 * <p>每個交易日 D 的順序（兩組各自做）：
 * <ol>
 *   <li>開盤：前一交易日的待成交，依 {@link Pending#ORDER} 以 D 的開盤價成交。</li>
 *   <li>出場：所有持倉（含剛在開盤買進的）先用開盤價判斷（停損 &gt; 停利 &gt; 財報前出場 &gt; 時間停損），
 *       再看盤中最低 ≤ 停損線 → 停損、最高 ≥ 停利線 → 停利，以線價成交；兩條都碰到當作停損。</li>
 *   <li>盤中：觀察買點（日 K 近似），依強度高 → 代號排序。現金已經反映第 2 步的賣出。</li>
 *   <li>收盤：每日淨值；產生收盤訊號、便宜區訊號，排入待成交（下一個交易日開盤）。</li>
 * </ol>
 * 不做任何 I/O，不發 Telegram。
 */
public final class BacktestEngine {

    private static final Logger log = LoggerFactory.getLogger(BacktestEngine.class);
    private static final LocalTime OPEN_TIME = LocalTime.of(9, 30);

    /**
     * 一則買進訊號。
     *
     * @param fillPrice  觀察買點的成交價（已四捨五入）；收盤後的訊號為 null（隔天開盤才知道）
     * @param fillMethod 觀察買點的成交方式；收盤後的訊號為 null
     */
    public record BuySignal(String symbol, SignalInfo info, BigDecimal fillPrice, String fillMethod) {
    }

    /** 每天的買進訊號，兩組共用。 */
    public interface SignalSource {

        /** D 收盤後的訊號（收盤訊號 16:30、便宜區 16:31），下一個交易日開盤成交。 */
        List<BuySignal> afterClose(LocalDate day);

        /** D 盤中的觀察買點（已經算好成交價）。 */
        List<BuySignal> intraday(LocalDate day);
    }

    /**
     * 一段期間的結果。
     *
     * @param rows 交易明細（依處理順序），最後是期末持有列
     * @param navs 每組每個交易日的收盤淨值，順序同 {@link Period#days()}
     */
    public record PeriodRun(Period period, BigDecimal capital, Map<PaperGroup, PaperSettings> settings,
                            List<TradeRow> rows, Map<PaperGroup, List<BigDecimal>> navs,
                            Map<PaperGroup, SkipStats> skips) {
    }

    private final Period period;
    private final BigDecimal capital;
    private final Map<PaperGroup, PaperSettings> settings;
    private final MarketData market;
    private final EarningsBook earnings;
    private final SignalSource signals;

    private final PaperAccount account;
    private final Map<PaperGroup, List<Pending>> pending = new EnumMap<>(PaperGroup.class);
    /** 每個持倉的 Σ 買進金額（未扣手續費的損益用）。 */
    private final Map<PaperGroup, Map<String, BigDecimal>> buyAmounts = new EnumMap<>(PaperGroup.class);
    private final Map<PaperGroup, SkipStats> skips = new EnumMap<>(PaperGroup.class);
    private final Map<PaperGroup, List<BigDecimal>> navs = new EnumMap<>(PaperGroup.class);
    private final List<TradeRow> rows = new ArrayList<>();

    public BacktestEngine(Period period, BigDecimal capital, Map<PaperGroup, PaperSettings> settings,
                          MarketData market, EarningsBook earnings, SignalSource signals) {
        this.period = period;
        this.capital = PaperAccount.money(capital);
        this.settings = new EnumMap<>(settings);
        this.market = market;
        this.earnings = earnings;
        this.signals = signals;
        this.account = PaperAccount.open(capital, period.start());
        for (PaperGroup group : PaperGroup.values()) {
            pending.put(group, new ArrayList<>());
            buyAmounts.put(group, new HashMap<>());
            skips.put(group, new SkipStats());
            navs.put(group, new ArrayList<>());
        }
    }

    public PeriodRun run() {
        for (LocalDate day : period.days()) {
            for (PaperGroup group : PaperGroup.values()) {
                openFills(group, day);
                exits(group, day);
            }
            List<BuySignal> intraday = signals.intraday(day).stream()
                    .sorted(Comparator.comparingInt((BuySignal signal) -> signal.info().strength()).reversed()
                            .thenComparing(BuySignal::symbol))
                    .toList();
            List<BuySignal> afterClose = signals.afterClose(day);
            for (PaperGroup group : PaperGroup.values()) {
                for (BuySignal signal : intraday) {
                    if (accepts(group, signal)) {
                        tryBuy(group, signal.symbol(), day, signal.fillPrice(), signal.info(), signal.fillMethod());
                    }
                }
                NavRow nav = account.closeDay(group, day, closes(group, day), null);
                navs.get(group).add(nav.nav());
                queue(group, day, afterClose);
            }
        }
        for (PaperGroup group : PaperGroup.values()) {
            endHoldings(group);
            SkipStats stats = skips.get(group);
            log.info("Backtest {} {}: {} buy signal(s), {} source mismatch, {} too weak, {} filled, skipped {}, "
                            + "no bar {}, after period end {}", period.name(), group.label(), stats.signals,
                    stats.sourceMismatch, stats.weak, stats.filled, describe(stats.skips), stats.noBar, stats.endOfPeriod);
        }
        return new PeriodRun(period, capital, settings, List.copyOf(rows), navs, skips);
    }

    // ---- 1. 開盤 ----

    private void openFills(PaperGroup group, LocalDate day) {
        List<Pending> today = pending.get(group).stream()
                .filter(order -> order.fillDate().equals(day))
                .sorted(Pending.ORDER)
                .toList();
        pending.get(group).removeAll(today);
        for (Pending order : today) {
            DailyBar bar = bar(order.symbol(), day);
            if (bar == null) {
                skips.get(group).noBar++;
                log.trace("Backtest {} {} {}: no daily bar on {}; order voided", period.name(), group.label(),
                        order.symbol(), day);
                continue;
            }
            tryBuy(group, order.symbol(), day, PaperAccount.money(open(bar)), order.signal(), TradeRow.NEXT_OPEN);
        }
    }

    // ---- 2. 出場 ----

    private void exits(PaperGroup group, LocalDate day) {
        PaperSettings s = settings.get(group);
        for (Position position : List.copyOf(account.positions(group))) {
            String symbol = position.symbol();
            DailyBar bar = bar(symbol, day);
            if (bar == null) {
                continue;
            }
            BigDecimal atr = market.atrBefore(symbol, day);
            EarningsEvent next = earnings.nextUnpublished(symbol, day);
            BigDecimal open = PaperAccount.money(open(bar));
            Optional<ExitReason> atOpen = PaperAccount.exitReason(position, s, open, atr, day, next);
            if (atOpen.isPresent()) {
                sell(group, symbol, open, day, atOpen.get(), TradeRow.OPEN, false);
                continue;
            }
            if (PaperAccount.timeStopDue(position, s, day)) {
                account.markTimeStopChecked(group, symbol);
            }
            Optional<BigDecimal> stop = s.stopLine(position.averageCost(), atr);
            Optional<BigDecimal> takeProfit = s.takeProfitLine(position.averageCost(), atr);
            if (stop.isPresent() && bar.low().compareTo(stop.get()) <= 0) {
                sell(group, symbol, PaperAccount.money(stop.get()), day, ExitReason.STOP, TradeRow.STOP_LINE, true);
            } else if (takeProfit.isPresent() && bar.high().compareTo(takeProfit.get()) >= 0) {
                sell(group, symbol, PaperAccount.money(takeProfit.get()), day, ExitReason.TAKE_PROFIT,
                        TradeRow.TAKE_PROFIT_LINE, true);
            }
        }
    }

    private void sell(PaperGroup group, String symbol, BigDecimal price, LocalDate day, ExitReason reason,
                      String method, boolean approx) {
        PaperSettings s = settings.get(group);
        Trade trade = account.sell(group, symbol, price, s.feeRate(), day,
                approx ? null : day.atTime(OPEN_TIME), reason, null);
        BigDecimal bought = buyAmounts.get(group).remove(symbol);
        rows.add(new TradeRow(period.name(), day, group.label(), symbol, TradeRow.SELL, trade.shares(), price,
                trade.amount(), trade.fee(), trade.cashAfter(), trade.averageCost(), trade.signal(), method, approx,
                trade.exitReason(), trade.realized(), trade.returnRate(), trade.holdingDays(),
                trade.amount().subtract(bought)));
        log.trace("Backtest {} {} sold {} on {} @ {} ({})", period.name(), group.label(), symbol, day, price,
                reason.label());
    }

    // ---- 3. 盤中、成交前檢查 ----

    /** 來源與強度：不符的計入略過統計，符合的是候選。 */
    private boolean accepts(PaperGroup group, BuySignal signal) {
        PaperSettings s = settings.get(group);
        SkipStats stats = skips.get(group);
        stats.signals++;
        if (!s.sources().contains(signal.info().source())) {
            stats.sourceMismatch++;
            return false;
        }
        if (signal.info().strength() < s.minStrength()) {
            stats.weak++;
            return false;
        }
        stats.candidates++;
        return true;
    }

    private void tryBuy(PaperGroup group, String symbol, LocalDate day, BigDecimal price, SignalInfo signal,
                        String method) {
        PaperSettings s = settings.get(group);
        Decision decision = account.decide(group, s, symbol, day, price, intradayNav(group, day),
                earnings.nextOnOrAfter(symbol, day), market.atrBefore(symbol, day));
        if (decision.skip() != null) {
            skips.get(group).skips.merge(decision.skip(), 1, Integer::sum);
            log.trace("Backtest {} {} skipped {} on {}: {}", period.name(), group.label(), symbol, day,
                    decision.skip().label());
            return;
        }
        Trade trade = account.buy(group, symbol, decision, price, day, day.atTime(OPEN_TIME), signal);
        buyAmounts.get(group).merge(symbol, trade.amount(), BigDecimal::add);
        skips.get(group).filled++;
        rows.add(new TradeRow(period.name(), day, group.label(), symbol,
                decision.add() ? TradeRow.ADD : TradeRow.BUY, trade.shares(), price, trade.amount(), trade.fee(),
                trade.cashAfter(), trade.averageCost(), signal, method, true, null, null, null, null, null));
    }

    /** 盤中淨值 = 現金 + Σ（持股數 × 該檔 D 的開盤價）；D 沒有日 K 時用最近一根的收盤。 */
    private BigDecimal intradayNav(PaperGroup group, LocalDate day) {
        Map<String, BigDecimal> prices = new HashMap<>();
        for (Position position : account.positions(group)) {
            DailyBar bar = bar(position.symbol(), day);
            if (bar != null) {
                prices.put(position.symbol(), PaperAccount.money(open(bar)));
            } else {
                DailyBar last = lastOnOrBefore(position.symbol(), day);
                if (last != null) {
                    prices.put(position.symbol(), last.close());
                }
            }
        }
        return account.nav(group, prices);
    }

    // ---- 4. 收盤 ----

    private Map<String, BigDecimal> closes(PaperGroup group, LocalDate day) {
        Map<String, BigDecimal> closes = new HashMap<>();
        for (Position position : account.positions(group)) {
            DailyBar last = lastOnOrBefore(position.symbol(), day);
            if (last != null) {
                closes.put(position.symbol(), last.close());
            }
        }
        return closes;
    }

    private void queue(PaperGroup group, LocalDate day, List<BuySignal> afterClose) {
        LocalDate fillDate = TradingCalendar.next(day);
        for (BuySignal signal : afterClose) {
            if (!accepts(group, signal)) {
                continue;
            }
            if (fillDate.isAfter(period.end())) {
                skips.get(group).endOfPeriod++;
                continue;
            }
            pending.get(group).add(new Pending(day, signal.symbol(), signal.info(), fillDate));
        }
    }

    // ---- 期末 ----

    /** 期末仍持有的部位：以最後一個交易日的收盤計價，不賣出、不收賣出手續費。 */
    private void endHoldings(PaperGroup group) {
        LocalDate last = period.end();
        BigDecimal cash = account.cash(group);
        for (Position position : account.positions(group)) {
            PaperAccount.CloseSnapshot close = position.close();
            BigDecimal price = close.close();
            BigDecimal marketValue = close.marketValue();
            BigDecimal pnl = marketValue.subtract(position.cost());
            BigDecimal bought = buyAmounts.get(group).getOrDefault(position.symbol(), BigDecimal.ZERO);
            rows.add(new TradeRow(period.name(), last, group.label(), position.symbol(), TradeRow.END_HOLDING,
                    position.shares(), price, marketValue, BigDecimal.ZERO.setScale(2), cash,
                    position.averageCost(), position.firstSignal(), TradeRow.END_CLOSE, false, null, pnl,
                    close.returnRate(), (int) ChronoUnit.DAYS.between(position.firstBuyDate(), last),
                    marketValue.subtract(bought)));
        }
    }

    // ---- 資料 ----

    private DailyBar bar(String symbol, LocalDate day) {
        BarSeries series = market.series(symbol);
        return series == null ? null : series.on(day);
    }

    private DailyBar lastOnOrBefore(String symbol, LocalDate day) {
        BarSeries series = market.series(symbol);
        return series == null ? null : series.lastOnOrBefore(day);
    }

    /** 開盤價；日 K 沒有開盤價時用收盤（快取或來源缺資料，正常不會發生）。 */
    private static BigDecimal open(DailyBar bar) {
        return bar.open() != null ? bar.open() : bar.close();
    }

    /** 測試用：目前的帳戶。 */
    PaperAccount account() {
        return account;
    }

    static String describe(Map<SkipReason, Integer> counts) {
        return counts.entrySet().stream()
                .map(entry -> entry.getKey().label() + " " + entry.getValue())
                .collect(Collectors.joining("、"));
    }
}
