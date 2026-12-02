package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.service.PaperAccount;
import idv.anlick.stock.service.PaperAccount.SkipReason;
import idv.anlick.stock.service.PaperGroup;
import idv.anlick.stock.service.PaperSettings;
import idv.anlick.stock.service.TradeSignal;
import idv.anlick.stock.service.backtest.BacktestEngine.PeriodRun;
import idv.anlick.stock.service.backtest.BacktestFixtures.FakeSignals;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static idv.anlick.stock.service.backtest.BacktestFixtures.CAPITAL;
import static idv.anlick.stock.service.backtest.BacktestFixtures.bar;
import static idv.anlick.stock.service.backtest.BacktestFixtures.d;
import static idv.anlick.stock.service.backtest.BacktestFixtures.day;
import static idv.anlick.stock.service.backtest.BacktestFixtures.defaults;
import static idv.anlick.stock.service.backtest.BacktestFixtures.flat;
import static idv.anlick.stock.service.backtest.BacktestFixtures.market;
import static idv.anlick.stock.service.backtest.BacktestFixtures.settings;
import static idv.anlick.stock.service.backtest.BacktestFixtures.with;
import static idv.anlick.stock.service.backtest.BacktestFixtures.withFirst;
import static idv.anlick.stock.service.backtest.BacktestFixtures.without;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 回測引擎：隔日開盤成交、處理順序、停利停損、時間停損、財報、期末持有、帳是平的（AC-9、12～15、18、22、24）。 */
@ExtendWith(OutputCaptureExtension.class)
class BacktestEngineTest {

    private static final String FIRST = PaperGroup.FIRST.label();
    private static final String SECOND = PaperGroup.SECOND.label();
    private static final LocalDate MAR_07 = day(2025, 3, 7);
    private static final LocalDate MAR_10 = day(2025, 3, 10);
    private static final LocalDate MAR_11 = day(2025, 3, 11);

    /** NKE 開 = 收 = 37.32、高低 ±0.60：ATR 剛好 1.20，平常碰不到任何一條線。 */
    private static List<DailyBar> nke() {
        return flat(day(2024, 12, 2), day(2025, 12, 31), "37.32", "0.60");
    }

    /** 價格 p、高低 ±1%：ATR = 2% × p，兩組的線都碰不到。 */
    private static List<DailyBar> flatAt(String price) {
        BigDecimal p = d(price);
        return flat(day(2024, 12, 2), day(2025, 12, 31), price, p.movePointLeft(2).toPlainString());
    }

    private static PeriodRun run(Period period, Map<PaperGroup, PaperSettings> settings,
                                 Map<String, List<DailyBar>> bars, EarningsBook earnings, FakeSignals signals) {
        return new BacktestEngine(period, CAPITAL, settings, market(bars), earnings, signals).run();
    }

    private static Period march() {
        return Period.of(Period.TUNING, day(2025, 3, 3), day(2025, 4, 30));
    }

    /** 部位 P：第一組 2025-03-07 便宜區 NKE 強度 2，3/10 開盤 37.32 買進 80 股。 */
    private static PeriodRun positionP(List<DailyBar> nke) {
        return run(march(), defaults(), Map.of("NKE", nke), EarningsBook.EMPTY,
                new FakeSignals().cheapZone(MAR_07, "NKE", 2, "37.32"));
    }

    private static List<TradeRow> rows(PeriodRun run, String group, Predicate<TradeRow> filter) {
        return run.rows().stream().filter(row -> row.group().equals(group)).filter(filter).toList();
    }

    private static TradeRow onlySell(PeriodRun run, String group) {
        List<TradeRow> sells = rows(run, group, TradeRow::isSell);
        assertEquals(1, sells.size(), sells.toString());
        return sells.get(0);
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(0, d(expected).compareTo(actual), "expected " + expected + " but was " + actual);
    }

    // ---- AC-12 ----

