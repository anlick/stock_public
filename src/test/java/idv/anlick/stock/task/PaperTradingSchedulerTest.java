package idv.anlick.stock.task;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.service.PaperAccount;
import idv.anlick.stock.service.PaperAccount.Action;
import idv.anlick.stock.service.PaperAccount.Pending;
import idv.anlick.stock.service.PaperAccount.Position;
import idv.anlick.stock.service.PaperAccount.Trade;
import idv.anlick.stock.service.PaperGroup;
import idv.anlick.stock.service.PaperSettings;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.TradeSignal;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static idv.anlick.stock.task.PaperTradingFixture.buy;
import static idv.anlick.stock.task.PaperTradingFixture.column;
import static idv.anlick.stock.task.PaperTradingFixture.d;
import static idv.anlick.stock.task.PaperTradingFixture.date;
import static idv.anlick.stock.task.PaperTradingReport.HOLDINGS;
import static idv.anlick.stock.task.PaperTradingReport.HOLDING_COLUMNS;
import static idv.anlick.stock.task.PaperTradingReport.NAV;
import static idv.anlick.stock.task.PaperTradingReport.PENDING;
import static idv.anlick.stock.task.PaperTradingReport.PENDING_COLUMNS;
import static idv.anlick.stock.task.PaperTradingReport.SETTINGS;
import static idv.anlick.stock.task.PaperTradingReport.SETTINGS_COLUMNS;
import static idv.anlick.stock.task.PaperTradingReport.TRADES;
import static idv.anlick.stock.task.PaperTradingReport.TRADE_COLUMNS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(OutputCaptureExtension.class)
class PaperTradingSchedulerTest {

    private static final String CHEAP = TradeSignal.CHEAP_ZONE;
    private static final String CANDIDATE = TradeSignal.CANDIDATE;

