package idv.anlick.stock.service;

import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.service.PaperAccount.Decision;
import idv.anlick.stock.service.PaperAccount.ExitReason;
import idv.anlick.stock.service.PaperAccount.NavRow;
import idv.anlick.stock.service.PaperAccount.Position;
import idv.anlick.stock.service.PaperAccount.SignalInfo;
import idv.anlick.stock.service.PaperAccount.SkipReason;
import idv.anlick.stock.service.PaperAccount.Trade;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaperAccountTest {

    static final LocalDate DEC_1 = LocalDate.of(2026, 12, 1);
    static final BigDecimal ATR = new BigDecimal("1.20");
    static final PaperSettings FIRST = PaperSettings.defaults(PaperGroup.FIRST);
    static final PaperSettings SECOND = PaperSettings.defaults(PaperGroup.SECOND);
    static final SignalInfo SIGNAL = new SignalInfo("觀察買點", 2, "盤中",
            LocalDateTime.of(2026, 12, 1, 11, 0), new BigDecimal("37.32"));

    static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(0, d(expected).compareTo(actual), () -> "expected " + expected + " but was " + actual);
    }

    /** 30,000 開戶，兩組在 12/01 都以 37.32 買進 NKE（AC-8）。 */
    static PaperAccount accountWithNke() {
        PaperAccount account = PaperAccount.open(d("30000"), DEC_1);
        for (PaperGroup group : PaperGroup.values()) {
            PaperSettings settings = PaperSettings.defaults(group);
            Decision decision = account.decide(group, settings, "NKE", DEC_1, d("37.32"), d("30000"), null, ATR);
            account.buy(group, "NKE", decision, d("37.32"), DEC_1, LocalDateTime.of(2026, 12, 1, 11, 0), SIGNAL);
        }
        return account;
    }

    /** 第一組現金 cash、持有 positions 的帳戶（現金由一筆 11/02 的交易帶入）。 */
    static PaperAccount accountWith(String cash, Position... positions) {
        Trade seed = new Trade(LocalDate.of(2026, 11, 2), null, PaperGroup.FIRST, "SEED", PaperAccount.Action.BUY,
                1, d("1"), d("1"), d("0"), d(cash), d("1"), null, null, null, null, null, null);
        Map<PaperGroup, List<Position>> held = new EnumMap<>(PaperGroup.class);
        held.put(PaperGroup.FIRST, List.of(positions));
        held.put(PaperGroup.SECOND, List.of());
        return PaperAccount.restore(d("30000"), LocalDate.of(2026, 11, 2), List.of(), List.of(seed), List.of(),
                List.of(), held);
    }

    static Position position(String symbol, long shares, String averageCost) {
        BigDecimal cost = d(averageCost).multiply(BigDecimal.valueOf(shares));
        return new Position(symbol, shares, d(averageCost), cost, LocalDate.of(2026, 11, 2),
                LocalDate.of(2026, 11, 2), false, false, SIGNAL, d(averageCost), null);
    }

    @Test
    void newPositionSizeFeeAndLines() {
        // AC-8
        PaperAccount account = accountWithNke();

        for (PaperGroup group : PaperGroup.values()) {
            Trade trade = account.trades().get(group.ordinal());
            assertEquals(80, trade.shares());
            assertMoney("2985.60", trade.amount());
            assertMoney("2.39", trade.fee());
            assertMoney("27012.01", trade.cashAfter());
            assertMoney("27012.01", account.cash(group));
            assertEquals(d("37.3200"), account.position(group, "NKE").averageCost());
            assertMoney("2987.99", account.position(group, "NKE").cost());
        }
        Position nke = account.position(PaperGroup.FIRST, "NKE");
        assertMoney("38.6262", FIRST.takeProfitLine(nke.averageCost(), null).orElseThrow());
        assertMoney("34.7076", FIRST.stopLine(nke.averageCost(), null).orElseThrow());
        assertMoney("39.12", SECOND.takeProfitLine(nke.averageCost(), ATR).orElseThrow());
        assertMoney("34.92", SECOND.stopLine(nke.averageCost(), ATR).orElseThrow());
    }

    @Test
    void preMarketPriceSizing() {
        // AC-12：floor(3,000 ÷ 37.10) = 80
        PaperAccount account = PaperAccount.open(d("30000"), DEC_1);
        Decision decision = account.decide(PaperGroup.FIRST, FIRST, "NKE", DEC_1, d("37.10"), d("30000"), null, null);

        assertEquals(80, decision.shares());
        assertMoney("2968.00", decision.amount());
        assertMoney("2.37", decision.fee());
    }

    @Test
    void addOnUsesTheSingleNameCapAndOnlyOnce() {
        // AC-13
        PaperAccount account = accountWithNke();
        LocalDate dec7 = LocalDate.of(2026, 12, 7);
        BigDecimal nav = account.nav(PaperGroup.FIRST, Map.of("NKE", d("35.00")));
        assertMoney("29812.01", nav);

        Decision decision = account.decide(PaperGroup.FIRST, FIRST, "NKE", dec7, d("35.00"), nav, null, null);
        assertNull(decision.skip());
        assertTrue(decision.add());
        assertEquals(56, decision.shares());
        Trade trade = account.buy(PaperGroup.FIRST, "NKE", decision, d("35.00"), dec7, dec7.atTime(11, 0), SIGNAL);

        assertEquals(PaperAccount.Action.ADD, trade.action());
        assertMoney("1960.00", trade.amount());
        assertMoney("1.57", trade.fee());
        assertMoney("25050.44", trade.cashAfter());
        Position nke = account.position(PaperGroup.FIRST, "NKE");
        assertEquals(136, nke.shares());
        assertEquals(d("36.3647"), nke.averageCost());
        assertEquals(DEC_1, nke.firstBuyDate());
        assertEquals(dec7, nke.lastBuyDate());
        assertTrue(nke.added());
        assertEquals(d("37.6375"), FIRST.takeProfitLine(nke.averageCost(), null).orElseThrow()
                .setScale(4, java.math.RoundingMode.HALF_UP));
        assertEquals(d("33.8192"), FIRST.stopLine(nke.averageCost(), null).orElseThrow()
                .setScale(4, java.math.RoundingMode.HALF_UP));

        // 之後再有買訊 → 已加碼
        assertEquals(SkipReason.ALREADY_ADDED, account.decide(PaperGroup.FIRST, FIRST, "NKE",
                LocalDate.of(2026, 12, 8), d("34.00"), nav, null, null).skip());
    }

    @Test
    void atLimitDoesNotUseTheAddOn() {
        // AC-14：floor(34,928.00 × 16% ÷ 37.32) = 149 ≤ 400
        PaperAccount account = accountWith("20000", position("NKE", 400, "37.32"));
        BigDecimal nav = account.nav(PaperGroup.FIRST, Map.of("NKE", d("37.32")));
        assertMoney("34928.00", nav);

        assertEquals(SkipReason.AT_LIMIT, account.decide(PaperGroup.FIRST, FIRST, "NKE", DEC_1, d("37.32"), nav,
                null, null).skip());
        assertFalse(account.position(PaperGroup.FIRST, "NKE").added());
        // 價格大跌後上限變寬，仍然可以加碼一次
        Decision later = account.decide(PaperGroup.FIRST, FIRST, "NKE", DEC_1, d("10.00"), nav, null, null);
        assertNull(later.skip());
        assertTrue(later.add());
    }

    @Test
    void maxHoldingsBlocksNewNamesButNotAddOns() {
        // AC-15
        PaperAccount account = accountWith("20000", position("AAA", 10, "100"), position("BBB", 10, "100"),
                position("CCC", 10, "100"), position("DDD", 10, "100"), position("EEE", 10, "100"),
                position("FFF", 10, "100"));
        BigDecimal nav = d("26000");

        assertEquals(SkipReason.FULL, account.decide(PaperGroup.FIRST, FIRST, "NKE", DEC_1, d("37.32"), nav,
                null, null).skip());
        Decision add = account.decide(PaperGroup.FIRST, FIRST, "AAA", DEC_1, d("100"), nav, null, null);
        assertNull(add.skip());
        assertEquals(floor(26000 * 0.16 / 100) - 10, add.shares());
    }

    private static long floor(double value) {
        return (long) Math.floor(value);
    }

    @Test
    void notEnoughCashIsSkippedInsteadOfBuyingFewerShares() {
        // AC-16：80 股需要 2,987.99 > 2,000
        PaperAccount account = accountWith("2000", position("AAA", 280, "100"));

        assertEquals(SkipReason.NO_CASH, account.decide(PaperGroup.FIRST, FIRST, "NKE", DEC_1, d("37.32"),
                d("30000"), null, null).skip());
    }

    @Test
    void zeroSharesIsSkipped() {
        // AC-17
        PaperAccount account = PaperAccount.open(d("30000"), DEC_1);

        assertEquals(SkipReason.ZERO_SHARES, account.decide(PaperGroup.FIRST, FIRST, "BIG", DEC_1, d("3500.00"),
                d("30000"), null, null).skip());
    }

    @Test
    void cooldownCountsTradingDays() {
        // AC-18：週一賣出 → 週一～週四略過，週五可以買
        LocalDate monday = LocalDate.of(2026, 12, 7);
        for (int day = 7; day <= 10; day++) {
            assertTrue(PaperAccount.inCooldown(monday, LocalDate.of(2026, 12, day), 3), "12/" + day);
        }
        assertFalse(PaperAccount.inCooldown(monday, LocalDate.of(2026, 12, 11), 3));
        // 11/25（三）賣出 → 11/27、11/30、12/01 略過，12/02 可以買（11/26 休市）
        LocalDate nov25 = LocalDate.of(2026, 11, 25);
        assertTrue(PaperAccount.inCooldown(nov25, LocalDate.of(2026, 11, 27), 3));
        assertTrue(PaperAccount.inCooldown(nov25, LocalDate.of(2026, 11, 30), 3));
        assertTrue(PaperAccount.inCooldown(nov25, DEC_1, 3));
        assertFalse(PaperAccount.inCooldown(nov25, LocalDate.of(2026, 12, 2), 3));

        // 帳戶裡：12/07 賣出後的買訊 → 冷卻中
        PaperAccount account = accountWithNke();
        account.sell(PaperGroup.FIRST, "NKE", d("36.00"), FIRST.feeRate(), monday, monday.atTime(11, 0),
                ExitReason.STOP, null);
        assertEquals(SkipReason.COOLDOWN, account.decide(PaperGroup.FIRST, FIRST, "NKE",
                LocalDate.of(2026, 12, 10), d("36"), d("30000"), null, null).skip());
        assertNull(account.decide(PaperGroup.FIRST, FIRST, "NKE", LocalDate.of(2026, 12, 11), d("36"),
                d("30000"), null, null).skip());
    }

    @Test
    void earningsWithinNDaysOfTheFillDateBlocksTheBuy() {
        // AC-19：成交日 12/02
        PaperAccount account = PaperAccount.open(d("30000"), DEC_1);
        LocalDate dec2 = LocalDate.of(2026, 12, 2);

        assertEquals(SkipReason.EARNINGS, decide(account, dec2, LocalDate.of(2026, 12, 16)).skip());
        assertNull(decide(account, dec2, LocalDate.of(2026, 12, 17)).skip());
        assertEquals(SkipReason.EARNINGS, decide(account, dec2, dec2).skip());
        assertNull(decide(account, dec2, null).skip());
    }

    private static Decision decide(PaperAccount account, LocalDate fillDate, LocalDate earnings) {
        return account.decide(PaperGroup.FIRST, FIRST, "NKE", fillDate, d("37.32"), d("30000"), earnings, null);
    }

    @Test
    void secondBuyOnTheSameDayIsSkippedAndAtrIsRequiredOnlyForAtrGroups() {
        // AC-20
        PaperAccount account = accountWithNke();
        assertEquals(SkipReason.SAME_DAY, account.decide(PaperGroup.FIRST, FIRST, "NKE", DEC_1, d("37"),
                d("30000"), null, null).skip());
        assertNull(account.decide(PaperGroup.FIRST, FIRST, "NKE", LocalDate.of(2026, 12, 2), d("37"),
                d("30000"), null, null).skip());

        // AC-21：查不到 ATR → 只有 ×ATR 的第二組略過
        PaperAccount fresh = PaperAccount.open(d("30000"), DEC_1);
        assertEquals(SkipReason.NO_ATR, fresh.decide(PaperGroup.SECOND, SECOND, "XYZ", DEC_1, d("10"),
                d("30000"), null, null).skip());
        assertNull(fresh.decide(PaperGroup.FIRST, FIRST, "XYZ", DEC_1, d("10"), d("30000"), null, null).skip());
    }

    @Test
    void takeProfitAndStopBoundaries() {
        // AC-23
        Position first = accountWithNke().position(PaperGroup.FIRST, "NKE");
        LocalDate dec3 = LocalDate.of(2026, 12, 3);
        assertEquals(Optional.empty(), exit(first, FIRST, "38.62", dec3));
        assertEquals(Optional.of(ExitReason.TAKE_PROFIT), exit(first, FIRST, "38.63", dec3));
        assertEquals(Optional.empty(), exit(first, FIRST, "34.71", dec3));
        assertEquals(Optional.of(ExitReason.STOP), exit(first, FIRST, "34.70", dec3));

        Position second = accountWithNke().position(PaperGroup.SECOND, "NKE");
        assertEquals(Optional.empty(), exit(second, SECOND, "39.11", dec3));
        assertEquals(Optional.of(ExitReason.TAKE_PROFIT), exit(second, SECOND, "39.12", dec3));
        assertEquals(Optional.empty(), exit(second, SECOND, "34.93", dec3));
        assertEquals(Optional.of(ExitReason.STOP), exit(second, SECOND, "34.92", dec3));
    }

    private static Optional<ExitReason> exit(Position position, PaperSettings settings, String price,
                                             LocalDate today) {
        return PaperAccount.exitReason(position, settings, d(price), ATR, today, null);
    }

    @Test
    void sellComputesRealizedProfitReturnAndHoldingDays() {
        // AC-25
        PaperAccount account = accountWithNke();
        LocalDate dec3 = LocalDate.of(2026, 12, 3);

        Trade trade = account.sell(PaperGroup.FIRST, "NKE", d("38.70"), FIRST.feeRate(), dec3,
                dec3.atTime(11, 0), ExitReason.TAKE_PROFIT, null);

        assertEquals(80, trade.shares());
        assertMoney("3096.00", trade.amount());
        assertMoney("2.48", trade.fee());
        assertMoney("105.53", trade.realized());
        assertEquals("0.0353", trade.returnRate().setScale(4, java.math.RoundingMode.HALF_UP).toPlainString());
        assertEquals(2, trade.holdingDays());
        assertMoney("30105.53", trade.cashAfter());
        assertMoney("30105.53", account.cash(PaperGroup.FIRST));
        assertEquals(d("37.3200"), trade.averageCost());
        assertEquals(SIGNAL, trade.signal());
        assertNull(account.position(PaperGroup.FIRST, "NKE"));
    }

    @Test
    void stopAtTheLinePriceWhenBothLinesAreHit() {
        // AC-32：記「停損」@ 34.71
        PaperAccount account = accountWithNke();
        LocalDate dec8 = LocalDate.of(2026, 12, 8);

        Trade trade = account.sell(PaperGroup.FIRST, "NKE", PaperAccount.money(d("34.7076")), FIRST.feeRate(),
                dec8, null, ExitReason.STOP, "補算");

        assertMoney("34.71", trade.price());
        assertMoney("-213.41", trade.realized());
        assertEquals("-0.0714", trade.returnRate().setScale(4, java.math.RoundingMode.HALF_UP).toPlainString());
    }

    @Test
    void timeStopChecksOnceOnTheCheckDate() {
        // AC-26
        assertEquals(LocalDate.of(2026, 12, 30), PaperAccount.timeStopDate(LocalDate.of(2026, 12, 2), 28));
        assertEquals(LocalDate.of(2026, 12, 28), PaperAccount.timeStopDate(LocalDate.of(2026, 11, 27), 28));

        Position position = new Position("NKE", 80, d("37.32"), d("2987.99"), LocalDate.of(2026, 12, 2),
                LocalDate.of(2026, 12, 10), true, false, SIGNAL, d("35"), null);
        LocalDate dec29 = LocalDate.of(2026, 12, 29);
        LocalDate dec30 = LocalDate.of(2026, 12, 30);
        assertFalse(PaperAccount.timeStopDue(position, FIRST, dec29));
        assertEquals(Optional.empty(), PaperAccount.exitReason(position, FIRST, d("37.00"), null, dec29, null));
        assertTrue(PaperAccount.timeStopDue(position, FIRST, dec30));
        assertEquals(Optional.of(ExitReason.TIME_STOP),
                PaperAccount.exitReason(position, FIRST, d("37.00"), null, dec30, null));
        // 沒有虧損 → 不賣（呼叫端標記已檢查）
        assertEquals(Optional.empty(), PaperAccount.exitReason(position, FIRST, d("37.50"), null, dec30, null));

        Position checked = new Position("NKE", 80, d("37.32"), d("2987.99"), LocalDate.of(2026, 12, 2),
                LocalDate.of(2026, 12, 2), false, true, SIGNAL, d("37.32"), null);
        assertFalse(PaperAccount.timeStopDue(checked, FIRST, LocalDate.of(2026, 12, 31)));
        assertEquals(Optional.empty(), PaperAccount.exitReason(checked, FIRST, d("37.00"), null,
                LocalDate.of(2026, 12, 31), null));
    }

    @Test
    void earningsExitDateDependsOnTheReportingHour() {
        // AC-27
        LocalDate dec18 = LocalDate.of(2026, 12, 18);
        assertEquals(LocalDate.of(2026, 12, 17), PaperAccount.earningsExitDate(event(dec18, "bmo")));
        assertEquals(dec18, PaperAccount.earningsExitDate(event(dec18, "amc")));
        assertEquals(LocalDate.of(2026, 12, 17), PaperAccount.earningsExitDate(event(dec18, "")));
        assertEquals(LocalDate.of(2026, 12, 17), PaperAccount.earningsExitDate(event(dec18, null)));
        assertEquals(LocalDate.of(2026, 12, 17), PaperAccount.earningsExitDate(event(dec18, "dmh")));
        assertEquals(LocalDate.of(2026, 11, 25),
                PaperAccount.earningsExitDate(event(LocalDate.of(2026, 11, 27), "bmo")));
        assertEquals(dec18, PaperAccount.earningsExitDate(event(LocalDate.of(2026, 12, 21), "bmo")));

        Position nke = accountWithNke().position(PaperGroup.FIRST, "NKE");
        EarningsEvent bmo = event(dec18, "bmo");
        assertEquals(Optional.empty(), exitWith(nke, "37.50", LocalDate.of(2026, 12, 16), bmo));
        assertEquals(Optional.of(ExitReason.EARNINGS), exitWith(nke, "37.50", LocalDate.of(2026, 12, 17), bmo));
        // 錯過出場日、財報還沒公布 → 補賣；已經公布 → 不補
        EarningsEvent amc = event(dec18, "amc");
        assertEquals(Optional.of(ExitReason.EARNINGS), exitWith(nke, "37.50", dec18, amc));
        assertTrue(PaperAccount.published(bmo, dec18));
        assertFalse(PaperAccount.published(amc, dec18));
        assertTrue(PaperAccount.published(amc, LocalDate.of(2026, 12, 21)));
        assertNull(PaperAccount.nextUnpublished(List.of(bmo), dec18));
        assertEquals(amc, PaperAccount.nextUnpublished(List.of(amc), dec18));
    }

    private static Optional<ExitReason> exitWith(Position position, String price, LocalDate today,
                                                 EarningsEvent event) {
        return PaperAccount.exitReason(position, FIRST, d(price), null, today, event);
    }

    private static EarningsEvent event(LocalDate date, String hour) {
        return new EarningsEvent("NKE", date, hour, null);
    }

    @Test
    void stopWinsOverEveryOtherReason() {
        // AC-28：時間停損檢查日當天第一個報價 34.70 → 停損
        Position position = new Position("NKE", 80, d("37.32"), d("2987.99"), LocalDate.of(2026, 12, 2),
                LocalDate.of(2026, 12, 2), false, false, SIGNAL, d("37.32"), null);
        LocalDate dec30 = LocalDate.of(2026, 12, 30);
        EarningsEvent tomorrow = event(LocalDate.of(2026, 12, 31), "bmo");

        assertEquals(Optional.of(ExitReason.STOP),
                PaperAccount.exitReason(position, FIRST, d("34.70"), null, dec30, tomorrow));
        assertEquals(Optional.of(ExitReason.TAKE_PROFIT),
                PaperAccount.exitReason(position, FIRST, d("40.00"), null, dec30, tomorrow));
        assertEquals(Optional.of(ExitReason.EARNINGS),
                PaperAccount.exitReason(position, FIRST, d("37.00"), null, dec30, tomorrow));
        assertEquals(Optional.of(ExitReason.TIME_STOP),
                PaperAccount.exitReason(position, FIRST, d("37.00"), null, dec30, null));
    }

    @Test
    void dailyNavReturnsAndDrawdowns() {
        // AC-38
        PaperAccount account = accountWith("30300");
        List<NavRow> rows = new ArrayList<>();
        String[][] days = {{"2026-12-02", "30300.00"}, {"2026-12-03", "31000.00"}, {"2026-12-04", "29450.00"},
                {"2026-12-07", "30500.00"}};
        for (String[] day : days) {
            account = accountWith(day[1], account);
            rows.add(account.closeDay(PaperGroup.FIRST, LocalDate.parse(day[0]), Map.of(), null));
        }

        assertRow(rows.get(0), "0.0100", "0.0100", "0.0000", "0.0000");
        assertRow(rows.get(1), "0.0231", "0.0333", "0.0000", "0.0000");
        assertRow(rows.get(2), "-0.0500", "-0.0183", "-0.0500", "-0.0500");
        assertRow(rows.get(3), "0.0357", "0.0167", "-0.0161", "-0.0500");
        assertMoney("31000.00", rows.get(3).peak());
        assertMoney("1050.00", rows.get(3).dayPnl());
    }

    /** 沿用 previous 的每日淨值，把第一組現金換成 cash（模擬每天淨值變動）。 */
    private static PaperAccount accountWith(String cash, PaperAccount previous) {
        Trade seed = new Trade(LocalDate.of(2026, 11, 2), null, PaperGroup.FIRST, "SEED", PaperAccount.Action.BUY,
                1, d("1"), d("1"), d("0"), d(cash), d("1"), null, null, null, null, null, null);
        Map<PaperGroup, List<Position>> held = new EnumMap<>(PaperGroup.class);
        held.put(PaperGroup.FIRST, List.of());
        held.put(PaperGroup.SECOND, List.of());
        return PaperAccount.restore(d("30000"), LocalDate.of(2026, 11, 2), List.of(), List.of(seed),
                previous.navRows(), List.of(), held);
    }

    private static void assertRow(NavRow row, String day, String cumulative, String drawdown, String maxDrawdown) {
        assertEquals(day, scale4(row.dayReturn()), row.date() + " 當日報酬");
        assertEquals(cumulative, scale4(row.cumulativeReturn()), row.date() + " 累計報酬");
        assertEquals(drawdown, scale4(row.drawdown()), row.date() + " 回撤");
        assertEquals(maxDrawdown, scale4(row.maxDrawdown()), row.date() + " 最大回撤");
    }

    private static String scale4(BigDecimal value) {
        return value.setScale(4, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    @Test
    void closeDayReplacesTheSameDayAndCountsTodaysTrades() {
        PaperAccount account = accountWithNke();

        account.closeDay(PaperGroup.FIRST, DEC_1, Map.of("NKE", d("37.00")), "補寫");
        NavRow row = account.closeDay(PaperGroup.FIRST, DEC_1, Map.of("NKE", d("38.00")), null);

        assertEquals(1, account.navRows().size());
        assertNull(row.note());
        assertMoney("3040.00", row.holdingsValue());
        assertMoney("30052.01", row.nav());
        assertEquals(1, row.buys());
        assertEquals(0, row.sells());
        assertEquals(1, row.holdings());
        assertMoney("2.39", row.cumulativeFees());
        Position nke = account.position(PaperGroup.FIRST, "NKE");
        assertMoney("38.00", nke.close().close());
        assertMoney("52.01", nke.close().unrealized());
        assertEquals(0, nke.close().holdingDays());
    }
}