    @Test
    void closeSignalsFillAtTheNextTradingDaysOpen() {
        PeriodRun run = positionP(nke());

        assertTrue(run.rows().stream().noneMatch(row -> row.date().equals(MAR_07)));
        TradeRow buy = rows(run, FIRST, TradeRow::isBuy).get(0);
        assertEquals(MAR_10, buy.date());
        assertEquals(TradeRow.BUY, buy.action());
        assertEquals(80, buy.shares());
        assertMoney("37.32", buy.price());
        assertMoney("2985.60", buy.amount());
        assertMoney("2.39", buy.fee());
        assertMoney("27012.01", buy.cash());
        assertEquals(MAR_07, buy.signal().time().toLocalDate());
        assertEquals(TradeSignal.CHEAP_ZONE, buy.signal().source());
        assertEquals(TradeRow.NEXT_OPEN, buy.method());
        assertTrue(buy.approx());
        // 第二組也成交
        assertEquals(MAR_10, rows(run, SECOND, TradeRow::isBuy).get(0).date());
        assertTrue(run.skips().get(PaperGroup.FIRST).balanced());
    }

    @Test
    void goodFridayIsSkippedWhenFilling() {
        PeriodRun run = run(march(), defaults(), Map.of("NKE", nke()), EarningsBook.EMPTY,
                new FakeSignals().cheapZone(day(2025, 4, 17), "NKE", 2, "37.32"));

        assertEquals(day(2025, 4, 21), rows(run, FIRST, TradeRow::isBuy).get(0).date());
    }

    @Test
    void weakSignalsAndOtherSourcesAreCounted() {
        PeriodRun run = run(march(), defaults(), Map.of("NKE", nke()), EarningsBook.EMPTY,
                new FakeSignals().cheapZone(MAR_07, "NKE", 1, "37.32").closeSignal(MAR_07, "NKE", 3, "37.32"));

        assertTrue(run.rows().isEmpty());
        for (PaperGroup group : PaperGroup.values()) {
            SkipStats stats = run.skips().get(group);
            assertEquals(2, stats.signals());
            assertEquals(1, stats.weak());
            assertEquals(1, stats.sourceMismatch());
            assertEquals(0, stats.candidates());
            assertTrue(stats.balanced());
        }
    }

    @Test
    void closeSignalSourceFillsNextOpenWhenSelected() {
        PaperSettings withClose = settings("0.035", "0.07", "0.10", "0.16", 6, 2,
                List.of(TradeSignal.CHEAP_ZONE, TradeSignal.CANDIDATE, TradeSignal.CLOSE), "0.0008");
        PeriodRun run = run(march(), withFirst(withClose), Map.of("NKE", nke()), EarningsBook.EMPTY,
                new FakeSignals().closeSignal(MAR_07, "NKE", 2, "37.32"));

        TradeRow buy = rows(run, FIRST, TradeRow::isBuy).get(0);
        assertEquals(MAR_10, buy.date());
        assertEquals(TradeSignal.CLOSE, buy.signal().source());
        assertEquals(TradeRow.NEXT_OPEN, buy.method());
        assertEquals(1, run.skips().get(PaperGroup.SECOND).sourceMismatch());
    }

    @Test
    void missingBarOnTheFillDayVoidsTheOrder() {
        PeriodRun run = positionP(without(nke(), MAR_10));

        assertTrue(rows(run, FIRST, row -> true).isEmpty());
        assertEquals(1, run.skips().get(PaperGroup.FIRST).noBar());
        assertEquals(0, run.skips().get(PaperGroup.FIRST).filled());
        assertTrue(run.skips().get(PaperGroup.FIRST).balanced());
    }

    // ---- AC-13 ----

    @Test
    void openFillsComeFirstAndHoldingsLimitApplies(CapturedOutput output) {
        Map<String, List<DailyBar>> bars = new HashMap<>();
        FakeSignals signals = new FakeSignals();
        for (String symbol : List.of("S1", "S2", "S3", "S4", "S5")) {
            bars.put(symbol, flatAt("10.00"));
            signals.candidate(day(2025, 3, 3), symbol, 3, "10.00", CandidateApprox.Kind.BREAKOUT.fillMethod());
        }
        for (String symbol : List.of("AAA", "BBB", "CCC")) {
            bars.put(symbol, flatAt("20.00"));
        }
        signals.cheapZone(MAR_07, "AAA", 3, "20.00").cheapZone(MAR_07, "BBB", 2, "20.00")
                .candidate(MAR_10, "CCC", 3, "20.00", CandidateApprox.Kind.BREAKOUT.fillMethod());

        PeriodRun run = run(march(), defaults(), bars, EarningsBook.EMPTY, signals);

        List<TradeRow> buys = rows(run, FIRST, TradeRow::isBuy);
        assertEquals(6, buys.size());
        assertEquals("AAA", buys.get(5).symbol());
        assertEquals(MAR_10, buys.get(5).date());
        SkipStats stats = run.skips().get(PaperGroup.FIRST);
        assertEquals(2, stats.skipped(SkipReason.FULL)); // BBB、CCC
        assertTrue(stats.balanced());
        // log 的次數和略過統計一致
        assertTrue(output.getAll().contains("檔數已滿 2"), output.getAll());
    }

