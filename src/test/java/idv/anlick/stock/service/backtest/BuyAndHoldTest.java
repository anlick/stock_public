package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.DailyBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static idv.anlick.stock.service.backtest.BacktestFixtures.CAPITAL;
import static idv.anlick.stock.service.backtest.BacktestFixtures.bar;
import static idv.anlick.stock.service.backtest.BacktestFixtures.d;
import static idv.anlick.stock.service.backtest.BacktestFixtures.day;
import static idv.anlick.stock.service.backtest.BacktestFixtures.market;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 對照組與統計（AC-19、AC-20、AC-21）。 */
class BuyAndHoldTest {

    private static final BigDecimal FEE = d("0.0008");

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(0, d(expected).compareTo(actual), "expected " + expected + " but was " + actual);
    }

    /** 期間的每個交易日一根：第一天開盤 open，最後一天收盤 lastClose，其他天開 = 收 = open。 */
    private static List<DailyBar> series(Period period, String open, String lastClose, int skipFirstDays) {
        List<DailyBar> bars = new ArrayList<>();
        List<LocalDate> days = period.days();
        for (int i = skipFirstDays; i < days.size(); i++) {
            String close = i == days.size() - 1 ? lastClose : open;
            bars.add(bar(days.get(i), open, open, open, close, 1000));
        }
        return bars;
    }

    @Test
    void spyBuysFractionalSharesAtTheFirstOpen() {
        Period period = Period.of(Period.TUNING, day(2025, 3, 3), day(2025, 3, 14));
        BuyAndHold spy = BuyAndHold.run(period, CAPITAL, FEE, List.of("SPY"),
                market(Map.of("SPY", series(period, "100.00", "120.00", 0))));

        assertEquals(0, d("299.7601").compareTo(spy.shares().get("SPY")));
        assertMoney("29976.01", spy.bought());
        assertMoney("23.98", spy.fees());
        assertMoney("0.01", CAPITAL.subtract(spy.bought()).subtract(spy.fees())); // 現金
        assertMoney("29976.02", spy.navs().get(0)); // 第一天收 100
        assertMoney("35971.22", spy.finalNav());

        Summary summary = Summary.ofBenchmark(period, Summary.SPY_GROUP, spy);
        assertMoney("0.1990", summary.totalReturn().setScale(4, java.math.RoundingMode.HALF_UP));
        assertMoney("0", summary.realizedGross());
        assertMoney("5995.20", summary.unrealizedGross()); // 35,971.21 − 29,976.01
        assertTrue(summary.balanced());
        assertNull(summary.trades());
        assertNull(summary.winRate());
        assertNull(summary.longestLosingStreak());
    }

    @Test
    void fillStepsDownWhenRoundingLeavesNegativeCash() {
        BuyAndHold.Fill fill = BuyAndHold.fill(d("100"), d("33.33"), FEE);
        assertTrue(d("100").subtract(fill.amount()).subtract(fill.fee()).signum() >= 0);
        assertEquals(4, fill.shares().scale());
    }

    @Test
    void equalWeightKeepsUnusedAllocationAsCashUntilTheFirstBar() {
        Period period = Period.of(Period.TUNING, day(2025, 3, 3), day(2025, 3, 14));
        Map<String, List<DailyBar>> bars = Map.of(
                "AAA", series(period, "50.00", "60.00", 0),
                "BBB", series(period, "20.00", "10.00", 2));

        BuyAndHold equal = BuyAndHold.run(period, CAPITAL, FEE, List.of("AAA", "BBB"), market(bars));

        assertEquals(0, d("299.7601").compareTo(equal.shares().get("AAA")));
        assertEquals(0, d("749.4004").compareTo(equal.shares().get("BBB")));
        assertMoney("29976.02", equal.bought()); // 14,988.01 × 2
        assertMoney("23.98", equal.fees()); // 11.99 × 2
        // 第 1、2 天 BBB 的 15,000 是現金：0.00 + 15,000 + 299.7601 × 50
        assertMoney("29988.01", equal.navs().get(0));
        assertMoney("25479.61", equal.finalNav()); // 0.00 + 17,985.61 + 7,494.00
        Summary summary = Summary.ofBenchmark(period, Summary.EQUAL_WEIGHT_GROUP, equal);
        assertMoney("-0.1507", summary.totalReturn().setScale(4, java.math.RoundingMode.HALF_UP));
        assertMoney("23.98", summary.fees());
        assertTrue(summary.balanced());
    }

    @Test
    void tradeStatistics() {
        Period period = Period.of(Period.TUNING, day(2021, 1, 4), day(2025, 12, 31));
        List<TradeRow> rows = new ArrayList<>();
        int days = 1;
        for (String pnl : List.of("10.00", "-5.00", "-3.00", "-1.00", "2.00", "-4.00")) {
            rows.add(new TradeRow(period.name(), day(2021, 2, days), "第一組", "AAA", TradeRow.SELL, 1, d("1"),
                    d("1"), d("0"), d("0"), d("1"), null, TradeRow.OPEN, false, "停損", d(pnl), d("0"), days * 2,
                    d(pnl)));
            days++;
        }

        Summary summary = Summary.ofStrategy(period, "第一組", CAPITAL, List.of(d("36000.00")), rows);

        assertEquals(6, summary.trades());
        assertMoney("0.333333", summary.winRate());
        assertMoney("6.00", summary.averageWin());
        assertMoney("-3.25", summary.averageLoss());
        assertEquals(3, summary.longestLosingStreak());
        assertMoney("7.0", summary.averageHoldingDays());
        // 年數 1,822 ÷ 365.25 = 4.9884，(36,000 ÷ 30,000)^(1 ÷ 4.9884) − 1 ≈ 3.72%
        assertEquals(0.0372, summary.annualReturn().doubleValue(), 0.0001);
        assertNull(Summary.annualReturn(CAPITAL, d("31000"), day(2025, 3, 3), day(2025, 3, 3)));

        assertMoney("-0.050000", Summary.maxDrawdown(CAPITAL,
                List.of(d("30300"), d("31000"), d("29450"), d("30500"))));
    }
}
