package idv.anlick.stock.task;

import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 持股快照寫進 SQLite（規格 2b AC-22）。假的 portfolio-now.xlsx（AAA、BBB 持有中）、假日 K、假財報日，
 * 資料庫是範例帳本的複本；全部是虛構資料，建立在測試的暫存資料夾，不連網、不發 Telegram。
 */
@ExtendWith(OutputCaptureExtension.class)
class AfterCloseLedgerSnapshotTest {

    private static final Instant NOW = Instant.parse("2026-12-04T21:35:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 4);
    private static final String WEB_EDITED_AT = "2026-12-04T01:00:30Z";
    /** 假資料的收盤價（log 不能出現）。 */
    private static final String AAA_CLOSE = "12.3456";
    private static final String BBB_CLOSE = "21.5789";

    @TempDir
    static Path shared;
    private static Path sample;

    @TempDir
    Path dir;

    private final YahooChartApi yahoo = mock(YahooChartApi.class);
    private final EarningsCalendarService earnings = mock(EarningsCalendarService.class);
    private final SignalLog signalLog = mock(SignalLog.class);
    private ReportExporter exporter;

    @BeforeAll
    static void createSample() throws Exception {
        sample = LedgerTestDatabases.sample(shared);
    }

    @BeforeEach
    void setUp() throws Exception {
        LedgerTestDatabases.copy(sample, db());
        LedgerTestDatabases.webEdited(db(), WEB_EDITED_AT);
        writePortfolio();
        bars(TODAY, AAA_CLOSE, BBB_CLOSE);
        when(earnings.upcoming(TODAY)).thenReturn(List.of(
                new EarningsEvent("AAA", LocalDate.of(2027, 1, 28), "amc", null)));
        exporter = spy(new ReportExporter(new ExcelReportWriter(), true, reports().toString(),
                "daily-briefing.xlsx", "premarket-summary.xlsx"));
    }

    private Path db() {
        return dir.resolve("data/portfolio-ledger.db");
    }

    private Path reports() {
        return dir.resolve("reports");
    }

    private Path workbook() {
        return dir.resolve("portfolio-now.xlsx");
    }

    private AfterCloseReportScheduler scheduler(Path db) {
        return new AfterCloseReportScheduler(yahoo, earnings, exporter, signalLog, Clock.fixed(NOW, ZoneOffset.UTC),
                workbook().toString(), new BigDecimal("2"), new BigDecimal("1.5"), new LedgerDatabase(db.toString()));
    }

    /** 和 PortfolioSheetReaderTest 同一類的假活頁簿：Holdings 依標題讀 Ticker、持有股數、平均成本。 */
    private void writePortfolio() throws Exception {
        try (XSSFWorkbook book = new XSSFWorkbook()) {
            XSSFSheet holdings = book.createSheet("Holdings");
            Row header = holdings.createRow(4);
            String[] headers = {"Ticker", "持有股數", "平均成本 (USD)"};
            for (int i = 0; i < headers.length; i++) {
                header.createCell(i).setCellValue(headers[i]);
            }
            Object[][] rows = {{"AAA", 90, 10.5}, {"BBB", 10, 20}};
            for (int r = 0; r < rows.length; r++) {
                Row row = holdings.createRow(5 + r);
                row.createCell(0).setCellValue((String) rows[r][0]);
                row.createCell(1).setCellValue(((Number) rows[r][1]).doubleValue());
                row.createCell(2).setCellValue(((Number) rows[r][2]).doubleValue());
            }
            XSSFSheet settings = book.createSheet("Settings");
            settings.createRow(0).createCell(0).setCellValue("Ticker");
            settings.createRow(1).createCell(0).setCellValue("AAA");
            settings.createRow(2).createCell(0).setCellValue("BBB");
            try (OutputStream output = Files.newOutputStream(workbook())) {
                book.write(output);
            }
        }
    }

    /** 60 根日 K，最後一根是 last，收盤是 close；前面的收盤緩慢上升（MA20、MA50、ATR 都有值）。 */
    private void bars(LocalDate last, String aaa, String bbb) {
        when(yahoo.getDailyBars(eq("AAA"), eq(NOW), eq(true))).thenReturn(series(last, new BigDecimal("11"), aaa));
        when(yahoo.getDailyBars(eq("BBB"), eq(NOW), eq(true))).thenReturn(series(last, new BigDecimal("20"), bbb));
    }

    private static List<DailyBar> series(LocalDate last, BigDecimal start, String close) {
        List<DailyBar> bars = new ArrayList<>();
        for (int i = 59; i >= 1; i--) {
            BigDecimal price = start.add(new BigDecimal("0.01").multiply(BigDecimal.valueOf(60 - i)));
            bars.add(new DailyBar(last.minusDays(i), price.add(new BigDecimal("0.2")),
                    price.subtract(new BigDecimal("0.2")), price, 1000));
        }
        BigDecimal today = new BigDecimal(close);
        bars.add(new DailyBar(last, today.add(new BigDecimal("0.3")), today.subtract(new BigDecimal("0.3")), today,
                1000));
        return bars;
    }

    /** 這一輪交給 Excel 的持股快照，用同一個方法算出「持股」工作表的列。 */
    private List<List<Object>> sheetRows(int call) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReportExporter.HoldingSnapshot>> captor = ArgumentCaptor.forClass(List.class);
        verify(exporter, times(call)).exportHoldings(eq(TODAY), captor.capture());
        return ReportExporter.holdingsSheets(TODAY, captor.getValue()).get(0).rows();
    }