    @Test
    void sameStrengthPendingOrdersGoBySymbol() {
        Map<String, List<DailyBar>> bars = new HashMap<>();
        FakeSignals signals = new FakeSignals();
        for (String symbol : List.of("S1", "S2", "S3", "S4", "S5")) {
            bars.put(symbol, flatAt("10.00"));
            signals.candidate(day(2025, 3, 3), symbol, 3, "10.00", CandidateApprox.Kind.BREAKOUT.fillMethod());
        }
        bars.put("AAA", flatAt("20.00"));
        bars.put("AAB", flatAt("20.00"));
        signals.cheapZone(MAR_07, "AAB", 2, "20.00").cheapZone(MAR_07, "AAA", 2, "20.00");

        PeriodRun run = run(march(), defaults(), bars, EarningsBook.EMPTY, signals);

        List<TradeRow> buys = rows(run, FIRST, TradeRow::isBuy);
        assertEquals("AAA", buys.get(5).symbol());
        assertEquals(1, run.skips().get(PaperGroup.FIRST).skipped(SkipReason.FULL));
    }

    @Test
    void exitsAreProcessedBeforeCandidatesSoTheCashIsAvailable() {
        // 第一組 6 檔各 4,650（手續費 0）→ 現金 2,100；3/11 S1 盤中停損賣出後，同一天 T1 的觀察買點照常成交
        PaperSettings tight = new PaperSettings(d("0.035"), null, d("0.07"), null, d("0.155"), d("0.20"), 6, 1,
                List.of(TradeSignal.CANDIDATE), 3, 14, 28, d("0"));
        Map<String, List<DailyBar>> bars = new HashMap<>();
        FakeSignals signals = new FakeSignals();
        for (String symbol : List.of("S1", "S2", "S3", "S4", "S5", "S6")) {
            bars.put(symbol, flatAt("10.00"));
            signals.candidate(day(2025, 3, 3), symbol, 2, "10.00", CandidateApprox.Kind.BREAKOUT.fillMethod());
        }
        bars.put("S1", with(bars.get("S1"), bar(MAR_11, "10.00", "10.05", "9.00", "9.20", 1_000_000)));
        bars.put("T1", flatAt("20.00"));
        signals.candidate(MAR_11, "T1", 2, "20.00", CandidateApprox.Kind.BREAKOUT.fillMethod());

        BacktestEngine engine = new BacktestEngine(march(), CAPITAL, withFirst(tight), market(bars),
                EarningsBook.EMPTY, signals);
        PeriodRun run = engine.run();

        List<TradeRow> first = rows(run, FIRST, row -> true);
        assertMoney("2100.00", first.get(5).cash()); // 6 檔買完
        TradeRow stop = first.stream().filter(TradeRow::isSell).findFirst().orElseThrow();
        assertEquals("S1", stop.symbol());
        assertEquals(MAR_11, stop.date());
        assertTrue(stop.cash().compareTo(d("3000")) > 0);
        TradeRow t1 = first.stream().filter(row -> row.symbol().equals("T1")).findFirst().orElseThrow();
        assertEquals(MAR_11, t1.date());
        assertEquals(TradeRow.BUY, t1.action());
        SkipStats stats = run.skips().get(PaperGroup.FIRST);
        assertEquals(0, stats.skipped(SkipReason.FULL));
        assertEquals(0, stats.skipped(SkipReason.NO_CASH));
    }

    // ---- AC-14 ----

