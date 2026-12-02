package idv.anlick.stock.service.backtest;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * 摘要的一列（一段期間 × 一組或一個對照組）。不適用或沒有資料的欄位為 null。
 *
 * @param totalReturn      期末淨值 ÷ 起始資金 − 1
 * @param annualReturn     (期末 ÷ 起始)^(1 ÷ 年數) − 1，年數 = (迄日 − 起日) 日曆天 ÷ 365.25；起日 = 迄日時為 null
 * @param maxDrawdown      每日收盤淨值算出，最高淨值從起始資金開始（負數）
 * @param trades           賣出筆數（不含期末持有）
 * @param realizedGross    Σ 賣出列（賣出金額 − 這個部位的 Σ 買進金額）
 * @param unrealizedGross  Σ 期末持有（市值 − 這個部位的 Σ 買進金額）
 */
public record Summary(String period, LocalDate start, LocalDate end, String group, BigDecimal capital,
                      BigDecimal finalNav, BigDecimal totalReturn, BigDecimal annualReturn, BigDecimal maxDrawdown,
                      Integer trades, BigDecimal winRate, BigDecimal averageWin, BigDecimal averageLoss,
                      BigDecimal averageHoldingDays, BigDecimal fees, Integer longestLosingStreak,
                      Integer buys, Integer endHoldings, BigDecimal realizedGross, BigDecimal unrealizedGross) {

    public static final String SPY_GROUP = "SPY 買進持有";
    public static final String EQUAL_WEIGHT_GROUP = "等權重買進持有";
    static final int SCALE = 6;

    /** 策略一組的摘要。 */
    public static Summary ofStrategy(Period period, String group, BigDecimal capital, List<BigDecimal> navs,
                                     List<TradeRow> rows) {
        List<TradeRow> sells = rows.stream().filter(TradeRow::isSell).toList();
        List<TradeRow> ends = rows.stream().filter(TradeRow::isEndHolding).toList();
        List<BigDecimal> pnls = sells.stream().map(TradeRow::pnl).toList();
        BigDecimal finalNav = navs.isEmpty() ? capital : navs.get(navs.size() - 1);
        BigDecimal fees = rows.stream().filter(row -> !row.isEndHolding()).map(TradeRow::fee)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        List<BigDecimal> wins = pnls.stream().filter(pnl -> pnl.signum() > 0).toList();
        List<BigDecimal> losses = pnls.stream().filter(pnl -> pnl.signum() < 0).toList();
        return new Summary(period.name(), period.start(), period.end(), group, capital, finalNav,
                totalReturn(capital, finalNav), annualReturn(capital, finalNav, period.start(), period.end()),
                maxDrawdown(capital, navs), sells.size(),
                sells.isEmpty() ? null : ratio(BigDecimal.valueOf(wins.size()), BigDecimal.valueOf(sells.size())),
                average(wins), average(losses),
                average(sells.stream().map(row -> BigDecimal.valueOf(row.holdingDays())).toList()),
                fees, longestLosingStreak(pnls), (int) rows.stream().filter(TradeRow::isBuy).count(), ends.size(),
                sells.stream().map(TradeRow::grossPnl).reduce(BigDecimal.ZERO, BigDecimal::add),
                ends.stream().map(TradeRow::grossPnl).reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    /** 對照組的摘要：交易筆數、勝率、平均賺賠、平均持有天數、最長連虧不適用，留空。 */
    public static Summary ofBenchmark(Period period, String group, BuyAndHold result) {
        BigDecimal capital = result.capital();
        BigDecimal finalNav = result.finalNav();
        return new Summary(period.name(), period.start(), period.end(), group, capital, finalNav,
                totalReturn(capital, finalNav), annualReturn(capital, finalNav, period.start(), period.end()),
                maxDrawdown(capital, result.navs()), null, null, null, null, null, result.fees(), null,
                result.shares().size(), result.shares().size(), BigDecimal.ZERO.setScale(2),
                result.unrealizedGross());
    }

    /** 沒有資料的對照組（例如 SPY 抓不到）：只有期間、日期、組別。 */
    public static Summary empty(Period period, String group) {
        return new Summary(period.name(), period.start(), period.end(), group, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null);
    }

    /** 起始資金 + 已實現（未扣）+ 未實現（未扣）− 手續費合計 = 期末淨值。 */
    public boolean balanced() {
        return capital.add(realizedGross).add(unrealizedGross).subtract(fees).compareTo(finalNav) == 0;
    }

    static BigDecimal totalReturn(BigDecimal capital, BigDecimal finalNav) {
        return ratio(finalNav, capital).subtract(BigDecimal.ONE);
    }

    static BigDecimal annualReturn(BigDecimal capital, BigDecimal finalNav, LocalDate start, LocalDate end) {
        long days = ChronoUnit.DAYS.between(start, end);
        if (days <= 0 || capital.signum() <= 0 || finalNav.signum() <= 0) {
            return null;
        }
        double years = days / 365.25;
        double value = Math.pow(finalNav.doubleValue() / capital.doubleValue(), 1 / years) - 1;
        return BigDecimal.valueOf(value).setScale(SCALE, RoundingMode.HALF_UP);
    }

    /** 最大回撤：最高淨值從起始資金開始，取 (淨值 − 最高) ÷ 最高 的最小值；沒有回撤時為 0。 */
    static BigDecimal maxDrawdown(BigDecimal capital, List<BigDecimal> navs) {
        BigDecimal peak = capital;
        BigDecimal worst = BigDecimal.ZERO.setScale(SCALE);
        for (BigDecimal nav : navs) {
            peak = peak.max(nav);
            BigDecimal drawdown = nav.subtract(peak).divide(peak, SCALE, RoundingMode.HALF_UP);
            worst = worst.min(drawdown);
        }
        return worst;
    }

    /** 依賣出先後，連續損益 &lt; 0 的最多筆數；損益 ≥ 0 會中斷連虧。 */
    static int longestLosingStreak(List<BigDecimal> pnls) {
        int longest = 0;
        int current = 0;
        for (BigDecimal pnl : pnls) {
            current = pnl.signum() < 0 ? current + 1 : 0;
            longest = Math.max(longest, current);
        }
        return longest;
    }

    static BigDecimal average(List<BigDecimal> values) {
        if (values.isEmpty()) {
            return null;
        }
        return values.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(values.size()), 2, RoundingMode.HALF_UP);
    }

    static BigDecimal ratio(BigDecimal numerator, BigDecimal denominator) {
        return numerator.divide(denominator, MathContext.DECIMAL64).setScale(SCALE, RoundingMode.HALF_UP);
    }
}