    private List<List<Object>> snapshots(Path db) throws Exception {
        return LedgerTestDatabases.dump(db).get("holdings_snapshots");
    }

    private static List<List<Object>> on(List<List<Object>> rows, String date) {
        return rows.stream().filter(row -> date.equals(row.get(0))).toList();
    }

    /** 22 欄相同：數字誤差 1e-9、空白是 NULL、日期是 yyyy-MM-dd。 */
    private static void assertSameRows(List<List<Object>> expected, List<List<Object>> actual) {
        assertEquals(expected.size(), actual.size(), actual.toString());
        for (int r = 0; r < expected.size(); r++) {
            List<Object> want = expected.get(r);
            List<Object> got = actual.get(r);
            assertEquals(22, want.size());
            assertEquals(22, got.size());
            for (int c = 0; c < 22; c++) {
                Object w = want.get(c);
                Object g = got.get(c);
                String where = "row " + r + " column " + (c + 1);
                if (w == null) {
                    assertNull(g, where);
                } else if (w instanceof Number number) {
                    assertTrue(g instanceof Number, where + ": " + g);
                    assertEquals(number.doubleValue(), ((Number) g).doubleValue(), 1e-9, where);
                } else if (w instanceof LocalDate date) {
                    assertEquals(date.toString(), g, where);
                } else {
                    assertEquals(w, g, where);
                }
            }
        }
    }

    private Set<String> files(Path folder) throws Exception {
        Set<String> names = new TreeSet<>();
        if (Files.isDirectory(folder)) {
            try (Stream<Path> paths = Files.list(folder)) {
                paths.forEach(path -> names.add(path.getFileName().toString()));
            }
        }
        return names;
    }

    private static long lines(CapturedOutput output, String text) {
        return output.getAll().lines().filter(line -> line.contains(text)).count();
    }

    @SuppressWarnings("unchecked")
    private void verifyReturnsUpdated() {
        verify(signalLog).updateReturns(any(Function.class), eq(TODAY));
    }

    @Test
    @DisplayName("AC-22：寫進 2026-12-04 的 2 列，22 欄和同一輪的「持股」工作表相同；revision、旗標不變，沒有備份；log 沒有收盤價")
    void writesTheHoldingsSheetRows(CapturedOutput output) throws Exception {
        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db());
        assertDoesNotThrow(scheduler(db())::afterClose);

        List<List<Object>> expected = sheetRows(1);
        assertEquals(2, expected.size());
        List<List<Object>> rows = snapshots(db());
        assertEquals(2, on(rows, "2026-12-04").size());
        assertSameRows(expected, rows);
        assertEquals("AAA", rows.get(0).get(1));
        assertEquals("2027-01-28", rows.get(0).get(19), "下次財報是 yyyy-MM-dd");
        assertNull(rows.get(1).get(19), "BBB 沒有財報日 → NULL");
        assertNull(rows.get(0).get(21), "備註空白 → NULL");
        assertTrue(Files.exists(reports().resolve("holdings-snapshot.xlsx")), "Excel 照常寫出");
        verifyReturnsUpdated();