    private static PeriodRun withMarch11(String open, String high, String low) {
        return positionP(with(nke(), bar(MAR_11, open, high, low, open, 1_000_000)));
    }

    @Test
    void takeProfitLineFillsAtTheLine() {
        PeriodRun run = withMarch11("37.50", "38.70", "37.00");

        TradeRow sell = onlySell(run, FIRST);
        assertEquals(MAR_11, sell.date());
        assertMoney("38.63", sell.price());
        assertMoney("3090.40", sell.amount());
        assertMoney("2.47", sell.fee());
        assertMoney("99.94", sell.pnl());
        assertEquals(TradeRow.TAKE_PROFIT_LINE, sell.method());
        assertEquals(PaperAccount.ExitReason.TAKE_PROFIT.label(), sell.exitReason());
        assertTrue(sell.approx());

        // AC-22 的例子：只有部位 P，以 38.63 停利
        Summary summary = Summary.ofStrategy(run.period(), FIRST, run.capital(), run.navs().get(PaperGroup.FIRST),
                rows(run, FIRST, row -> true));
        assertMoney("104.80", summary.realizedGross());
        assertMoney("4.86", summary.fees());
        assertMoney("30099.94", summary.finalNav());
        assertTrue(summary.balanced());
    }

    @Test
    void bothLinesTouchedCountsAsStop() {
        TradeRow sell = onlySell(withMarch11("37.00", "39.00", "34.00"), FIRST);

        assertMoney("34.71", sell.price());
        assertMoney("-213.41", sell.pnl());
        assertEquals(TradeRow.STOP_LINE, sell.method());
    }

    @Test
    void gapBelowTheStopSellsAtTheOpen() {
        TradeRow sell = onlySell(withMarch11("34.00", "35.00", "33.50"), FIRST);

        assertMoney("34.00", sell.price());
        assertMoney("2720.00", sell.amount());
        assertMoney("2.18", sell.fee());
        assertMoney("-270.17", sell.pnl());
        assertEquals(TradeRow.OPEN, sell.method());
        assertEquals(PaperAccount.ExitReason.STOP.label(), sell.exitReason());
        assertFalse(sell.approx());
    }

    @Test
    void gapAboveTheTakeProfitSellsAtTheOpenEvenIfTheLowHitsTheStop() {
        TradeRow sell = onlySell(withMarch11("39.00", "39.50", "34.00"), FIRST);

        assertMoney("39.00", sell.price());
        assertMoney("2.50", sell.fee());
        assertMoney("129.51", sell.pnl());
        assertEquals(TradeRow.OPEN, sell.method());
        assertEquals(PaperAccount.ExitReason.TAKE_PROFIT.label(), sell.exitReason());
    }

    @Test
    void justMissingBothLinesKeepsThePosition() {
        PeriodRun run = withMarch11("37.00", "38.62", "34.71");

        assertTrue(rows(run, FIRST, TradeRow::isSell).isEmpty());
    }

    @Test
    void positionsBoughtAtTheOpenAreCheckedTheSameDay() {
        PeriodRun run = positionP(with(nke(), bar(MAR_10, "37.32", "37.92", "34.00", "37.32", 1_000_000)));

        TradeRow sell = onlySell(run, FIRST);
        assertEquals(MAR_10, sell.date());
        assertMoney("34.71", sell.price());
    }

    @Test
    void atrLinesMoveWithTheDailyAtr() {
        List<DailyBar> nke = with(nke(), bar(MAR_11, "37.50", "39.20", "37.00", "38.00", 1_000_000));
        assertMoney("1.20", market(Map.of("NKE", nke)).atrBefore("NKE", MAR_11));

        TradeRow sell = onlySell(positionP(nke), SECOND);
        assertEquals(MAR_11, sell.date());
        assertMoney("39.12", sell.price());
        assertEquals(TradeRow.TAKE_PROFIT_LINE, sell.method());
    }

