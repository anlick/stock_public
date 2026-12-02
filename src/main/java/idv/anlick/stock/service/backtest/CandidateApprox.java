package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.model.VolatilityStats;
import idv.anlick.stock.service.PaperAccount;
import idv.anlick.stock.service.SignalStrength;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.List;
import java.util.Optional;

/**
 * 觀察買點（盤中）的日 K 近似：第 D 天只用 D 之前的日 K 算出 20 日高點、ATR、MA20、MA50，
 * 再用 D 的開盤、最高、最低判斷有沒有碰到買點，以及成交價。
 *
 * <ul>
 *   <li>突破 20 日高點：最高 &gt; H20，成交價 = max(開盤, H20)</li>
 *   <li>上升趨勢回檔至 20 日均線：MA20 &gt; MA50、L = MA20 + k × ATR &gt; MA50、最低 ≤ L、開盤 &gt; MA50，
 *       成交價 = min(開盤, L)</li>
 * </ul>
 * 同一檔同一天最多一筆：開盤就符合的那一種優先（突破先於回檔）；都不是開盤就符合時取突破。
 * 強度和 PortfolioSignalEvaluator 相同（基礎 2，不看量、盤中時段）。
 */
public final class CandidateApprox {

    static final int MA_SHORT = 20;
    static final int MA_LONG = 50;

    private CandidateApprox() {
    }

    public enum Kind {
        BREAKOUT("突破 20 日高點", "突破（日 K 近似）"),
        PULLBACK("上升趨勢回檔至 20 日均線", "回檔（日 K 近似）");

        private final String rule;
        private final String fillMethod;

        Kind(String rule, String fillMethod) {
            this.rule = rule;
            this.fillMethod = fillMethod;
        }

        /** 強度依據的規則名稱，和主程式的觀察買點相同。 */
        public String rule() {
            return rule;
        }

        /** 報表「成交方式」。 */
        public String fillMethod() {
            return fillMethod;
        }
    }

    /**
     * D 之前的數字；算不出來的為 null。
     *
     * @param high20 前 20 日最高（{@code VolatilityStats.rangeHigh}）
     */
    public record Levels(BigDecimal high20, BigDecimal atr, BigDecimal ma20, BigDecimal ma50) {
    }

    /** @param price 成交價（已四捨五入到 0.01） */
    public record Result(Kind kind, BigDecimal price, SignalStrength.Result strength) {
    }

    /** 用 D 之前的日 K（舊到新）算 {@link Levels}；stats 是同一段日 K 的波動度，沒有時為 null。 */
    public static Levels levels(List<DailyBar> before, VolatilityStats stats) {
        return new Levels(stats == null ? null : stats.rangeHigh(), stats == null ? null : stats.atr(),
                average(before, MA_SHORT), average(before, MA_LONG));
    }

    /**
     * @param today          D 的日 K（要有開盤價）
     * @param pullbackAtr    stock.portfolio-signal.pullback-atr
     * @param earningsInDays 強度用的財報天數（D 到之後 7 天內最近的財報）；沒有時為 null
     */
    public static Optional<Result> evaluate(Levels levels, DailyBar today, BigDecimal pullbackAtr,
                                            Long earningsInDays) {
        BigDecimal open = today.open();
        if (open == null || levels.atr() == null) {
            // 主程式沒有 ATR 時不判斷觀察買點
            return Optional.empty();
        }
        BigDecimal high20 = levels.high20();
        boolean breakout = high20 != null && today.high().compareTo(high20) > 0;
        boolean breakoutAtOpen = high20 != null && open.compareTo(high20) > 0;

        BigDecimal ma20 = levels.ma20();
        BigDecimal ma50 = levels.ma50();
        BigDecimal line = null;
        boolean pullback = false;
        if (ma20 != null && ma50 != null && ma20.compareTo(ma50) > 0) {
            line = ma20.add(pullbackAtr.multiply(levels.atr()));
            pullback = line.compareTo(ma50) > 0 && today.low().compareTo(line) <= 0 && open.compareTo(ma50) > 0;
        }
        boolean pullbackAtOpen = pullback && open.compareTo(line) <= 0;

        Kind kind;
        BigDecimal price;
        if (breakoutAtOpen) {
            kind = Kind.BREAKOUT;
            price = open;
        } else if (pullbackAtOpen) {
            kind = Kind.PULLBACK;
            price = open;
        } else if (breakout) {
            kind = Kind.BREAKOUT;
            price = open.max(high20);
        } else if (pullback) {
            kind = Kind.PULLBACK;
            price = open.min(line);
        } else {
            return Optional.empty();
        }
        BigDecimal fill = PaperAccount.money(price);
        SignalStrength.Result strength = SignalStrength.score(SignalStrength.Side.BUY, 2, kind.rule(),
                new SignalStrength.Inputs(fill, new SignalStrength.Daily(levels.atr(), ma20, ma50, earningsInDays),
                        MarketSession.REGULAR));
        return Optional.of(new Result(kind, fill, strength));
    }

    /** 最近 period 根收盤的平均（和 VolatilityService.movingAverage 相同）；不足時為 null。 */
    static BigDecimal average(List<DailyBar> bars, int period) {
        if (bars.size() < period) {
            return null;
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = bars.size() - period; i < bars.size(); i++) {
            sum = sum.add(bars.get(i).close());
        }
        return sum.divide(BigDecimal.valueOf(period), MathContext.DECIMAL64);
    }
}