        Map<String, List<List<Object>>> after = LedgerTestDatabases.dump(db());
        after.remove("holdings_snapshots");
        before.remove("holdings_snapshots");
        assertEquals(List.of(), after.remove("parallel_checks"), "版本 3 升到 4 時補上的比對紀錄表是空的");
        assertEquals(before, after, "revision、web_edited_at 與帳本資料不變");
        assertEquals("0", LedgerTestDatabases.query(db(), "SELECT value FROM meta WHERE name = 'revision'"));
        assertEquals(WEB_EDITED_AT,
                LedgerTestDatabases.query(db(), "SELECT value FROM meta WHERE name = 'web_edited_at'"));
        assertEquals(Set.of("portfolio-ledger.db"), files(db().getParent()), "沒有備份檔");
        assertFalse(Files.exists(dir.resolve("backups")));
        assertFalse(output.getAll().contains(AAA_CLOSE), "log 不印收盤價");
        assertFalse(output.getAll().contains(BBB_CLOSE), "log 不印收盤價");
    }

    @Test
    @DisplayName("AC-22：收盤價不同再跑一次 → 同一天仍是 2 列、數字是新的；先放好的 2026-12-03 列不變")
    void replacesTheSameDay() throws Exception {
        LedgerTestDatabases.execute(db(), "INSERT INTO holdings_snapshots (snapshot_date, ticker, shares, close, "
                + "note) VALUES ('2026-12-03', 'AAA', 90, 12, '前一天')");
        List<List<Object>> previous = on(snapshots(db()), "2026-12-03");
        assertEquals(1, previous.size());

        scheduler(db()).afterClose();
        bars(TODAY, "13.25", "22.75");
        scheduler(db()).afterClose();

        List<List<Object>> rows = snapshots(db());
        assertEquals(previous, on(rows, "2026-12-03"));
        List<List<Object>> today = on(rows, "2026-12-04");
        assertSameRows(sheetRows(2), today);
        assertEquals(13.25, ((Number) today.get(0).get(4)).doubleValue(), 1e-9);
        assertEquals(22.75, ((Number) today.get(1).get(4)).doubleValue(), 1e-9);
    }

    @Test
    @DisplayName("AC-22：沒有當日日 K（休市）→ 沒有新的列")
    void skipsHolidays() throws Exception {
        bars(TODAY.minusDays(1), AAA_CLOSE, BBB_CLOSE);
        assertDoesNotThrow(scheduler(db())::afterClose);
        assertEquals(List.of(), snapshots(db()));
        verifyReturnsUpdated();
    }

    @Test
    @DisplayName("AC-22：資料庫不存在 → Excel 照常，不建立資料庫，跑兩輪 INFO 只有一行")
    void missingDatabase(CapturedOutput output) throws Exception {
        Path missing = dir.resolve("none/portfolio-ledger.db");
        AfterCloseReportScheduler scheduler = scheduler(missing);
        assertDoesNotThrow(scheduler::afterClose);
        assertDoesNotThrow(scheduler::afterClose);
        assertTrue(Files.exists(reports().resolve("holdings-snapshot.xlsx")));
        assertFalse(Files.exists(missing.getParent()));
        assertEquals(1, lines(output, "Ledger holdings snapshot skipped"), output.getAll());
    }

    @Test
    @DisplayName("AC-22：版本 5（階段 4 起 4 是認得的版本）→ Excel 照常，位元組不變，跑兩輪 WARN 只有一行")
    void unknownVersion(CapturedOutput output) throws Exception {
        LedgerTestDatabases.toVersion(db(), 5);
        byte[] bytes = Files.readAllBytes(db());
        AfterCloseReportScheduler scheduler = scheduler(db());
        assertDoesNotThrow(scheduler::afterClose);
        assertDoesNotThrow(scheduler::afterClose);
        assertTrue(Files.exists(reports().resolve("holdings-snapshot.xlsx")));
        assertArrayEquals(bytes, Files.readAllBytes(db()));
        assertEquals(Set.of("portfolio-ledger.db"), files(db().getParent()));
        assertEquals(1, lines(output, "Ledger holdings snapshot failed"), output.getAll());
    }

    @Test
    @DisplayName("AC-22：版本 2 → 升到 4（階段 4）並寫入")
    void upgradesVersion2() throws Exception {
        LedgerTestDatabases.toVersion2(db());
        scheduler(db()).afterClose();
        assertEquals(4, ((Number) LedgerTestDatabases.query(db(), "PRAGMA user_version")).intValue());
        assertSameRows(sheetRows(1), snapshots(db()));
    }

    @Test
    @DisplayName("AC-22：Excel 寫不進去 → 資料庫照常寫入，訊號紀錄照常更新")
    void excelFailureDoesNotStopTheDatabase() throws Exception {
        Files.writeString(reports(), "not a folder");
        assertDoesNotThrow(scheduler(db())::afterClose);
        assertFalse(Files.isDirectory(reports()));
        assertSameRows(sheetRows(1), snapshots(db()));
        verifyReturnsUpdated();
    }

    @Test
    @DisplayName("AC-22：Excel 丟出非預期的例外 → 資料庫照常寫入，訊號紀錄照常更新")
    void excelExceptionDoesNotStopTheDatabase() throws Exception {
        org.mockito.Mockito.doThrow(new IllegalStateException("boom")).when(exporter)
                .exportHoldings(eq(TODAY), any());
        assertDoesNotThrow(scheduler(db())::afterClose);
        assertSameRows(sheetRows(1), snapshots(db()));
        verifyReturnsUpdated();
    }

    @Test
    @DisplayName("AC-22：資料庫檔是隨機位元組 → Excel 照常寫出，訊號紀錄照常更新，檔案不變")
    void brokenDatabaseDoesNotStopExcel() throws Exception {
        byte[] random = new byte[8192];
        new Random(42).nextBytes(random);
        Files.write(db(), random);
        assertDoesNotThrow(scheduler(db())::afterClose);
        assertTrue(Files.exists(reports().resolve("holdings-snapshot.xlsx")));
        assertArrayEquals(random, Files.readAllBytes(db()));
        verifyReturnsUpdated();
    }

    @Test
    @DisplayName("AC-22：沒有持股（xlsx 讀不到）→ 不寫資料庫，訊號紀錄照常更新")
    void noHoldingsNoRows() throws Exception {
        Files.delete(workbook());
        when(yahoo.getDailyBars(anyString(), eq(NOW), eq(true))).thenReturn(List.of());
        assertDoesNotThrow(scheduler(db())::afterClose);
        assertEquals(List.of(), snapshots(db()));
        verifyReturnsUpdated();
    }
}