    @Test
    void candidateFillsAreNotCheckedForExitsOnTheSameDay() {
        List<DailyBar> aaa = with(with(flatAt("50.00"), bar(MAR_11, "50.00", "50.50", "40.00", "45.00", 1_000_000)),
                bar(day(2025, 3, 12), "45.00", "45.50", "40.00", "44.00", 1_000_000));
        PeriodRun run = run(march(), defaults(), Map.of("AAA", aaa), EarningsBook.EMPTY,
                new FakeSignals().candidate(MAR_11, "AAA", 3, "50.00", CandidateApprox.Kind.PULLBACK.fillMethod()));

        TradeRow buy = rows(run, FIRST, TradeRow::isBuy).get(0);
        assertEquals(MAR_11, buy.date());
        assertEquals(CandidateApprox.Kind.PULLBACK.fillMethod(), buy.method());
        assertTrue(buy.approx());
        TradeRow sell = onlySell(run, FIRST);
        assertEquals(day(2025, 3, 12), sell.date());
    }

    @Test
    void sameDayStopThenCandidateIsInCooldown() {
        List<DailyBar> aaa = with(flatAt("50.00"), bar(MAR_11, "50.00", "50.50", "40.00", "45.00", 1_000_000));
        PeriodRun run = run(march(), defaults(), Map.of("AAA", aaa), EarningsBook.EMPTY, new FakeSignals()
                .candidate(day(2025, 3, 3), "AAA", 3, "50.00", CandidateApprox.Kind.BREAKOUT.fillMethod())
                .candidate(MAR_11, "AAA", 3, "46.00", CandidateApprox.Kind.PULLBACK.fillMethod()));

        assertEquals(MAR_11, onlySell(run, FIRST).date());
        assertEquals(1, run.skips().get(PaperGroup.FIRST).skipped(SkipReason.COOLDOWN));
        assertTrue(run.skips().get(PaperGroup.FIRST).balanced());
    }

    // ---- AC-15 ----

    @Test
    void timeStopAtTheOpenOfTheCheckDay() {
        TradeRow sell = onlySell(positionP(with(nke(),
                bar(day(2025, 4, 7), "37.00", "37.50", "36.90", "37.20", 1_000_000))), FIRST);

        assertEquals(day(2025, 4, 7), sell.date());
        assertEquals(PaperAccount.ExitReason.TIME_STOP.label(), sell.exitReason());
        assertMoney("37.00", sell.price());
        assertEquals(28, sell.holdingDays());
        assertEquals(TradeRow.OPEN, sell.method());
    }

    @Test
    void notLosingOnTheCheckDayMarksTheTimeStopChecked() {
        List<DailyBar> nke = with(with(nke(), bar(day(2025, 4, 7), "37.50", "37.90", "37.40", "37.50", 1_000_000)),
                bar(day(2025, 4, 8), "37.00", "37.50", "36.90", "37.20", 1_000_000));

        assertTrue(rows(positionP(nke), FIRST, TradeRow::isSell).isEmpty());
    }

    @Test
    void stopBeatsTimeStopAtTheOpen() {
        TradeRow sell = onlySell(positionP(with(nke(),
                bar(day(2025, 4, 7), "34.50", "35.00", "34.40", "34.80", 1_000_000))), FIRST);

        assertEquals(PaperAccount.ExitReason.STOP.label(), sell.exitReason());
        assertMoney("34.50", sell.price());
    }

    // ---- AC-9：財報 ----

    private static EarningsBook aaaEarnings(String may20Hour) {
        return new EarningsBook(Map.of("AAA", List.of(
                new EarningsEvent("AAA", day(2021, 2, 10), "amc", null),
                new EarningsEvent("AAA", day(2021, 5, 20), may20Hour, null),
                new EarningsEvent("AAA", day(2021, 8, 5), "bmo", null),
                new EarningsEvent("AAA", day(2021, 11, 4), "bmo", null))));
    }

    private static PeriodRun aaa2021(EarningsBook earnings, FakeSignals signals) {
        return run(Period.of(Period.TUNING, day(2021, 3, 1), day(2021, 6, 30)), defaults(),
                Map.of("AAA", flat(day(2020, 11, 2), day(2021, 7, 30), "50.00", "0.50")), earnings, signals);
    }