    @TempDir
    Path tempDir;

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(0, d(expected).compareTo(actual), () -> "expected " + expected + " but was " + actual);
    }

    private static void assertNumber(String expected, Object actual) {
        assertTrue(actual instanceof Double, () -> "not a number: " + actual);
        assertEquals(0, d(expected).compareTo(BigDecimal.valueOf((Double) actual)),
                () -> "expected " + expected + " but was " + actual);
    }

    private static int count(String text, String part) {
        int count = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + 1)) {
            count++;
        }
        return count;
    }

    private static List<Trade> trades(PaperTradingScheduler scheduler, PaperGroup group) {
        return scheduler.account().trades().stream().filter(trade -> trade.group() == group).toList();
    }

    /** 12/01 09:00 開戶、11:00 兩組以 37.32 買進 NKE（AC-8）。 */
    private PaperTradingScheduler holdingNke(PaperTradingFixture f) {
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        f.now(12, 1, 11, 0);
        scheduler.onSignals(List.of(buy("NKE", CANDIDATE, "盤中", 2, "37.32")), f.clock.instant());
        return scheduler;
    }

    private PaperTradingFixture fixture(String name) throws Exception {
        Path dir = tempDir.resolve(name);
        Files.createDirectories(dir);
        return new PaperTradingFixture(dir);
    }

    // ---- 設定檔 ----

    @Test
    void missingSettingsFileUsesBuiltInDefaultsAndIsNotCreated(CapturedOutput output) throws Exception {
        // AC-2
        PaperTradingFixture f = fixture("missing");
        Files.delete(f.settingsFile);
        PaperTradingScheduler scheduler = f.scheduler();

        scheduler.poll();
        scheduler.poll();

        assertEquals(PaperTradingFixture.defaults(), scheduler.effectiveSettings());
        assertFalse(Files.exists(f.settingsFile));
        assertEquals(1, count(output.getOut(), "using built-in defaults"));
    }

    @Test
    void settingsChangeAppliesToHeldPositionsFromTheNextRound() throws Exception {
        // AC-3
        PaperTradingFixture f = fixture("change");
        PaperTradingScheduler scheduler = holdingNke(f);
        f.editSettings("停損 %", 1, 0.05);

        f.now(12, 3, 10, 0);
        f.regular("NKE", "35.46");
        scheduler.poll();
        assertNotNull(scheduler.account().position(PaperGroup.FIRST, "NKE"));
        List<List<Object>> settings = f.report().get(SETTINGS);
        assertEquals(4, settings.size());
        for (List<Object> row : settings.subList(2, 4)) {
            assertEquals(date(12, 3), row.get(0));
            assertEquals("設定變更", row.get(column(SETTINGS_COLUMNS, "備註")));
        }
        assertNumber("0.05", settings.get(2).get(column(SETTINGS_COLUMNS, "停損 %")));
        assertNumber("2", settings.get(3).get(column(SETTINGS_COLUMNS, "停損 ×ATR")));

        // 設定沒有變的輪次不新增列；35.454 的停損線：35.46 不賣、35.45 賣
        scheduler.poll();
        assertEquals(4, f.report().get(SETTINGS).size());
        f.regular("NKE", "35.45");
        scheduler.poll();
        assertNull(scheduler.account().position(PaperGroup.FIRST, "NKE"));
        Trade sell = trades(scheduler, PaperGroup.FIRST).get(1);
        assertEquals(Action.SELL, sell.action());
        assertEquals("停損", sell.exitReason());
        assertMoney("35.45", sell.price());
        // 第二組停損線 34.92，照常持有
        assertNotNull(scheduler.account().position(PaperGroup.SECOND, "NKE"));
    }

    @Test
    void invalidGroupKeepsItsPreviousSettingsAndIsFlaggedInTheSummary(CapturedOutput output) throws Exception {
        // AC-4
        PaperTradingFixture f = fixture("invalid");
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        f.editSettings("停利 ×ATR", 1, 1.5);

        scheduler.poll();
        assertEquals(PaperSettings.defaults(PaperGroup.FIRST), scheduler.effectiveSettings().get(PaperGroup.FIRST));
        assertEquals(2, f.report().get(SETTINGS).size());
        assertTrue(output.getOut().contains("are invalid (停利 % 與停利 ×ATR 都有填)"), output.getOut());

        // 第二組照常更新
        f.editSettings("停損 ×ATR", 2, 3);
        scheduler.poll();
        assertEquals(PaperSettings.defaults(PaperGroup.FIRST), scheduler.effectiveSettings().get(PaperGroup.FIRST));
        assertMoney("3", scheduler.effectiveSettings().get(PaperGroup.SECOND).stopAtr());
        assertEquals(4, f.report().get(SETTINGS).size());

        f.now(12, 1, 16, 36);
        scheduler.afterClose();
        List<String> lines = f.messages().get(0).lines().toList();
        assertEquals("⚠️ 設定檔第一組有誤（停利 % 與停利 ×ATR 都有填），沿用 12/01 的設定", lines.get(lines.size() - 1));

        // 「停損 %」填數值 7 也是無效
        f.editSettings("停利 ×ATR", 1, null);
        f.editSettings("停損 %", 1, 7);
        scheduler.poll();
        assertEquals(PaperSettings.defaults(PaperGroup.FIRST), scheduler.effectiveSettings().get(PaperGroup.FIRST));
        assertTrue(output.getOut().contains("停損 % 填了 7，超過 100%"), output.getOut());
    }

    // ---- 開戶 ----

    @Test
    void opensWithTheUsdTotalAssetsAndNeverRereadsTheDashboard() throws Exception {
        // AC-5
        PaperTradingFixture f = fixture("open");
        PaperTradingScheduler scheduler = f.scheduler();

        scheduler.poll();

        assertMoney("30000.00", scheduler.account().initialCapital());
        assertEquals(date(12, 1), scheduler.account().openDate());
        for (PaperGroup group : PaperGroup.values()) {
            assertMoney("30000.00", scheduler.account().cash(group));
        }
        List<List<Object>> settings = f.report().get(SETTINGS);
        assertEquals(2, settings.size());
        assertEquals(List.of("第一組", "第二組"), settings.stream().map(row -> row.get(2)).toList());
        for (List<Object> row : settings) {
            assertEquals(date(12, 1), row.get(0));
            assertNumber("30000", row.get(column(SETTINGS_COLUMNS, "起始資金")));
            assertEquals(date(12, 1), row.get(column(SETTINGS_COLUMNS, "開戶日")));
            assertEquals("開戶", row.get(column(SETTINGS_COLUMNS, "備註")));
        }

        PortfolioSheetReaderTest.writeDashboard(f.portfolioNow, 35_000);
        f.now(12, 2, 9, 0);
        PaperTradingScheduler restarted = f.scheduler();
        restarted.poll();
        assertMoney("30000.00", restarted.account().initialCapital());
        assertEquals(date(12, 1), restarted.account().openDate());
    }

    @Test
    void withoutADashboardNothingHappensUntilItCanBeRead(CapturedOutput output) throws Exception {
        // AC-6
        PaperTradingFixture f = fixture("no-dashboard");
        Files.delete(f.portfolioNow);
        PaperTradingScheduler scheduler = f.scheduler();

        scheduler.poll();
        scheduler.poll();
        f.now(12, 1, 11, 0);
        scheduler.onSignals(List.of(buy("NKE", CANDIDATE, "盤中", 3, "37.32")), f.clock.instant());
        f.now(12, 1, 16, 31);
        scheduler.onSignals(List.of(buy("NKE", CHEAP, "收盤", 3, "37.80")), f.clock.instant());
        f.now(12, 1, 16, 36);
        scheduler.afterClose();

        assertNull(scheduler.account());
        assertFalse(Files.exists(f.reportFile()));
        assertTrue(f.messages().isEmpty());
        assertEquals(1, count(output.getOut(), "Paper trading not opened"));

        // 之後某一輪讀得到了，就在那一輪開戶；之前的訊號不會補
        PortfolioSheetReaderTest.writeDashboard(f.portfolioNow, 30_000);
        f.now(12, 1, 16, 40);
        scheduler.poll();
        assertMoney("30000.00", scheduler.account().initialCapital());
        assertTrue(scheduler.account().pending().isEmpty());
        assertTrue(scheduler.account().trades().isEmpty());
    }

    // ---- 進場 ----

    @Test
    void onlyConfiguredSourcesWithEnoughStrengthAreCandidates() throws Exception {
        // AC-7 (a)～(e)；(f) 見 CheapZoneSchedulerTest，report.enabled=false 見 SignalLogTest
        PaperTradingFixture f = fixture("candidates");
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        f.now(12, 1, 11, 0);
        scheduler.onSignals(List.of(
                buy("NKE", CANDIDATE, "盤中", 3, "37.32"),             // (b)
                buy("AAA", CANDIDATE, "盤中", 1, "50.00"),             // (c)
                buy("BBB", TradeSignal.CLOSE, "收盤", 3, "60.00"),     // (d)
                PaperTradingFixture.sell("CCC", "70.00")), f.clock.instant()); // (e)
        f.now(12, 1, 16, 31);
        scheduler.onSignals(List.of(buy("DDD", CHEAP, "收盤", 2, "40.00")), f.clock.instant()); // (a)

        assertEquals(List.of("NKE", "NKE"), scheduler.account().trades().stream().map(Trade::symbol).toList());
        assertEquals(List.of("DDD"), scheduler.account().pending().stream().map(Pending::symbol).toList());
    }

    @Test
    void intradaySignalFillsBothGroupsAndWritesEverySheet() throws Exception {
        // AC-8、AC-36、AC-41、AC-42
        PaperTradingFixture f = fixture("intraday");
        PaperTradingScheduler scheduler = holdingNke(f);

        PaperAccount account = scheduler.account();
        for (PaperGroup group : PaperGroup.values()) {
            Trade trade = trades(scheduler, group).get(0);
            assertEquals(80, trade.shares());
            assertMoney("37.32", trade.price());
            assertMoney("2985.60", trade.amount());
            assertMoney("2.39", trade.fee());
            assertMoney("27012.01", account.cash(group));
            assertEquals(d("37.3200"), account.position(group, "NKE").averageCost());
        }

        Map<String, List<List<Object>>> report = f.report();
        assertEquals(2, report.get(TRADES).size());
        List<List<Object>> holdings = report.get(HOLDINGS);
        assertEquals(2, holdings.size());
        assertNumber("38.6262", holdings.get(0).get(column(HOLDING_COLUMNS, "停利線")));
        assertNumber("34.7076", holdings.get(0).get(column(HOLDING_COLUMNS, "停損線")));
        assertNumber("39.12", holdings.get(1).get(column(HOLDING_COLUMNS, "停利線")));
        assertNumber("34.92", holdings.get(1).get(column(HOLDING_COLUMNS, "停損線")));
        assertNumber("1.2", holdings.get(1).get(column(HOLDING_COLUMNS, "ATR")));
        for (List<Object> row : holdings) {
            for (String header : List.of("收盤", "市值", "未實現損益", "報酬率", "持有天數")) {
                assertNull(row.get(column(HOLDING_COLUMNS, header)), header);
            }
            // 首次買進 12/01 + 28 天
            assertEquals(date(12, 29), row.get(column(HOLDING_COLUMNS, "時間停損檢查日")));
        }

        // 五個工作表；除了待成交都有「組別」；數字與日期存成數值
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(Files.readAllBytes(f.reportFile())))) {
            List<String> names = new ArrayList<>();
            workbook.forEach(sheet -> names.add(sheet.getSheetName()));
            assertEquals(List.of("設定", "交易明細", "目前持倉", "每日淨值", "待成交"), names);
            for (String name : List.of("設定", "交易明細", "目前持倉", "每日淨值")) {
                List<String> headers = new ArrayList<>();
                workbook.getSheet(name).getRow(0).forEach(cell -> headers.add(cell.getStringCellValue()));
                assertTrue(headers.contains("組別"), name);
            }
            Row trade = workbook.getSheet("交易明細").getRow(1);
            for (String header : List.of("日期", "時間（美東）", "股數", "成交價", "金額", "手續費", "現金餘額", "平均成本")) {
                assertEquals(CellType.NUMERIC, trade.getCell(column(TRADE_COLUMNS, header)).getCellType(), header);
            }
            Row setting = workbook.getSheet("設定").getRow(1);
            assertEquals(CellType.NUMERIC, setting.getCell(column(SETTINGS_COLUMNS, "停利 %")).getCellType());
        }

        List<String> messages = f.messages();
        assertEquals(2, messages.size());
        assertEquals("🧪 模擬買進 NKE 80 股 @ $37.32（第一組）", messages.get(0).lines().findFirst().orElseThrow());
        assertEquals("🧪 模擬買進 NKE 80 股 @ $37.32（第二組）", messages.get(1).lines().findFirst().orElseThrow());
        for (String message : messages) {
            assertFalse(SignalStrength.containsTradeSignal(message), message);
        }
        // 不是新的訊號來源：不寫訊號紀錄
        assertFalse(Files.exists(f.reportsDir.resolve("signal-log.xlsx")));
    }

    @Test
    void closeSignalIsQueuedAndFilledAtTheFirstTradeOfTheNextTradingDay() throws Exception {
        // AC-9
        PaperTradingFixture f = fixture("queued");
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        f.now(12, 1, 16, 31);
        scheduler.onSignals(List.of(buy("NKE", CHEAP, "收盤", 2, "37.80")), f.clock.instant());

        assertTrue(scheduler.account().trades().isEmpty());
        List<List<Object>> pending = f.report().get(PENDING);
        assertEquals(1, pending.size());
        assertEquals(date(12, 1), pending.get(0).get(0));
        assertEquals("NKE", pending.get(0).get(column(PENDING_COLUMNS, "代號")));
        assertEquals("收盤", pending.get(0).get(column(PENDING_COLUMNS, "訊號時段")));
        assertNumber("37.80", pending.get(0).get(column(PENDING_COLUMNS, "訊號價")));
        assertEquals(date(12, 2), pending.get(0).get(column(PENDING_COLUMNS, "預定成交日")));

        f.now(12, 2, 4, 20);
        f.firstTrade("NKE", date(12, 2), "37.32");
        scheduler.poll();

        assertEquals(2, scheduler.account().trades().size());
        scheduler.account().trades().forEach(trade -> assertMoney("37.32", trade.price()));
        assertTrue(scheduler.account().pending().isEmpty());
        assertTrue(f.report().get(PENDING).isEmpty());
        assertEquals("便宜區 ★★☆ 中｜訊號 12/01 收盤 $37.80", f.messages().get(0).lines().toList().get(1));

        // 週五收盤後的訊號 → 下週一
        f.now(12, 4, 16, 31);
        scheduler.onSignals(List.of(buy("AMD", CHEAP, "收盤", 2, "100.00")), f.clock.instant());
        assertEquals(date(12, 7), scheduler.account().pending().get(0).fillDate());
    }

    @Test
    void queuedOrderProcessedLateStillUsesTheFirstTradeOfTheDay() throws Exception {
        // AC-9：程式 11:00 才處理，成交價仍是盤前第一根
        PaperTradingFixture f = fixture("late");
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        f.now(12, 1, 16, 31);
        scheduler.onSignals(List.of(buy("NKE", CHEAP, "收盤", 2, "37.80")), f.clock.instant());

        f.now(12, 2, 11, 0);
        f.firstTrade("NKE", date(12, 2), "37.32");
        f.regular("NKE", "38.00");
        scheduler.poll();

        scheduler.account().trades().forEach(trade -> assertMoney("37.32", trade.price()));
        assertEquals(2, scheduler.account().trades().size());
    }

    @Test
    void postMarketSignalBeforeAHolidayFillsAfterIt() throws Exception {
        // AC-9：11/25（三）盤後 → 11/27（五）
        PaperTradingFixture f = fixture("holiday-queue");
        f.now(11, 25, 9, 0);
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        f.now(11, 25, 16, 40);
        scheduler.onSignals(List.of(buy("NKE", CANDIDATE, "盤後", 3, "37.00")), f.clock.instant());

        assertEquals(date(11, 27), scheduler.account().pending().get(0).fillDate());
    }

    @Test
    void withoutPreMarketTradesTheOrderWaitsForTheFirstRegularBar() throws Exception {
        // AC-10
        PaperTradingFixture f = fixture("regular-first");
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        f.now(12, 1, 16, 31);
        scheduler.onSignals(List.of(buy("NKE", CHEAP, "收盤", 2, "37.80")), f.clock.instant());

        f.now(12, 2, 9, 0);
        scheduler.poll();
        assertEquals(1, scheduler.account().pending().size());

        f.now(12, 2, 9, 31);
        f.firstTrade("NKE", date(12, 2), "37.40");
        scheduler.poll();
        assertEquals(2, scheduler.account().trades().size());
        scheduler.account().trades().forEach(trade -> assertMoney("37.40", trade.price()));
    }

    @Test
    void preMarketSignalFillsImmediatelyAtTheSignalPrice() throws Exception {
        // AC-12
        PaperTradingFixture f = fixture("pre");
        f.now(12, 1, 7, 0);
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();

        scheduler.onSignals(List.of(buy("NKE", CANDIDATE, "盤前", 2, "37.10")), f.clock.instant());

        assertTrue(scheduler.account().pending().isEmpty());
        Trade trade = trades(scheduler, PaperGroup.FIRST).get(0);
        assertEquals(80, trade.shares());
        assertMoney("37.10", trade.price());
        assertMoney("2968.00", trade.amount());
        assertMoney("2.37", trade.fee());
    }

    @Test
    void addOnOnALaterDayAndOnlyOnce() throws Exception {
        // AC-13、AC-41
        PaperTradingFixture f = fixture("add");
        PaperTradingScheduler scheduler = holdingNke(f);

        f.now(12, 7, 11, 0);
        f.regular("NKE", "35.00");
        scheduler.onSignals(List.of(buy("NKE", CANDIDATE, "盤中", 3, "35.00")), f.clock.instant());

        Trade add = trades(scheduler, PaperGroup.FIRST).get(1);
        assertEquals(Action.ADD, add.action());
        assertEquals(56, add.shares());
        assertMoney("1960.00", add.amount());
        assertMoney("1.57", add.fee());
        assertMoney("25050.44", add.cashAfter());
        assertEquals(d("36.3647"), scheduler.account().position(PaperGroup.FIRST, "NKE").averageCost());
        assertTrue(f.messages().stream().anyMatch(message ->
                message.startsWith("🧪 模擬加碼 NKE 56 股 @ $35.00（第一組）")), f.messages().toString());
        assertEquals("加碼", f.report().get(TRADES).get(2).get(column(TRADE_COLUMNS, "動作")));
        assertEquals("✓", f.report().get(HOLDINGS).get(0).get(column(HOLDING_COLUMNS, "已加碼（✓）")));

        int before = scheduler.account().trades().size();
        f.now(12, 8, 11, 0);
        f.regular("NKE", "35.50");
        scheduler.onSignals(List.of(buy("NKE", CANDIDATE, "盤中", 3, "35.50")), f.clock.instant());
        assertEquals(before, scheduler.account().trades().size());
    }

    @Test
    void sameDayBuyIsSkippedAndAddOnWaitsForTheNextTradingDay() throws Exception {
        // AC-20
        PaperTradingFixture f = fixture("same-day");
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        f.now(12, 1, 16, 31);
        scheduler.onSignals(List.of(buy("NKE", CHEAP, "收盤", 2, "37.80")), f.clock.instant());
        f.now(12, 2, 4, 20);
        f.firstTrade("NKE", date(12, 2), "37.32");
        scheduler.poll();
        assertEquals(2, scheduler.account().trades().size());

        f.now(12, 2, 11, 0);
        f.regular("NKE", "37.00");
        scheduler.onSignals(List.of(buy("NKE", CANDIDATE, "盤中", 2, "37.00")), f.clock.instant());
        assertEquals(2, scheduler.account().trades().size());

        f.now(12, 3, 11, 0);
        f.regular("NKE", "36.50");
        scheduler.onSignals(List.of(buy("NKE", CANDIDATE, "盤中", 2, "36.50")), f.clock.instant());
        assertEquals(4, scheduler.account().trades().size());
        assertEquals(Action.ADD, trades(scheduler, PaperGroup.FIRST).get(1).action());
    }

    @Test
    void groupsDecideIndependently() throws Exception {
        // AC-21：第一組冷卻中、第二組照常買；查不到 ATR 只有第二組略過
        PaperTradingFixture f = fixture("independent");
        PaperAccount seed = PaperTradingFixture.openAccount(date(12, 1));
        PaperTradingFixture.buyInto(seed, PaperGroup.FIRST, "NKE", "37.32", date(12, 1));
        seed.sell(PaperGroup.FIRST, "NKE", d("36.00"), d("0.0008"), date(12, 7), date(12, 7).atTime(11, 0),
                PaperAccount.ExitReason.STOP, null);
        f.seed(seed, date(12, 7));

        f.now(12, 8, 11, 0);
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.onSignals(List.of(buy("NKE", CANDIDATE, "盤中", 2, "36.00"),
                buy("XYZ", CANDIDATE, "盤中", 2, "20.00")), f.clock.instant());

        assertNull(scheduler.account().position(PaperGroup.FIRST, "NKE"));
        assertNotNull(scheduler.account().position(PaperGroup.SECOND, "NKE"));
        assertNotNull(scheduler.account().position(PaperGroup.FIRST, "XYZ"));
        assertNull(scheduler.account().position(PaperGroup.SECOND, "XYZ"));
    }

    @Test
    void queuedOrdersAreFilledBySignalTimeThenStrengthThenSymbol() throws Exception {
        // AC-22：第一組已經持有 5 檔
        PaperTradingFixture f = fixture("order");
        PaperAccount seed = PaperTradingFixture.openAccount(date(12, 1));
        for (String symbol : List.of("P1", "P2", "P3", "P4", "P5")) {
            PaperTradingFixture.buyInto(seed, PaperGroup.FIRST, symbol, "10.00", date(12, 1));
        }
        f.seed(seed, date(12, 1));
        for (String symbol : List.of("AAA", "BBB", "CCC")) {
            f.atr(symbol, "1.00");
            f.firstTrade(symbol, date(12, 2), "50.00");
        }

        f.now(12, 1, 16, 31);
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.onSignals(List.of(buy("BBB", CHEAP, "收盤", 2, "51.00"), buy("AAA", CHEAP, "收盤", 3, "51.00")),
                f.clock.instant());
        f.now(12, 1, 16, 40);
        scheduler.onSignals(List.of(buy("CCC", CANDIDATE, "盤後", 3, "51.00")), f.clock.instant());
        f.now(12, 2, 4, 20);
        scheduler.poll();

        List<Trade> first = trades(scheduler, PaperGroup.FIRST);
        assertEquals("AAA", first.get(first.size() - 1).symbol());
        assertEquals(6, scheduler.account().positions(PaperGroup.FIRST).size());
        assertNull(scheduler.account().position(PaperGroup.FIRST, "BBB"));
        assertNull(scheduler.account().position(PaperGroup.FIRST, "CCC"));
        assertEquals(List.of("AAA", "BBB", "CCC"),
                trades(scheduler, PaperGroup.SECOND).stream().map(Trade::symbol).toList());
    }

    @Test
    void skippedSignalsAreOnlyLoggedAndCountedInTheSummary(CapturedOutput output) throws Exception {
        // AC-19、AC-43、AC-44
        PaperTradingFixture f = fixture("skips");
        f.earnings(new EarningsEvent("NKE", date(12, 16), "bmo", null));
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        f.now(12, 1, 16, 31);
        scheduler.onSignals(List.of(buy("NKE", CHEAP, "收盤", 2, "37.80")), f.clock.instant());
        f.now(12, 2, 4, 20);
        f.firstTrade("NKE", date(12, 2), "37.32");
        scheduler.poll();

        assertTrue(scheduler.account().trades().isEmpty());
        assertTrue(f.messages().isEmpty());
        assertTrue(output.getOut().contains("Paper trading 第一組 skipped NKE: 財報將至"), output.getOut());
        assertTrue(output.getOut().contains("Paper trading 第二組 skipped NKE: 財報將至"), output.getOut());

        f.now(12, 2, 16, 36);
        scheduler.afterClose();
        String summary = f.messages().get(0);
        assertEquals(2, count(summary, "　略過：財報將至 1"), summary);
    }

    // ---- 出場 ----

    @Test
    void onlyRegularSessionQuotesTriggerExits() throws Exception {
        // AC-23、AC-24
        PaperTradingFixture f = fixture("sessions");
        PaperTradingScheduler scheduler = holdingNke(f);

        f.now(12, 2, 8, 0);
        f.quote("NKE", MarketSession.PRE, "39.50");
        scheduler.poll();
        f.now(12, 2, 17, 0);
        f.quote("NKE", MarketSession.POST, "30.00");
        scheduler.poll();
        assertEquals(2, scheduler.account().trades().size());

        // 第一組停利線 38.6262、第二組 39.12
        f.now(12, 3, 11, 0);
        f.regular("NKE", "39.11");
        scheduler.poll();
        assertNull(scheduler.account().position(PaperGroup.FIRST, "NKE"));
        assertNotNull(scheduler.account().position(PaperGroup.SECOND, "NKE"));
        f.now(12, 3, 11, 1);
        f.regular("NKE", "39.12");
        scheduler.poll();
        assertNull(scheduler.account().position(PaperGroup.SECOND, "NKE"));
        assertEquals("停利", trades(scheduler, PaperGroup.SECOND).get(1).exitReason());
    }

    @Test
    void takeProfitSellComputesTheRealizedResult() throws Exception {
        // AC-25、AC-41
        PaperTradingFixture f = fixture("take-profit");
        PaperTradingScheduler scheduler = holdingNke(f);

        f.now(12, 3, 11, 0);
        f.regular("NKE", "38.70");
        scheduler.poll();

        Trade sell = trades(scheduler, PaperGroup.FIRST).get(1);
        assertEquals(80, sell.shares());
        assertMoney("38.70", sell.price());
        assertMoney("3096.00", sell.amount());
        assertMoney("2.48", sell.fee());
        assertMoney("105.53", sell.realized());
        assertEquals(2, sell.holdingDays());
        assertMoney("30105.53", scheduler.account().cash(PaperGroup.FIRST));
        List<String> lines = f.messages().get(2).lines().toList();
        assertEquals("🧪 模擬賣出 NKE 80 股 @ $38.70（第一組）", lines.get(0));
        assertEquals("停利｜損益 +$105.53（+3.53%）｜持有 2 天", lines.get(1));

        List<Object> row = f.report().get(TRADES).get(2);
        assertEquals("賣出", row.get(column(TRADE_COLUMNS, "動作")));
        assertEquals("停利", row.get(column(TRADE_COLUMNS, "出場原因")));
        assertEquals("觀察買點", row.get(column(TRADE_COLUMNS, "來源")));
        assertEquals("盤中", row.get(column(TRADE_COLUMNS, "訊號時段")));
        assertNumber("37.32", row.get(column(TRADE_COLUMNS, "訊號價")));
        assertNumber("105.53", row.get(column(TRADE_COLUMNS, "已實現損益")));
        assertNumber("0.035318", row.get(column(TRADE_COLUMNS, "報酬率")));
        assertNumber("2", row.get(column(TRADE_COLUMNS, "持有天數")));
        assertNumber("37.32", row.get(column(TRADE_COLUMNS, "平均成本")));
        assertNotNull(scheduler.account().position(PaperGroup.SECOND, "NKE"));
    }

    /** 第一組在 firstBuy 以 37.32 買進 NKE 的報表；開戶日 openDate。 */
    private PaperTradingFixture seededNke(String name, LocalDate openDate, LocalDate firstBuy) throws Exception {
        PaperTradingFixture f = fixture(name);
        PaperAccount seed = PaperTradingFixture.openAccount(openDate);
        PaperTradingFixture.buyInto(seed, PaperGroup.FIRST, "NKE", "37.32", firstBuy);
        f.seed(seed, firstBuy);
        return f;
    }

    @Test
    void timeStopIsCheckedOnceOnTheCheckDate() throws Exception {
        // AC-26：首次買進 12/02，檢查日 12/30
        PaperTradingFixture kept = seededNke("time-kept", date(12, 1), date(12, 2));
        kept.now(12, 30, 11, 0);
        kept.regular("NKE", "37.50");
        PaperTradingScheduler scheduler = kept.scheduler();
        scheduler.poll();
        Position position = scheduler.account().position(PaperGroup.FIRST, "NKE");
        assertTrue(position.timeStopChecked());
        List<Object> row = kept.report().get(HOLDINGS).get(0);
        assertEquals(date(12, 30), row.get(column(HOLDING_COLUMNS, "時間停損檢查日")));
        assertEquals("✓", row.get(column(HOLDING_COLUMNS, "時間停損已檢查（✓）")));
        kept.now(12, 31, 11, 0);
        kept.regular("NKE", "37.00");
        scheduler.poll();
        assertNotNull(scheduler.account().position(PaperGroup.FIRST, "NKE"));

        PaperTradingFixture sold = seededNke("time-sold", date(12, 1), date(12, 2));
        sold.now(12, 30, 11, 0);
        sold.regular("NKE", "37.00");
        PaperTradingScheduler seller = sold.scheduler();
        seller.poll();
        Trade sell = trades(seller, PaperGroup.FIRST).get(1);
        assertEquals("時間停損", sell.exitReason());
        assertEquals(28, sell.holdingDays());

        // 首次買進 11/27 → 12/25 休市 → 12/28（一）檢查
        PaperTradingFixture holiday = seededNke("time-holiday", date(11, 27), date(11, 27));
        holiday.now(12, 24, 11, 0);
        holiday.regular("NKE", "37.00");
        PaperTradingScheduler waiting = holiday.scheduler();
        waiting.poll();
        assertEquals(date(12, 28), holiday.report().get(HOLDINGS).get(0).get(column(HOLDING_COLUMNS, "時間停損檢查日")));
        assertNotNull(waiting.account().position(PaperGroup.FIRST, "NKE"));
        holiday.now(12, 28, 11, 0);
        holiday.regular("NKE", "37.00");
        waiting.poll();
        assertEquals("時間停損", trades(waiting, PaperGroup.FIRST).get(1).exitReason());
    }

    @Test
    void sellsBeforeEarnings() throws Exception {
        // AC-27：財報 12/18（五）盤前 → 12/17 賣；12/16 不賣
        PaperTradingFixture bmo = seededNke("bmo", date(12, 1), date(12, 2));
        bmo.earnings(new EarningsEvent("NKE", date(12, 18), "bmo", null));
        bmo.now(12, 16, 11, 0);
        bmo.regular("NKE", "37.50");
        PaperTradingScheduler scheduler = bmo.scheduler();
        scheduler.poll();
        assertNotNull(scheduler.account().position(PaperGroup.FIRST, "NKE"));
        assertEquals(date(12, 17), bmo.report().get(HOLDINGS).get(0).get(column(HOLDING_COLUMNS, "財報出場日")));
        assertEquals("盤前", bmo.report().get(HOLDINGS).get(0).get(column(HOLDING_COLUMNS, "財報時段")));
        bmo.now(12, 17, 9, 31);
        bmo.regular("NKE", "37.50");
        scheduler.poll();
        assertEquals("財報前出場", trades(scheduler, PaperGroup.FIRST).get(1).exitReason());

        // 盤後公布 → 財報日當天
        PaperTradingFixture amc = seededNke("amc", date(12, 1), date(12, 2));
        amc.earnings(new EarningsEvent("NKE", date(12, 18), "amc", null));
        amc.now(12, 17, 11, 0);
        amc.regular("NKE", "37.50");
        PaperTradingScheduler afterClose = amc.scheduler();
        afterClose.poll();
        assertNotNull(afterClose.account().position(PaperGroup.FIRST, "NKE"));
        amc.now(12, 18, 11, 0);
        amc.regular("NKE", "37.50");
        afterClose.poll();
        assertEquals("財報前出場", trades(afterClose, PaperGroup.FIRST).get(1).exitReason());

        // 財報已經公布就不補
        PaperTradingFixture published = seededNke("published", date(12, 1), date(12, 2));
        published.earnings(new EarningsEvent("NKE", date(12, 18), "bmo", null));
        published.now(12, 18, 11, 0);
        published.regular("NKE", "37.50");
        PaperTradingScheduler late = published.scheduler();
        late.poll();
        assertNotNull(late.account().position(PaperGroup.FIRST, "NKE"));
    }

    @Test
    void stopWinsWhenTheTimeStopIsDueToo() throws Exception {
        // AC-28
        PaperTradingFixture f = seededNke("priority", date(12, 1), date(12, 2));
        f.now(12, 30, 11, 0);
        f.regular("NKE", "34.70");
        PaperTradingScheduler scheduler = f.scheduler();

        scheduler.poll();

        assertEquals("停損", trades(scheduler, PaperGroup.FIRST).get(1).exitReason());
    }

    @Test
    void sellSignalsDoNotTouchPaperPositions() throws Exception {
        // AC-29
        PaperTradingFixture f = fixture("ignore-sell");
        PaperTradingScheduler scheduler = holdingNke(f);
        Files.writeString(f.settingsFile.resolveSibling("muted-symbols.txt"), "NKE\n");

        f.now(12, 2, 11, 0);
        scheduler.onSignals(List.of(PaperTradingFixture.sell("NKE", "30.00")), f.clock.instant());
        assertEquals(2, scheduler.account().trades().size());

        f.regular("NKE", "34.70");
        scheduler.poll();
        assertEquals("停損", trades(scheduler, PaperGroup.FIRST).get(1).exitReason());
        assertEquals("停損", trades(scheduler, PaperGroup.SECOND).get(1).exitReason());
    }

    // ---- 收盤 ----

    @Test
    void afterCloseUpdatesHoldingsWritesDailyNavAndSendsTheSummary() throws Exception {
        // AC-37、AC-43
        PaperTradingFixture f = fixture("after-close");
        PaperTradingScheduler scheduler = holdingNke(f);
        f.dailyBars("NKE", List.of(new DailyBar(date(12, 1), d("37.50"), d("36.80"), d("37.00"), 1_000)));

        f.now(12, 1, 16, 36);
        scheduler.afterClose();

        Map<String, List<List<Object>>> report = f.report();
        for (List<Object> row : report.get(HOLDINGS)) {
            assertNumber("37", row.get(column(HOLDING_COLUMNS, "收盤")));
            assertNumber("2960", row.get(column(HOLDING_COLUMNS, "市值")));
            assertNumber("-27.99", row.get(column(HOLDING_COLUMNS, "未實現損益")));
            assertNumber("-0.009368", row.get(column(HOLDING_COLUMNS, "報酬率")));
            assertNumber("0", row.get(column(HOLDING_COLUMNS, "持有天數")));
        }
        List<List<Object>> nav = report.get(NAV);
        assertEquals(2, nav.size());
        assertEquals(date(12, 1), nav.get(0).get(0));
        assertNumber("27012.01", nav.get(0).get(2));
        assertNumber("2960", nav.get(0).get(3));
        assertNumber("29972.01", nav.get(0).get(4));
        assertNumber("1", nav.get(0).get(12));

        String summary = f.messages().get(2);
        List<String> lines = summary.lines().toList();
        assertEquals("🧪 模擬交易｜12/01（二）收盤", lines.get(0));
        assertEquals("第一組｜淨值 $29,972.01（今日 -0.09%）", lines.get(1));
        assertEquals("　持倉 1/6 檔｜今日 買 1、賣 0｜已實現 $0.00", lines.get(3));
        assertEquals("　・NKE 80 股 均價 37.32｜收盤 37.00（-0.86%）", lines.get(4));
        assertTrue(lines.contains("第二組｜淨值 $29,972.01（今日 -0.09%）"), summary);
    }

    @Test
    void summaryIsSentEvenWithoutTradesOrPositions() throws Exception {
        // AC-43
        PaperTradingFixture f = fixture("quiet");
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        f.now(12, 4, 16, 36);

        scheduler.afterClose();

        List<String> lines = f.messages().get(0).lines().toList();
        assertEquals("🧪 模擬交易｜12/04（五）收盤", lines.get(0));
        assertTrue(lines.contains("　持倉 0/6 檔｜今日 買 0、賣 0｜已實現 $0.00"), lines.toString());
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("第二組｜淨值 $30,000.00")), lines.toString());
    }

    @Test
    void holidayAfterCloseWritesNothing() throws Exception {
        // AC-40：2026-11-26 感恩節
        PaperTradingFixture f = fixture("thanksgiving");
        f.now(11, 25, 9, 0);
        PaperTradingScheduler scheduler = f.scheduler();
        scheduler.poll();
        f.now(11, 26, 16, 36);

        scheduler.afterClose();

        assertTrue(f.report().get(NAV).isEmpty());
        assertTrue(f.messages().isEmpty());
    }

    // ---- 資料 ----

    @Test
    void heldSymbolsStayTrackedUntilSold() throws Exception {
        // AC-45：持有期間一直取報價、更新 ATR 與財報日；賣出後不再追蹤
        PaperTradingFixture f = fixture("tracked");
        PaperTradingScheduler scheduler = holdingNke(f);
        assertEquals(Set.of("NKE"), scheduler.trackedSymbols());

        f.now(12, 2, 11, 0);
        f.regular("NKE", "37.00");
        scheduler.poll();
        verify(f.volatility).ensure(eq(Set.of("NKE")), any());
        verify(f.yahoo, org.mockito.Mockito.atLeastOnce()).getQuote(eq("NKE"), any());

        f.regular("NKE", "40.00");
        scheduler.poll();
        assertEquals(Set.of(), scheduler.trackedSymbols());
    }

    @Test
    void disabledMeansNoBeanSoNothingIsReadWrittenOrSent() throws Exception {
        // AC-46：enabled=false 時整個排程不存在（不讀設定檔與 Dashboard、不寫報表、不發 🧪 訊息）
        PaperTradingFixture f = fixture("disabled");
        org.springframework.boot.test.context.runner.ApplicationContextRunner runner =
                new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                        .withBean(idv.anlick.stock.api.YahooChartApi.class, () -> f.yahoo)
                        .withBean(idv.anlick.stock.service.VolatilityService.class, () -> f.volatility)
                        .withBean(idv.anlick.stock.service.EarningsCalendarService.class, () -> f.earnings)
                        .withBean(idv.anlick.stock.api.TelegramApi.class, () -> f.telegram)
                        .withBean(idv.anlick.stock.service.ExcelReportWriter.class)
                        .withBean(java.time.Clock.class, () -> f.clock)
                        .withBean(LedgerHoldingsSource.class, LedgerHoldingsSource::xlsx)
                        .withUserConfiguration(PaperTradingScheduler.class);

        runner.withPropertyValues("stock.paper-trading.enabled=false")
                .run(context -> assertTrue(context.getBeansOfType(PaperTradingScheduler.class).isEmpty()));
        runner.withPropertyValues("stock.paper-trading.enabled=true")
                .run(context -> assertEquals(1, context.getBeansOfType(PaperTradingScheduler.class).size()));
        // 預設（沒有設定）就是啟用
        runner.run(context -> assertEquals(1, context.getBeansOfType(PaperTradingScheduler.class).size()));
        assertTrue(f.messages().isEmpty());
    }

    @Test
    void readsNothingBeforeOpeningExceptTheDashboard() throws Exception {
        // 還沒開戶前的訊號不排入待成交（AC-6），也不會建立報表
        PaperTradingFixture f = fixture("not-open");
        Files.delete(f.portfolioNow);
        PaperTradingScheduler scheduler = f.scheduler();
        f.now(12, 1, 16, 31);

        scheduler.onSignals(List.of(buy("NKE", CHEAP, "收盤", 3, "37.80")), f.clock.instant());

        assertNull(scheduler.account());
        verify(f.yahoo, never()).getFirstTrade(any(), any(), any());
        assertFalse(Files.exists(f.reportsDir));
    }
}
