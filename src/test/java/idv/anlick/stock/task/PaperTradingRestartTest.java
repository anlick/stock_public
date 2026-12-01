package idv.anlick.stock.task;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.PaperAccount;
import idv.anlick.stock.service.PaperAccount.ExitReason;
import idv.anlick.stock.service.PaperAccount.NavRow;
import idv.anlick.stock.service.PaperAccount.Pending;
import idv.anlick.stock.service.PaperAccount.Position;
import idv.anlick.stock.service.PaperAccount.SignalInfo;
import idv.anlick.stock.service.PaperAccount.Trade;
import idv.anlick.stock.service.PaperGroup;
import idv.anlick.stock.service.TradeSignal;
import idv.anlick.stock.service.TradingCalendar;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.FileInputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static idv.anlick.stock.task.PaperTradingFixture.buy;
import static idv.anlick.stock.task.PaperTradingFixture.buyInto;
import static idv.anlick.stock.task.PaperTradingFixture.d;
import static idv.anlick.stock.task.PaperTradingFixture.date;
import static idv.anlick.stock.task.PaperTradingReport.NAV;
import static idv.anlick.stock.task.PaperTradingReport.PENDING;
import static idv.anlick.stock.task.PaperTradingReport.TRADES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class PaperTradingRestartTest {

    @TempDir
    Path tempDir;

    private PaperTradingFixture fixture(String name) throws Exception {
        Path dir = tempDir.resolve(name);
        Files.createDirectories(dir);
        return new PaperTradingFixture(dir);
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(0, d(expected).compareTo(actual), () -> "expected " + expected + " but was " + actual);
    }

    private static void assertSame(BigDecimal expected, BigDecimal actual, String what) {
        if (expected == null || actual == null) {
            assertEquals(expected, actual, what);
            return;
        }
        assertEquals(0, expected.compareTo(actual), () -> what + ": expected " + expected + " but was " + actual);
    }

    @Test
    void restartRestoresTheWholeAccount() throws Exception {
        // AC-30：持倉、已加碼、時間停損已檢查、待成交、冷卻、最高淨值與最大回撤
        PaperTradingFixture f = fixture("restore");
        PaperAccount before = PaperTradingFixture.openAccount(date(12, 1));
        buyInto(before, PaperGroup.FIRST, "NKE", "37.32", date(12, 1));
        buyInto(before, PaperGroup.SECOND, "NKE", "37.32", date(12, 1));
        buyInto(before, PaperGroup.FIRST, "MSFT", "400.00", date(12, 1));
        buyInto(before, PaperGroup.FIRST, "AMD", "123.45", date(12, 2));
        before.markTimeStopChecked(PaperGroup.FIRST, "AMD");
        before.closeDay(PaperGroup.FIRST, date(12, 2), Map.of("NKE", d("38.00"), "MSFT", d("410"), "AMD", d("125")),
                null);
        before.closeDay(PaperGroup.SECOND, date(12, 2), Map.of("NKE", d("38.00")), null);
        before.sell(PaperGroup.FIRST, "MSFT", d("380.00"), d("0.0008"), date(12, 3), date(12, 3).atTime(10, 15),
                ExitReason.STOP, null);
        before.closeDay(PaperGroup.FIRST, date(12, 3), Map.of("NKE", d("36.50"), "AMD", d("120")), null);
        before.closeDay(PaperGroup.SECOND, date(12, 3), Map.of("NKE", d("36.50")), null);
        PaperAccount.Decision add = before.decide(PaperGroup.FIRST, PaperTradingFixture.defaults().get(PaperGroup.FIRST),
                "NKE", date(12, 4), d("35.00"), d("29700"), null, null);
        before.buy(PaperGroup.FIRST, "NKE", add, d("35.00"), date(12, 4), date(12, 4).atTime(4, 30),
                new SignalInfo(TradeSignal.CHEAP_ZONE, 3, "收盤", LocalDateTime.of(2026, 12, 3, 16, 31),
                        d("35.20")));
        before.closeDay(PaperGroup.FIRST, date(12, 4), Map.of("NKE", d("35.10"), "AMD", d("118")), null);
        before.closeDay(PaperGroup.SECOND, date(12, 4), Map.of("NKE", d("35.10")), null);
        Pending pending = new Pending(date(12, 4), "GLW", new SignalInfo(TradeSignal.CANDIDATE, 3, "盤後",
                LocalDateTime.of(2026, 12, 4, 16, 45), d("102.50")), date(12, 7));
        before.addPending(pending);
        f.seed(before, date(12, 4));

        // 重開時 Dashboard 已經變了，也不會重讀
        PortfolioSheetReaderTest.writeDashboard(f.portfolioNow, 35_000);
        f.now(12, 4, 18, 0);
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        PaperAccount after = scheduler.account();

        assertMoney("30000.00", after.initialCapital());
        assertEquals(date(12, 1), after.openDate());
        for (PaperGroup group : PaperGroup.values()) {
            assertSame(before.cash(group), after.cash(group), group + " 現金");
            List<Position> expected = List.copyOf(before.positions(group));
            List<Position> actual = List.copyOf(after.positions(group));
            assertEquals(expected.size(), actual.size());
            for (int i = 0; i < expected.size(); i++) {
                Position e = expected.get(i);
                Position a = actual.get(i);
                assertEquals(e.symbol(), a.symbol());
                assertEquals(e.shares(), a.shares());
                assertEquals(e.averageCost(), a.averageCost(), e.symbol() + " 平均成本到 0.0001");
                assertSame(e.cost(), a.cost(), e.symbol() + " 部位成本");
                assertEquals(e.firstBuyDate(), a.firstBuyDate());
                assertEquals(e.lastBuyDate(), a.lastBuyDate());
                assertEquals(e.added(), a.added(), e.symbol() + " 已加碼");
                assertEquals(e.timeStopChecked(), a.timeStopChecked(), e.symbol() + " 時間停損已檢查");
                assertEquals(e.firstSignal().source(), a.firstSignal().source());
                assertEquals(e.firstSignal().strength(), a.firstSignal().strength());
                assertEquals(e.firstSignal().session(), a.firstSignal().session());
                assertEquals(e.firstSignal().time(), a.firstSignal().time());
                assertSame(e.firstSignal().price(), a.firstSignal().price(), "訊號價");
                assertSame(e.lastFillPrice(), a.lastFillPrice(), "最後成交價");
                assertSame(e.close().close(), a.close().close(), "收盤");
                assertSame(e.close().unrealized(), a.close().unrealized(), "未實現損益");
            }
        }
        assertTrue(after.position(PaperGroup.FIRST, "NKE").added());
        assertTrue(after.position(PaperGroup.FIRST, "AMD").timeStopChecked());
        assertEquals(date(12, 3), after.lastSellDate(PaperGroup.FIRST, "MSFT"));
        assertTrue(PaperAccount.inCooldown(after.lastSellDate(PaperGroup.FIRST, "MSFT"), date(12, 8), 3));
        assertEquals(before.pending(), after.pending());

        List<NavRow> expectedNav = before.navRows();
        List<NavRow> actualNav = after.navRows();
        assertEquals(expectedNav.size(), actualNav.size());
        for (int i = 0; i < expectedNav.size(); i++) {
            assertSame(expectedNav.get(i).nav(), actualNav.get(i).nav(), "淨值");
            assertSame(expectedNav.get(i).peak(), actualNav.get(i).peak(), "最高淨值");
            assertSame(expectedNav.get(i).maxDrawdown(), actualNav.get(i).maxDrawdown(), "最大回撤");
        }
        assertEquals(before.trades().size(), after.trades().size());
        assertEquals(before.latestSettings(), after.latestSettings());
    }

    /** 30 根日 K（舊到新）：每天 高 37.92／低 36.72／收 37.32，所以 ATR = 1.20；最後一根是 12/04。 */
    private static List<DailyBar> flatBarsThroughDec4() {
        List<DailyBar> bars = new ArrayList<>();
        LocalDate day = date(12, 4);
        for (int i = 0; i < 30; i++) {
            bars.add(0, new DailyBar(day, d("37.92"), d("36.72"), d("37.32"), 1_000_000));
            day = TradingCalendar.previous(day);
        }
        return bars;
    }

    /** 第一組 12/02 盤前以 37.32 買進 NKE 80 股，每日淨值最後一列是 12/04。 */
    private PaperTradingFixture shutdownAfterDec4(String name, PaperGroup group) throws Exception {
        PaperTradingFixture f = fixture(name);
        PaperAccount seed = PaperTradingFixture.openAccount(date(12, 1));
        buyInto(seed, group, "NKE", "37.32", date(12, 2));
        for (int day = 2; day <= 4; day++) {
            for (PaperGroup each : PaperGroup.values()) {
                seed.closeDay(each, date(12, day), Map.of("NKE", d("37.32")), null);
            }
        }
        f.seed(seed, date(12, 4));
        return f;
    }

    @Test
    void backfillsATakeProfitHitWhileTheProgramWasOff() throws Exception {
        // AC-31、AC-35
        PaperTradingFixture f = shutdownAfterDec4("backfill", PaperGroup.FIRST);
        List<DailyBar> bars = flatBarsThroughDec4();
        bars.add(new DailyBar(date(12, 7), d("38.00"), d("36.00"), d("37.00"), 1_000_000));
        bars.add(new DailyBar(date(12, 8), d("39.00"), d("37.00"), d("38.50"), 1_000_000));
        // 12/09 當天啟動之前的部分不補算
        bars.add(new DailyBar(date(12, 9), d("50.00"), d("10.00"), d("40.00"), 1_000_000));
        f.dailyBars("NKE", bars);
        f.now(12, 9, 10, 0);
        PaperTradingScheduler scheduler = f.scheduler();

        scheduler.poll();

        PaperAccount account = scheduler.account();
        Trade sell = account.trades().get(account.trades().size() - 1);
        assertEquals(PaperAccount.Action.SELL, sell.action());
        assertEquals(date(12, 8), sell.date());
        assertNull(sell.time());
        assertEquals(80, sell.shares());
        assertMoney("38.63", sell.price());
        assertEquals("停利", sell.exitReason());
        assertEquals("補算", sell.note());
        assertMoney("99.94", sell.realized());
        assertEquals("0.0334", sell.returnRate().setScale(4, java.math.RoundingMode.HALF_UP).toPlainString());
        assertEquals(6, sell.holdingDays());
        // 冷卻從 12/08 開始算：12/14 才能再買
        assertTrue(PaperAccount.inCooldown(account.lastSellDate(PaperGroup.FIRST, "NKE"), date(12, 11), 3));
        assertFalse(PaperAccount.inCooldown(account.lastSellDate(PaperGroup.FIRST, "NKE"), date(12, 14), 3));

        List<String> messages = f.messages();
        assertEquals(1, messages.size());
        List<String> lines = messages.get(0).lines().toList();
        assertEquals("🧪 模擬賣出 NKE 80 股 @ $38.63（第一組）", lines.get(0));
        assertEquals("停利｜損益 +$99.94（+3.34%）｜持有 6 天", lines.get(1));
        assertEquals("補算：12/08 日 K 高 39.00／低 37.00，碰到停利線 38.63", lines.get(3));

        // 每日淨值補寫 12/07、12/08，12/08 的現金已經包含補算的賣出；不補發收盤摘要
        List<List<Object>> nav = f.report().get(NAV);
        List<List<Object>> rewritten = nav.stream().filter(row -> "補寫".equals(row.get(16))).toList();
        assertEquals(List.of(date(12, 7), date(12, 7), date(12, 8), date(12, 8)),
                rewritten.stream().map(row -> row.get(0)).toList());
        List<Object> dec7 = rewritten.get(0);
        assertEquals("第一組", dec7.get(1));
        assertEquals(0, d("27012.01").compareTo(BigDecimal.valueOf((Double) dec7.get(2))));
        assertEquals(0, d("2960").compareTo(BigDecimal.valueOf((Double) dec7.get(3))));
        List<Object> dec8 = rewritten.get(2);
        assertEquals(0, d("30099.94").compareTo(BigDecimal.valueOf((Double) dec8.get(2))));
        assertEquals(0, d("0").compareTo(BigDecimal.valueOf((Double) dec8.get(3))));
        assertEquals(1, ((Double) dec8.get(13)).intValue());
        assertFalse(messages.stream().anyMatch(message -> message.startsWith("🧪 模擬交易｜")));

        List<Object> sellRow = f.report().get(TRADES).get(1);
        assertNull(sellRow.get(1));
        assertEquals("補算", sellRow.get(20));
    }

    @Test
    void backfillRecordsTheStopWhenBothLinesWereHit() throws Exception {
        // AC-32
        PaperTradingFixture f = shutdownAfterDec4("both-lines", PaperGroup.FIRST);
        List<DailyBar> bars = flatBarsThroughDec4();
        bars.add(new DailyBar(date(12, 7), d("39.00"), d("34.00"), d("36.00"), 1_000_000));
        f.dailyBars("NKE", bars);
        f.now(12, 8, 10, 0);
        PaperTradingScheduler scheduler = f.scheduler();

        scheduler.poll();

        Trade sell = scheduler.account().trades().get(1);
        assertEquals("停損", sell.exitReason());
        assertMoney("34.71", sell.price());
        assertMoney("-213.41", sell.realized());
        assertEquals("-0.0714", sell.returnRate().setScale(4, java.math.RoundingMode.HALF_UP).toPlainString());
        assertTrue(f.messages().get(0).contains("補算：12/07 日 K 高 39.00／低 34.00，碰到停損線 34.71"));
    }

    @Test
    void backfillUsesEachDaysAtrForAtrLines() throws Exception {
        // 第二組的線用當天簡報會顯示的 ATR（前一交易日為止的日 K）
        // 12/07：ATR 1.20 → 停利線 37.32 + 1.5 × 1.20 = 39.12，最高 39.11 沒碰到
        // 12/08：ATR 含 12/07 的真實波幅 2.11 → (13 × 1.20 + 2.11) ÷ 14 = 1.265 → 停利線 39.2175，最高 39.30 碰到
        PaperTradingFixture f = shutdownAfterDec4("atr-lines", PaperGroup.SECOND);
        List<DailyBar> bars = flatBarsThroughDec4();
        bars.add(new DailyBar(date(12, 7), d("39.11"), d("37.00"), d("38.00"), 1_000_000));
        bars.add(new DailyBar(date(12, 8), d("39.30"), d("38.00"), d("39.00"), 1_000_000));
        f.dailyBars("NKE", bars);
        f.now(12, 9, 10, 0);
        PaperTradingScheduler scheduler = f.scheduler();

        scheduler.poll();

        Trade sell = scheduler.account().trades().get(1);
        assertEquals(PaperGroup.SECOND, sell.group());
        assertEquals(date(12, 8), sell.date());
        assertEquals("停利", sell.exitReason());
        assertMoney("39.22", sell.price());
        assertTrue(f.messages().get(0).contains("補算：12/08 日 K 高 39.30／低 38.00，碰到停利線 39.22"));
    }

    @Test
    void theDayOfTheLastBuyIsNotBackfilled() throws Exception {
        // AC-33：12/07 盤中買進、當天低點低於停損線、盤後關機
        PaperTradingFixture f = fixture("same-day-bar");
        PaperAccount seed = PaperTradingFixture.openAccount(date(12, 1));
        for (int day = 1; day <= 4; day++) {
            if (TradingCalendar.isTradingDay(date(12, day))) {
                for (PaperGroup each : PaperGroup.values()) {
                    seed.closeDay(each, date(12, day), Map.of(), null);
                }
            }
        }
        buyInto(seed, PaperGroup.FIRST, "NKE", "37.32", date(12, 7));
        f.seed(seed, date(12, 7));
        List<DailyBar> bars = flatBarsThroughDec4();
        bars.add(new DailyBar(date(12, 7), d("38.00"), d("30.00"), d("37.00"), 1_000_000));
        f.dailyBars("NKE", bars);
        f.now(12, 8, 10, 0);
        PaperTradingScheduler scheduler = f.scheduler();

        scheduler.poll();

        assertEquals(1, scheduler.account().trades().size());
        assertTrue(f.messages().isEmpty());
        List<List<Object>> nav = f.report().get(NAV);
        assertEquals(date(12, 7), nav.get(nav.size() - 1).get(0));
        assertEquals("補寫", nav.get(nav.size() - 1).get(16));
    }

    @Test
    void ordersWhoseFillDateHasPassedAreVoided() throws Exception {
        // AC-11、AC-34：預定 12/02 成交，程式整天沒開，12/03 才啟動
        PaperTradingFixture f = fixture("voided");
        PaperTradingScheduler first = f.scheduler();
        first.poll();
        f.now(12, 1, 16, 31);
        first.onSignals(List.of(buy("NKE", TradeSignal.CHEAP_ZONE, "收盤", 2, "37.80")), f.clock.instant());
        assertEquals(1, f.report().get(PENDING).size());

        f.now(12, 3, 10, 0);
        f.firstTrade("NKE", date(12, 3), "37.00");
        PaperTradingScheduler restarted = f.scheduler();
        restarted.poll();

        assertTrue(restarted.account().pending().isEmpty());
        assertTrue(restarted.account().trades().isEmpty());
        assertTrue(f.report().get(PENDING).isEmpty());
        verify(f.yahoo, never()).getFirstTrade(any(), any(), any());
    }

    @Test
    void unreadableReportIsNeverOverwrittenByANewAccount() throws Exception {
        // 報表存在但讀不到時不開新帳戶（否則會蓋掉帳戶歷史），下一輪再試
        PaperTradingFixture f = fixture("corrupt");
        Files.createDirectories(f.reportsDir);
        Files.writeString(f.reportFile(), "not an xlsx");
        PaperTradingScheduler scheduler = f.scheduler();

        scheduler.poll();
        scheduler.poll();
        scheduler.onSignals(List.of(buy("NKE", TradeSignal.CANDIDATE, "盤中", 2, "37.32")), f.clock.instant());

        assertNull(scheduler.account());
        assertEquals("not an xlsx", Files.readString(f.reportFile()));
        assertTrue(f.messages().isEmpty());
    }

    @Test
    void lockedReportFallsBackToDatedCopiesWithTheFullHistory() throws Exception {
        // AC-39：Windows 上開著的檔案（Calc / Excel 開啟時也一樣）無法被取代
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        PaperTradingFixture f = fixture("locked");
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        Path original = f.reportFile();
        Path dec2 = f.reportsDir.resolve("paper-trading-2026-12-02.xlsx");
        Path dec3 = f.reportsDir.resolve("paper-trading-2026-12-03.xlsx");

        try (FileInputStream lock = new FileInputStream(original.toFile())) {
            f.now(12, 2, 11, 0);
            scheduler.onSignals(List.of(buy("NKE", TradeSignal.CANDIDATE, "盤中", 2, "37.32")), f.clock.instant());
            assertTrue(Files.exists(dec2));
            assertEquals(2, PaperTradingFixture.report(dec2).get(TRADES).size());

            f.now(12, 3, 11, 0);
            f.atr("AMD", "3.00");
            scheduler.onSignals(List.of(buy("AMD", TradeSignal.CANDIDATE, "盤中", 2, "100.00")), f.clock.instant());
            assertTrue(Files.exists(dec3));
            // 12/03 的備用檔從舊的原檔開始寫，但內容是記憶體中的完整帳戶：12/02 的交易也在
            assertEquals(List.of("NKE", "NKE", "AMD", "AMD"), PaperTradingFixture.report(dec3).get(TRADES).stream()
                    .map(row -> row.get(3)).toList());
            assertTrue(PaperTradingFixture.report(original).get(TRADES).isEmpty());

            // 鎖住期間重開：從修改時間最新的備用檔還原
            PaperTradingScheduler restarted = f.scheduler();
            assertEquals(java.util.Set.of("NKE", "AMD"), restarted.trackedSymbols());
            assertEquals(4, restarted.account().trades().size());
        }

        // 解鎖後寫回原檔，原檔包含全部交易
        f.now(12, 4, 11, 0);
        f.atr("GLW", "2.00");
        scheduler.onSignals(List.of(buy("GLW", TradeSignal.CANDIDATE, "盤中", 2, "50.00")), f.clock.instant());
        assertEquals(List.of("NKE", "NKE", "AMD", "AMD", "GLW", "GLW"),
                PaperTradingFixture.report(original).get(TRADES).stream().map(row -> row.get(3)).toList());
    }
}