    @Test
    void fillsWithinFourteenDaysOfEarningsAreSkipped() {
        PeriodRun skipped = aaa2021(aaaEarnings("bmo"), new FakeSignals().cheapZone(day(2021, 5, 5), "AAA", 2, "50"));
        assertTrue(skipped.rows().isEmpty());
        assertEquals(1, skipped.skips().get(PaperGroup.FIRST).skipped(SkipReason.EARNINGS));

        PeriodRun filled = aaa2021(aaaEarnings("bmo"), new FakeSignals().cheapZone(day(2021, 5, 4), "AAA", 2, "50"));
        assertEquals(day(2021, 5, 5), rows(filled, FIRST, TradeRow::isBuy).get(0).date());
    }

    @Test
    void earningsExitAtTheOpenBeforePreMarketReportsOrOnTheDayOfAfterCloseReports() {
        FakeSignals signals = new FakeSignals().cheapZone(day(2021, 3, 31), "AAA", 2, "50");

        TradeRow bmo = onlySell(aaa2021(aaaEarnings("bmo"), signals), FIRST);
        assertEquals(day(2021, 5, 19), bmo.date());
        assertEquals(PaperAccount.ExitReason.EARNINGS.label(), bmo.exitReason());
        assertEquals(TradeRow.OPEN, bmo.method());

        TradeRow amc = onlySell(aaa2021(aaaEarnings("amc"), signals), FIRST);
        assertEquals(day(2021, 5, 20), amc.date());
    }

    @Test
    void quartersWithoutEarningsDataNeverSkipOrExitForEarnings() {
        // 2022 年只查到 10/03（盤前）：第三季沒有財報資料，9/29 成交不算財報將至，9/30 也不會財報前出場
        EarningsBook earnings = new EarningsBook(Map.of("AAA", List.of(
                new EarningsEvent("AAA", day(2022, 10, 3), "bmo", null))));
        PeriodRun run = run(Period.of(Period.TUNING, day(2022, 9, 1), day(2022, 9, 30)), defaults(),
                Map.of("AAA", flat(day(2022, 5, 2), day(2022, 10, 31), "50.00", "0.50")), earnings,
                new FakeSignals().cheapZone(day(2022, 9, 28), "AAA", 2, "50"));

        assertEquals(day(2022, 9, 29), rows(run, FIRST, TradeRow::isBuy).get(0).date());
        assertTrue(rows(run, FIRST, TradeRow::isSell).isEmpty());
        assertNull(earnings.nextOnOrAfter("AAA", day(2022, 9, 29)));
        assertNull(earnings.daysUntilWithin("AAA", day(2022, 9, 29), 7));
        assertEquals(day(2022, 10, 3), earnings.nextOnOrAfter("AAA", day(2022, 10, 1)));
    }

    // ---- AC-18 ----

    @Test
    void positionsStillHeldAtThePeriodEndAreValuedAtTheClose() {
        // 收盤 40.00 一定碰過 3.5% 的停利線，所以這裡第一組的停利改成 10%，讓部位 P 留到期末
        PaperSettings wide = settings("0.10", "0.07", "0.10", "0.16", 6, 2,
                List.of(TradeSignal.CHEAP_ZONE, TradeSignal.CANDIDATE), "0.0008");
        LocalDate last = day(2025, 12, 31);
        List<DailyBar> nke = with(nke(), bar(last, "39.50", "40.20", "39.40", "40.00", 1_000_000));
        Period tuning = Period.of(Period.TUNING, day(2025, 3, 3), last);
        FakeSignals signals = new FakeSignals().cheapZone(MAR_07, "NKE", 2, "37.32")
                .cheapZone(last, "NKE", 3, "40.00");

        PeriodRun run = run(tuning, withFirst(wide), Map.of("NKE", nke), EarningsBook.EMPTY, signals);

        List<TradeRow> ends = rows(run, FIRST, TradeRow::isEndHolding);
        assertEquals(1, ends.size());
        TradeRow end = ends.get(0);
        assertEquals(last, end.date());
        assertEquals(TradeRow.END_HOLDING, end.action());
        assertEquals(80, end.shares());
        assertMoney("40.00", end.price());
        assertMoney("0", end.fee());
        assertMoney("212.01", end.pnl());
        assertMoney("0.0710", end.returnRate().setScale(4, java.math.RoundingMode.HALF_UP));
        assertEquals(TradeRow.END_CLOSE, end.method());
        assertEquals(MAR_07, end.signal().time().toLocalDate());

        Summary summary = Summary.ofStrategy(tuning, FIRST, run.capital(), run.navs().get(PaperGroup.FIRST),
                rows(run, FIRST, row -> true));
        assertMoney("30212.01", summary.finalNav()); // 現金 27,012.01 + 市值 3,200.00
        assertEquals(0, summary.trades());
        assertNull(summary.winRate());
        assertEquals(1, summary.endHoldings());
        assertTrue(summary.balanced());
        assertEquals(1, run.skips().get(PaperGroup.FIRST).endOfPeriod());

        // 驗證期從 30,000.00 重新開始，沒有持倉
        Period validation = Period.of(Period.VALIDATION, day(2026, 1, 1), day(2026, 3, 31));
        PeriodRun next = run(validation, withFirst(wide),
                Map.of("NKE", flat(day(2025, 1, 2), day(2026, 3, 31), "40.00", "0.40")), EarningsBook.EMPTY,
                new FakeSignals());
        assertTrue(next.rows().isEmpty());
        assertMoney("30000.00", next.navs().get(PaperGroup.FIRST).get(0));
    }

