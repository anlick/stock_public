package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerCalculator.CashFlowMonth;
import idv.anlick.stock.service.ledger.LedgerCalculator.DashboardResult;
import idv.anlick.stock.service.ledger.LedgerCalculator.HoldingResult;
import idv.anlick.stock.service.ledger.LedgerCalculator.PerformanceMonth;
import idv.anlick.stock.service.ledger.LedgerCalculator.Result;
import idv.anlick.stock.service.ledger.LedgerCalculator.TransactionResult;
import idv.anlick.stock.service.ledger.LedgerData.DailyAsset;
import idv.anlick.stock.service.ledger.LedgerData.MonthlyAsset;
import idv.anlick.stock.service.ledger.LedgerData.Setting;
import idv.anlick.stock.service.ledger.LedgerData.Stock;
import idv.anlick.stock.service.ledger.LedgerData.Transaction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 帳本的純計算（AC-1～AC-8、AC-17A 的 Java 部分）。全部是虛構資料。 */
class LedgerCalculatorTest {

    private static final double DELTA = 1e-6;
    private static final Map<String, Double> LIVE = Map.of("AAA", 13.0, "BBB", 20.0);

    private static final List<Transaction> COMMON = List.of(
            tx("2026-01-02", "DEPOSIT", null, null, null, 10000.0, null, null),
            tx("2026-01-05", "BUY", "AAA", 100.0, 10.0, null, 1.0, null),
            tx("2026-01-12", "BUY", "AAA", 50.0, 12.0, null, 0.6, null),
            tx("2026-01-20", "SELL", "AAA", 60.0, 13.0, null, 0.78, 0.02),
            tx("2026-02-03", "DIVIDEND", "AAA", null, null, 9.0, null, 2.7),
            tx("2026-02-10", "BUY", "BBB", 10.5, 20.0, null, 0.21, null),
            tx("2026-02-17", "WITHDRAW", null, null, null, 500.0, null, null),
            tx("2026-02-20", "FEE", null, null, null, 5.0, null, null),
            tx("2026-02-23", "TAX", null, null, null, -3.0, null, null),
            tx("2026-02-25", "INTEREST", null, null, null, 1.5, null, null),
            tx("2026-03-02", "BUY", "CCC", 10.0, 5.0, null, 0.05, null),
            tx("2026-03-03", "SELL", "CCC", 10.0, 6.0, null, 0.06, null),
            tx("2026-03-05", "SELL", "BBB", 10.5, 22.0, null, 0.231, null));

    private static final List<Stock> STOCKS = List.of(new Stock("AAA", 0.6, null), new Stock("BBB", 0.4, 21.0));
    private static final List<MonthlyAsset> MONTHLY = List.of(new MonthlyAsset(YearMonth.of(2026, 1), 10200.0),
            new MonthlyAsset(YearMonth.of(2026, 2), 9800.0));

    private static Transaction tx(String date, String type, String ticker, Double shares, Double price, Double amount,
                                  Double fee, Double tax) {
        return new Transaction(LocalDate.parse(date), type, ticker, shares, price, amount, fee, tax);
    }

    private static List<Setting> settings(Double manualRate, LocalDate start) {
        return List.of(new Setting("USD/TWD 目前匯率", 31.0), new Setting("USD/TWD 手動匯率", manualRate),
                new Setting("績效起始月份", start), new Setting("手續費率（單邊）", 0.001));
    }

    private static LedgerData data(List<Transaction> transactions, List<Stock> stocks, List<DailyAsset> daily,
                                   List<MonthlyAsset> monthly) {
        return new LedgerData(transactions, stocks, settings(32.0, LocalDate.of(2026, 1, 1)), daily, monthly);
    }

    private static Result common() {
        return LedgerCalculator.calculate(data(COMMON, STOCKS, List.of(), MONTHLY), LIVE);
    }

    private static List<TransactionResult> transactions(Transaction... rows) {
        return LedgerCalculator.calculate(data(List.of(rows), STOCKS, List.of(), List.of()), LIVE).transactions();
    }