    // ---- AC-22、AC-24 ----

    @Test
    void theBooksBalanceForEveryKindOfTrade() {
        Map<String, List<DailyBar>> bars = new HashMap<>();
        bars.put("A", with(flatAt("20.00"), bar(day(2025, 3, 12), "20.00", "21.00", "19.90", "20.80", 1_000_000)));
        bars.put("B", with(flatAt("30.00"), bar(day(2025, 3, 13), "30.00", "30.20", "27.00", "28.00", 1_000_000)));
        bars.put("C", with(flatAt("40.00"), bar(day(2025, 4, 7), "39.50", "39.90", "39.30", "39.60", 1_000_000)));
        bars.put("D", flatAt("50.00"));
        bars.put("E", flatAt("60.00"));
        bars.put("F", flatAt("70.00"));
        String breakout = CandidateApprox.Kind.BREAKOUT.fillMethod();
        FakeSignals signals = new FakeSignals()
                .cheapZone(MAR_07, "A", 3, "20.00")
                .candidate(MAR_10, "B", 3, "30.00", breakout)
                .candidate(MAR_10, "C", 3, "40.00", breakout)
                .candidate(MAR_10, "D", 3, "50.00", breakout)
                .candidate(MAR_10, "E", 3, "60.00", breakout)
                .candidate(MAR_11, "F", 3, "70.00", breakout)
                .candidate(day(2025, 3, 17), "E", 3, "60.00", breakout);
        EarningsBook earnings = new EarningsBook(Map.of("D", List.of(
                new EarningsEvent("D", day(2025, 2, 27), "amc", null),
                new EarningsEvent("D", day(2025, 4, 24), "bmo", null))));
        Period period = Period.of(Period.TUNING, day(2025, 3, 3), day(2025, 5, 30));

        PeriodRun run = run(period, defaults(), bars, earnings, signals);

        for (PaperGroup group : PaperGroup.values()) {
            List<TradeRow> rows = rows(run, group.label(), row -> true);
            assertTrue(rows.stream().anyMatch(row -> row.action().equals(TradeRow.ADD)), group.label());
            for (PaperAccount.ExitReason reason : PaperAccount.ExitReason.values()) {
                assertTrue(rows.stream().anyMatch(row -> reason.label().equals(row.exitReason())),
                        group.label() + " " + reason);
            }
            assertTrue(rows.stream().filter(TradeRow::isEndHolding).count() >= 2, group.label());

            Summary summary = Summary.ofStrategy(period, group.label(), run.capital(), run.navs().get(group), rows);
            assertEquals(0, run.capital().add(summary.realizedGross()).add(summary.unrealizedGross())
                    .subtract(summary.fees()).compareTo(summary.finalNav()), group.label());
            BigDecimal net = rows.stream().filter(row -> row.isSell() || row.isEndHolding()).map(TradeRow::pnl)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            assertEquals(0, run.capital().add(net).compareTo(summary.finalNav()), group.label());
            assertTrue(run.skips().get(group).balanced(), group.label());
        }
    }
}