    private static void near(Double expected, Double actual) {
        if (expected == null) {
            assertNull(actual);
        } else {
            assertEquals(expected, actual, DELTA);
        }
    }

    @Test
    @DisplayName("AC-1：13 筆交易的計算欄位")
    void transactionColumns() {
        double avg = 10.677333333;
        // 股數變動、交易前股數、交易前均價、交易後均價、交易後股數、已實現損益、現金流
        Double[][] expected = {
                {0.0, 0.0, 0.0, null, 0.0, 0.0, 10000.0},
                {100.0, 0.0, 0.0, 10.01, 100.0, 0.0, -1001.0},
                {50.0, 100.0, 10.01, avg, 150.0, 0.0, -600.6},
                {-60.0, 150.0, avg, avg, 90.0, 138.56, 779.2},
                {0.0, 90.0, avg, avg, 90.0, 0.0, 6.3},
                {10.5, 0.0, 0.0, 20.02, 10.5, 0.0, -210.21},
                {0.0, null, null, null, null, 0.0, -500.0},
                {0.0, null, null, null, null, 0.0, -5.0},
                {0.0, null, null, null, null, 0.0, -3.0},
                {0.0, null, null, null, null, 0.0, 1.5},
                {10.0, 0.0, 0.0, 5.005, 10.0, 0.0, -50.05},
                {-10.0, 10.0, 5.005, 0.0, 0.0, 9.89, 59.94},
                {-10.5, 10.5, 20.02, 0.0, 0.0, 20.559, 230.769}};
        List<TransactionResult> results = common().transactions();
        assertEquals(expected.length, results.size());
        for (int i = 0; i < expected.length; i++) {
            TransactionResult r = results.get(i);
            near(expected[i][0], r.sharesChange());
            near(expected[i][1], r.sharesBefore());
            near(expected[i][2], r.averageBefore());
            near(expected[i][3], r.averageAfter());
            near(expected[i][4], r.sharesAfter());
            near(expected[i][5], r.realized());
            near(expected[i][6], r.cashFlow());
            assertNull(r.check());
        }
    }

    private static void assertHolding(HoldingResult h, Double... expected) {
        Double[] actual = {h.shares(), h.averageCost(), h.price(), h.costBasis(), h.marketValue(), h.unrealized(),
                h.netUnrealized(), h.unrealizedReturn(), h.realized(), h.dividends(), h.totalProfit(), h.allocation(),
                h.allocationGap(), h.marketValueTwd()};
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            near(expected[i], actual[i]);
        }
    }

    @Test
    @DisplayName("AC-2：持股只有清單裡的兩檔，手動價格優先")
    void holdings() {
        List<HoldingResult> holdings = common().holdings();

        assertEquals(List.of("AAA", "BBB"), holdings.stream().map(HoldingResult::ticker).toList());
        assertHolding(holdings.get(0), 90.0, 10.677333333, 13.0, 960.96, 1170.0, 209.04, 207.87, 0.217532468, 138.56,
                6.3, 353.9, 1.0, 0.4, 37440.0);
        assertHolding(holdings.get(1), 0.0, 0.0, 21.0, 0.0, 0.0, 0.0, 0.0, 0.0, 20.559, 0.0, 20.559, 0.0, -0.4, 0.0);
    }

    private static void assertDashboard(DashboardResult d, Double... expected) {
        Double[] actual = {d.marketValue(), d.cash(), d.totalUsd(), d.netDeposits(), d.totalProfit(), d.totalReturn(),
                d.unrealized(), d.realized(), d.dividends(), d.effectiveRate(), d.totalTwd()};
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            near(expected[i], actual[i]);
        }
    }

    private static final Double[] DASHBOARD = {1170.0, 8707.849, 9877.849, 9500.0, 377.849, 0.039773579, 209.04,
            159.119, 6.3, 32.0, 316091.168};

    @Test
    @DisplayName("AC-3：Dashboard、有效匯率、沒有交易")
    void dashboard() {
        assertDashboard(common().dashboard(), DASHBOARD);

        LedgerData currentRate = new LedgerData(COMMON, STOCKS, settings(null, null), List.of(), List.of());
        assertEquals(31, LedgerCalculator.calculate(currentRate, LIVE).dashboard().effectiveRate());

        Result empty = LedgerCalculator.calculate(data(List.of(), STOCKS, List.of(), List.of()), LIVE);
        assertDashboard(empty.dashboard(), 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 32.0, 0.0);
        assertEquals(0.0, empty.holdings().get(0).allocation());
    }

    private static void assertMonth(CashFlowMonth m, String month, double... expected) {
        assertEquals(YearMonth.parse(month), m.month());
        double[] actual = {m.deposits(), m.withdrawals(), m.buys(), m.sells(), m.dividends(), m.costs(), m.net(),
                m.cumulative()};
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], DELTA, month + " #" + i);
        }
    }

    @Test
    @DisplayName("AC-4：每月資金流 24 個月，淨現金流含 INTEREST，起始月份之前不計入累計")
    void cashFlow() {
        List<CashFlowMonth> months = common().cashFlow();

        assertEquals(24, months.size());
        assertMonth(months.get(0), "2026-01", 10000, 0, 1601.6, 779.2, 0, 0, 9177.6, 10000);
        assertMonth(months.get(1), "2026-02", 0, 500, 210.21, 0, 6.3, 8, -710.41, 9500);
        assertMonth(months.get(2), "2026-03", 0, 0, 50.05, 290.709, 0, 0, 240.659, 9500);
        for (int i = 3; i < 24; i++) {
            assertMonth(months.get(i), YearMonth.of(2026, 1).plusMonths(i).toString(), 0, 0, 0, 0, 0, 0, 0, 9500);
        }
        assertEquals(YearMonth.of(2027, 12), months.get(23).month());

        LedgerData later = new LedgerData(COMMON, STOCKS, settings(32.0, LocalDate.of(2026, 2, 1)), List.of(),
                MONTHLY);
        CashFlowMonth first = LedgerCalculator.calculate(later, LIVE).cashFlow().get(0);
        assertEquals(YearMonth.of(2026, 2), first.month());
        assertEquals(-500, first.cumulative(), DELTA);
    }

    private static void assertPerformance(PerformanceMonth m, double net, Double profit, double monthlyReturn) {
        assertEquals(net, m.netDeposits(), DELTA);
        near(profit, m.profit());
        assertEquals(monthlyReturn, m.monthlyReturn(), DELTA);
    }

    @Test
    @DisplayName("AC-5：每月績效；期末空白時投資損益空白、月報酬率是 0")
    void performance() {
        List<PerformanceMonth> months = common().performance();
        assertEquals(24, months.size());
        assertPerformance(months.get(0), 10000, 200.0, 0.02);
        assertPerformance(months.get(1), -500, 100.0, 0.010309278);
        assertPerformance(months.get(2), 0, null, 0);

        List<PerformanceMonth> gap = LedgerCalculator.calculate(data(COMMON, STOCKS, List.of(),
                List.of(new MonthlyAsset(YearMonth.of(2026, 1), 10200.0),
                        new MonthlyAsset(YearMonth.of(2026, 3), 9900.0))), LIVE).performance();
        assertPerformance(gap.get(1), -500, null, 0);
        assertPerformance(gap.get(2), 0, 9900.0, 0);
    }

    private static List<YearMonth> months(List<Transaction> transactions, List<MonthlyAsset> monthly) {
        Result result = LedgerCalculator.calculate(data(transactions, STOCKS, List.of(), monthly), LIVE);
        List<YearMonth> cashFlow = result.cashFlow().stream().map(CashFlowMonth::month).toList();
        assertEquals(cashFlow, result.performance().stream().map(PerformanceMonth::month).toList());
        return cashFlow;
    }

    @Test
    @DisplayName("階段 3 AC-13D：月份數＝24 和「績效起始月份到最後一個有資料的月份」取較大的")
    void monthCount() {
        List<YearMonth> base = months(COMMON, MONTHLY);
        assertEquals(24, base.size());
        assertEquals(YearMonth.of(2026, 1), base.get(0));

        List<MonthlyAsset> later = new ArrayList<>(MONTHLY);
        later.add(new MonthlyAsset(YearMonth.of(2028, 6), 9900.0));
        List<YearMonth> thirty = months(COMMON, later);
        assertEquals(30, thirty.size());
        assertEquals(YearMonth.of(2026, 1), thirty.get(0));
        assertEquals(YearMonth.of(2028, 6), thirty.get(29));
        PerformanceMonth last = LedgerCalculator.calculate(data(COMMON, STOCKS, List.of(), later), LIVE)
                .performance().get(29);
        assertEquals(YearMonth.of(2028, 6), last.month());

        List<Transaction> deposit = new ArrayList<>(COMMON);
        deposit.add(tx("2028-02-15", "DEPOSIT", null, null, null, 1.0, null, null));
        List<YearMonth> twentySix = months(deposit, MONTHLY);
        assertEquals(26, twentySix.size());
        assertEquals(YearMonth.of(2028, 2), twentySix.get(25));
        assertEquals(1, LedgerCalculator.calculate(data(deposit, STOCKS, List.of(), MONTHLY), LIVE).cashFlow()
                .get(25).deposits(), DELTA);

        List<MonthlyAsset> earlier = new ArrayList<>(MONTHLY);
        earlier.add(new MonthlyAsset(YearMonth.of(2025, 12), 9000.0));
        List<YearMonth> before = months(COMMON, earlier);
        assertEquals(24, before.size());
        assertTrue(!before.contains(YearMonth.of(2025, 12)));
    }

    private static TransactionResult sellAfterBuys(int buys, double each, double sold) {
        List<Transaction> rows = new ArrayList<>();
        for (int i = 0; i < buys; i++) {
            rows.add(tx("2026-01-05", "BUY", "AAA", each, 10.0, null, null, null));
        }
        rows.add(tx("2026-01-06", "SELL", "AAA", sold, 12.0, null, null, null));
        return transactions(rows.toArray(Transaction[]::new)).get(buys);
    }

    @Test
    @DisplayName("AC-6：零股的浮點誤差")
    void fractionalShares() {
        // 先確認 double 真的有誤差，測試才有意義
        assertTrue(0.1 + 0.1 + 0.1 - 0.3 > 0);
        TransactionResult leftover = sellAfterBuys(3, 0.1, 0.3);
        assertEquals(0.0, leftover.sharesAfter());
        assertEquals(0.0, leftover.averageAfter());
        assertNull(leftover.check());

        double eight = 0;
        for (int i = 0; i < 8; i++) {
            eight += 0.1;
        }
        assertTrue(eight - 0.8 < 0);
        TransactionResult short8 = sellAfterBuys(8, 0.1, 0.8);
        assertEquals(0.0, short8.sharesAfter());
        assertEquals(0.0, short8.averageAfter());
        assertNull(short8.check());

        TransactionResult real = sellAfterBuys(1, 1, 0.999999);
        assertEquals(0.000001, real.sharesAfter(), 1e-12);
        assertEquals(10.0, real.averageAfter());

        TransactionResult oversold = sellAfterBuys(1, 1, 1.0001);
        assertEquals("⚠ 超賣", oversold.check());
        assertEquals(0.0, oversold.averageAfter());
    }

    @Test
    @DisplayName("AC-7：同一天的先後順序會影響損益")
    void rowOrder() {
        Transaction buy = tx("2026-01-05", "BUY", "AAA", 10.0, 10.0, null, 0.0, null);
        Transaction sell = tx("2026-01-05", "SELL", "AAA", 10.0, 12.0, null, null, null);

        assertEquals(20, transactions(buy, sell).get(1).realized(), DELTA);
        TransactionResult first = transactions(sell, buy).get(0);
        assertEquals("⚠ 超賣", first.check());
        assertEquals(120, first.realized(), DELTA);
    }

    private static List<Double> dailyChanges(DailyAsset... assets) {
        return LedgerCalculator.calculate(data(COMMON, STOCKS, List.of(assets), List.of()), LIVE).dailyChanges();
    }

    @Test
    @DisplayName("AC-8：每日增減扣掉前一筆之後到本筆的出入金")
    void dailyChanges() {
        DailyAsset first = new DailyAsset(LocalDate.of(2026, 2, 13), 10000.0, null);
        DailyAsset second = new DailyAsset(LocalDate.of(2026, 2, 17), 9550.0, -500.0);
        DailyAsset third = new DailyAsset(LocalDate.of(2026, 2, 18), 9600.0, "加碼");

        List<Double> changes = dailyChanges(first, second, third);
        near(null, changes.get(0));
        near(50.0, changes.get(1));
        near(50.0, changes.get(2));

        near(100.0, dailyChanges(first, third).get(1));

        DailyAsset blank = new DailyAsset(LocalDate.of(2026, 2, 16), null, null);
        List<Double> withBlank = dailyChanges(first, second, third, blank);
        near(50.0, withBlank.get(1));
        near(50.0, withBlank.get(2));
        near(null, withBlank.get(3));
    }

    @Test
    @DisplayName("AC-17A：持有中的股票沒有現價時，和市值有關的是 null，其他照常")
    void heldWithoutPrice() {
        Result result = LedgerCalculator.calculate(data(COMMON, STOCKS, List.of(), MONTHLY), Map.of("BBB", 20.0));

        assertHolding(result.holdings().get(0), 90.0, 10.677333333, null, 960.96, null, null, null, null, 138.56, 6.3,
                null, null, null, null);
        assertNull(result.holdings().get(1).allocation());
        assertDashboard(result.dashboard(), null, 8707.849, null, 9500.0, null, null, null, 159.119, 6.3, 32.0, null);
    }

    @Test
    @DisplayName("AC-17A：沒有持股的股票沒有現價時，市值是 0，合計照常")
    void notHeldWithoutPrice() {
        Result result = LedgerCalculator.calculate(data(COMMON, List.of(new Stock("AAA", 0.6, null),
                new Stock("BBB", 0.4, null)), List.of(), MONTHLY), Map.of("AAA", 13.0));

        assertHolding(result.holdings().get(1), 0.0, 0.0, null, 0.0, 0.0, 0.0, 0.0, 0.0, 20.559, 0.0, 20.559, 0.0,
                -0.4, 0.0);
        assertDashboard(result.dashboard(), DASHBOARD);
    }

    @Test
    @DisplayName("手動價格填 0 也算有填；Ticker 去空白、不分大小寫；類型不分大小寫但不去空白")
    void textMatching() {
        assertEquals(0.0, LedgerCalculator.price(new Stock("AAA", null, 0.0), LIVE));

        List<TransactionResult> results = transactions(
                tx("2026-01-05", "buy", " aaa ", 10.0, 10.0, null, null, null),
                tx("2026-01-05", "BUY ", "AAA", 10.0, 10.0, null, null, null),
                tx("2026-01-06", "Sell", "AAA", 4.0, 12.0, null, null, null));
        assertEquals(10, results.get(0).sharesChange());
        assertEquals(0, results.get(1).sharesChange());
        assertEquals(0, results.get(1).cashFlow());
        assertEquals(6, results.get(2).sharesAfter());
        assertEquals(8, results.get(2).realized(), DELTA);
    }

    @Test
    @DisplayName("2a AC-16：買進後合計股數小於 1e-8 時均價是 0，不是極大或極小的數字")
    void averageWhenSharesCancelOut() {
        List<TransactionResult> results = transactions(
                tx("2026-01-05", "BUY", "AAA", 1.0, 10.0, null, null, null),
                tx("2026-01-06", "SELL", "AAA", 1.0001, 10.0, null, null, null),
                tx("2026-01-07", "BUY", "AAA", 0.0001, 10.0, null, null, null));
        assertEquals(LedgerCalculator.OVERSOLD, results.get(1).check());
        assertEquals(0.0, results.get(2).averageAfter());
        assertEquals(0.0, results.get(2).sharesAfter());
    }
}
