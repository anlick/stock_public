package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.MacroEvent;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.model.SessionSummary;
import idv.anlick.stock.model.VolatilityStats;
import idv.anlick.stock.service.CheapZone;
import idv.anlick.stock.service.CheapZoneCause;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.ExcelReportWriter.Column;
import idv.anlick.stock.service.ExcelReportWriter.SheetData;
import idv.anlick.stock.service.MacroEventLoader;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.PaperAccount;
import idv.anlick.stock.service.PaperGroup;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.StockSymbolFileLoader;
import idv.anlick.stock.service.TradeSignal;
import idv.anlick.stock.service.VolatilityService;
import idv.anlick.stock.service.VolatilityService.CorrelationGroup;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.ClientAnchor;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.util.CellAddress;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFComment;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 便宜區工作表的 MA50 欄、MA20 < MA50 的淺綠色、標題註解，以及舊列補 MA50。 */
class ReportExporterCheapZoneTest {

    private static final LocalDate D0 = LocalDate.of(2026, 11, 27);
    private static final LocalDate D1 = LocalDate.of(2026, 11, 30);
    private static final LocalDate D2 = LocalDate.of(2026, 12, 1);

    private static final String CHEAP_ZONE = "便宜區";
    private static final String VOLATILITY = "波動度";
    private static final int MA20 = 9;
    private static final int MA50 = 10;
    private static final int VOLATILITY_MA50 = 13;
    private static final String GREEN = "C6EFCE";
    private static final String HELD_GREEN = "92D050";

    private static final List<String> HEADERS = List.of("日期", "代號", "便宜區", "成因", "符合條件數", "收盤", "當日漲跌",
            "便宜價", "距便宜價", "MA20", "MA50", "ATR", "距 MA20（×ATR）", "① 低於 MA20", "① 價位", "RSI(14)",
            "② RSI 偏低", "② 價位", "52 週低", "52 週高", "52 週位置", "③ 52 週低檔", "③ 價位", "長期均線", "長期均線值",
            "日 K 日期");
    private static final String NOTE = "綠色 = MA20 < MA50（均線偏空，可能繼續跌），不是買進訊號。\n"
            + "現價若也低於 MA20，就是 現價 < MA20 < MA50。\n"
            + "買進價位請參考同一列的「便宜價」。";

    @TempDir
    Path tempDir;

    private final ExcelReportWriter writer = new ExcelReportWriter();

    /** 一檔股票當天的均線；缺資料為 null。 */
    private record Ma(String symbol, String ma20, String ma50, boolean inZone) {

        Ma(String symbol, String ma20, String ma50) {
            this(symbol, ma20, ma50, false);
        }
    }

    // ---- 欄位與標色 ----

    @Test
    void ma50ColumnFollowsMa20() throws Exception {
        // AC-1
        export(D1, new Ma("AAA", "95", "100"));

        try (XSSFWorkbook workbook = open(file())) {
            XSSFSheet sheet = workbook.getSheet(CHEAP_ZONE);
            assertEquals(26, HEADERS.size());
            assertEquals(HEADERS, headers(sheet));
            assertEquals(1, sheet.getPaneInformation().getVerticalSplitPosition());
            assertEquals(1, sheet.getPaneInformation().getHorizontalSplitPosition());
            assertTrue(sheet.getPaneInformation().isFreezePane());
            assertEquals("A1:Z2", sheet.getCTWorksheet().getAutoFilter().getRef());
        }
    }

    @Test
    void onlyTheMa20CellTurnsGreenWhenMa20IsBelowMa50() throws Exception {
        export(D1, new Ma("AAA", "95", "100"), new Ma("ABB", "95", "100", true), new Ma("BBB", "105", "100"),
                new Ma("CCC", "100", "100"), new Ma("DDD", "95", null), new Ma("EEE", null, "100"),
                new Ma("FFF", "99.996", "99.999"));
        assertColoursOfD1();
        // 之後的日期重寫時，過去的列從檔案讀回的值重新判斷，結果相同
        export(D2, new Ma("AAA", "105", "100"));
        assertColoursOfD1();
    }

    private void assertColoursOfD1() throws Exception {
        try (XSSFWorkbook workbook = open(file())) {
            XSSFSheet sheet = workbook.getSheet(CHEAP_ZONE);
            // AC-2
            assertMa(sheet, D1, "AAA", 95.0, 100.0, true);
            assertMa(sheet, D1, "ABB", 95.0, 100.0, true);
            assertMa(sheet, D1, "BBB", 105.0, 100.0, false);
            assertMa(sheet, D1, "CCC", 100.0, 100.0, false);
            assertMa(sheet, D1, "DDD", 95.0, null, false);
            assertMa(sheet, D1, "EEE", null, 100.0, false);
            assertMa(sheet, D1, "FFF", 99.996, 99.999, true);
            assertEquals("回檔便宜", row(sheet, D1, "ABB").getCell(2).getStringCellValue());
            assertEquals("", text(row(sheet, D1, "AAA").getCell(2)));

            // AC-3：同一列的其他 25 格都沒有底色；整個工作表沒有「持有」的草綠色
            for (String symbol : List.of("AAA", "ABB")) {
                for (int c = 0; c < HEADERS.size(); c++) {
                    if (c != MA20) {
                        assertNoFill(row(sheet, D1, symbol).getCell(c));
                    }
                }
            }
            assertNoColour(sheet, HELD_GREEN);

            // AC-4：標色不改數字格式；MA50 的欄寬與 MA20 相同
            for (String symbol : List.of("AAA", "BBB")) {
                for (int c : new int[]{MA20, MA50}) {
                    Cell cell = row(sheet, D1, symbol).getCell(c);
                    assertEquals(CellType.NUMERIC, cell.getCellType());
                    assertEquals("0.00", cell.getCellStyle().getDataFormatString());
                }
            }
            assertEquals(13 * 256, sheet.getColumnWidth(MA20));
            assertEquals(13 * 256, sheet.getColumnWidth(MA50));
            // 標色的儲存格共用同一個樣式，字型和沒有標色的相同
            XSSFCellStyle green = (XSSFCellStyle) row(sheet, D1, "AAA").getCell(MA20).getCellStyle();
            assertEquals(green.getIndex(), row(sheet, D1, "FFF").getCell(MA20).getCellStyle().getIndex());
            assertEquals(row(sheet, D1, "BBB").getCell(MA20).getCellStyle().getFontIndex(), green.getFontIndex());
        }
    }

    @Test
    void movingAveragesMatchTheVolatilitySheet() throws Exception {
        // AC-5：60 根日 K（最後一根 11/30），12/01 的每日簡報
        assertBriefingMovingAverages("down", "100", "90", 90.0, 96.0, true);
        assertBriefingMovingAverages("up", "90", "100", 100.0, 94.0, false);
    }

    /** 前 40 根收盤 first、後 20 根收盤 last，從排程一路跑到寫出 Excel（假的 Yahoo，不發 Telegram）。 */
    private void assertBriefingMovingAverages(String name, String first, String last,
                                              double ma20, double ma50, boolean green) throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve(name));
        Path symbols = Files.writeString(dir.resolve("stock-symbols.txt"), "AAA" + System.lineSeparator(),
                StandardCharsets.UTF_8);
        Path mutes = Files.writeString(dir.resolve("muted-symbols.txt"), "", StandardCharsets.UTF_8);
        List<DailyBar> bars = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            BigDecimal close = new BigDecimal(i < 40 ? first : last);
            bars.add(new DailyBar(D1.minusDays(59 - i), close.add(BigDecimal.ONE), close.subtract(BigDecimal.ONE),
                    close, 1_000_000));
        }
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getDailyBars(any(), any())).thenReturn(bars);
        TelegramApi telegram = mock(TelegramApi.class);
        DailyBriefingScheduler briefing = new DailyBriefingScheduler(
                new Watchlist(new StockSymbolFileLoader(symbols.toString()), dir.resolve("portfolio.xlsx").toString(),
                        dir.resolve("portfolio-now.xlsx").toString(), new BigDecimal("0.005")),
                new VolatilityService(yahoo), mock(EarningsCalendarService.class), mock(MacroEventLoader.class),
                new MuteList(mutes.toString()), telegram, exporter(dir), CheapZone.Rules.DEFAULT,
                mock(CheapZoneCause.class), Clock.fixed(Instant.parse("2026-12-01T08:45:00Z"), ZoneOffset.UTC),
                "atr", "1.0,2.0", 0.7, 60, new BigDecimal("20000000"));

        Path written = briefing.exportBriefingNow();

        verifyNoInteractions(telegram);
        try (XSSFWorkbook workbook = open(written)) {
            Row volatility = row(workbook.getSheet(VOLATILITY), D2, "AAA");
            assertEquals(ma20, volatility.getCell(VOLATILITY_MA50 - 1).getNumericCellValue(), 1e-9);
            assertEquals(ma50, volatility.getCell(VOLATILITY_MA50).getNumericCellValue(), 1e-9);
            XSSFSheet cheapZone = workbook.getSheet(CHEAP_ZONE);
            assertMa(cheapZone, D2, "AAA", ma20, ma50, green);
            assertEquals(D1, row(cheapZone, D2, "AAA").getCell(25).getLocalDateTimeCellValue().toLocalDate());
        }
    }

    // ---- 連續寫入 ----

    @Test
    void everyDayKeepsItsOwnColour() throws Exception {
        // AC-6
        export(D1, new Ma("AAA", "95", "100"), new Ma("BBB", "105", "100"));
        export(D2, new Ma("AAA", "101", "100"), new Ma("BBB", "99", "100"));
        try (XSSFWorkbook workbook = open(file())) {
            XSSFSheet sheet = workbook.getSheet(CHEAP_ZONE);
            assertEquals(4, sheet.getLastRowNum());
            assertMa(sheet, D1, "AAA", 95.0, 100.0, true);
            assertMa(sheet, D1, "BBB", 105.0, 100.0, false);
            assertMa(sheet, D2, "AAA", 101.0, 100.0, false);
            assertMa(sheet, D2, "BBB", 99.0, 100.0, true);
        }

        export(D2, new Ma("AAA", "98", "100"), new Ma("BBB", "99", "100"));
        try (XSSFWorkbook workbook = open(file())) {
            XSSFSheet sheet = workbook.getSheet(CHEAP_ZONE);
            assertEquals(4, sheet.getLastRowNum());
            assertMa(sheet, D1, "AAA", 95.0, 100.0, true);
            assertMa(sheet, D1, "BBB", 105.0, 100.0, false);
            assertMa(sheet, D2, "AAA", 98.0, 100.0, true);
            assertMa(sheet, D2, "BBB", 99.0, 100.0, true);
        }
    }

    @Test
    void theMa20HeaderAlwaysHasExactlyOneHiddenNote() throws Exception {
        // AC-7：第一次、隔天、同一天重跑
        export(D1, new Ma("AAA", "95", "100"));
        assertSingleNote(file());
        export(D2, new Ma("AAA", "95", "100"));
        assertSingleNote(file());
        export(D2, new Ma("AAA", "98", "100"));
        assertSingleNote(file());

        // AC-14：重新開啟後五個工作表都在，順序不變
        try (XSSFWorkbook workbook = open(file())) {
            List<String> names = new ArrayList<>();
            workbook.forEach(sheet -> names.add(sheet.getSheetName()));
            assertEquals(List.of("波動度", "便宜區", "財報", "總經", "相關性"), names);
        }
    }

    private static void assertSingleNote(Path file) throws Exception {
        try (XSSFWorkbook workbook = open(file)) {
            for (Sheet sheet : workbook) {
                assertEquals(sheet.getSheetName().equals(CHEAP_ZONE) ? 1 : 0, sheet.getCellComments().size(),
                        sheet.getSheetName());
            }
            XSSFSheet sheet = workbook.getSheet(CHEAP_ZONE);
            Cell header = sheet.getRow(0).getCell(MA20);
            assertEquals(CellType.STRING, header.getCellType());
            assertEquals("MA20", header.getStringCellValue());
            XSSFComment note = sheet.getCellComment(new CellAddress("J1"));
            assertNotNull(note);
            assertEquals(NOTE, note.getString().getString());
            assertFalse(note.isVisible());
            ClientAnchor anchor = note.getClientAnchor();
            assertTrue(anchor.getCol2() - anchor.getCol1() >= 5, "wide enough");
            assertTrue(anchor.getRow2() - anchor.getRow1() >= 5, "tall enough");
        }
        // 沒有殘留前幾次的註解與繪圖檔
        assertEquals(1, parts(file, "xl/comments[^/]*\\.xml").size());
        assertEquals(1, parts(file, "xl/.*vmlDrawing[^/]*\\.vml").size());
        assertEquals(1, parts(file, "xl/drawings/drawing[^/]*\\.xml").size());
    }

    // ---- 舊檔補值 ----

    @Test
    void olderRowsGetMa50FromTheVolatilitySheetOfTheSameDay() throws Exception {
        // AC-8
        writeLegacyFile();
        List<Column> legacyColumns = legacyCheapZone(briefing(D0)).columns();
        assertEquals(25, legacyColumns.size());
        List<List<Object>> before = cheapZoneRows(legacyColumns);
        assertEquals(4, before.size());

        export(D1, new Ma("AAA", "105", "100"));
        assertBackfilled(file());
        // 其他 25 欄沒有錯位
        assertEquals(before, cheapZoneRows(legacyColumns));

        export(D2, new Ma("AAA", "105", "100"));
        assertBackfilled(file());
        assertEquals(before, cheapZoneRows(legacyColumns));
    }

    private static void assertBackfilled(Path file) throws Exception {
        try (XSSFWorkbook workbook = open(file)) {
            XSSFSheet sheet = workbook.getSheet(CHEAP_ZONE);
            assertMa(sheet, D0, "AAA", 95.0, 100.0, true);
            assertMa(sheet, D0, "BBB", 105.0, 100.0, false);
            assertMa(sheet, D0, "CCC", 95.0, null, false);      // 只有別的日期有
            assertMa(sheet, D0, "DDD", 95.0, null, false);      // 波動度那一列的 MA50 空白
        }
    }

    @Test
    void existingMa50IsNeverOverwritten() throws Exception {
        // AC-9
        List<SheetData> sheets = ReportExporter.briefingSheets(briefing(D0, new Ma("EEE", "95", "100")));
        sheet(sheets, CHEAP_ZONE).rows().get(0).set(MA50, new BigDecimal("90"));
        writer.write(file(), D0, sheets);

        export(D1, new Ma("AAA", "95", "100"));

        try (XSSFWorkbook workbook = open(file())) {
            assertEquals(100.0, row(workbook.getSheet(VOLATILITY), D0, "EEE").getCell(VOLATILITY_MA50)
                    .getNumericCellValue());
            assertMa(workbook.getSheet(CHEAP_ZONE), D0, "EEE", 95.0, 90.0, false);
        }
    }

    @Test
    void textInsteadOfNumbersCountsAsMissing() throws Exception {
        // 需求 0「缺資料」：儲存格不是數值。波動度的文字不拿來補；便宜區已有的文字不覆寫、不標色
        List<SheetData> sheets = ReportExporter.briefingSheets(briefing(D0, new Ma("AAA", "95", "100"),
                new Ma("BBB", "95", "100"), new Ma("CCC", "95", "100")));
        sheet(sheets, VOLATILITY).rows().get(0).set(VOLATILITY_MA50, "100");
        sheet(sheets, CHEAP_ZONE).rows().get(0).set(MA50, null);
        sheet(sheets, CHEAP_ZONE).rows().get(1).set(MA50, "待查");
        sheet(sheets, CHEAP_ZONE).rows().get(2).set(MA20, "95");
        writer.write(file(), D0, sheets);

        export(D1, new Ma("AAA", "95", "100"));

        try (XSSFWorkbook workbook = open(file())) {
            XSSFSheet sheet = workbook.getSheet(CHEAP_ZONE);
            assertMa(sheet, D0, "AAA", 95.0, null, false);
            assertEquals("待查", row(sheet, D0, "BBB").getCell(MA50).getStringCellValue());
            assertNoFill(row(sheet, D0, "BBB").getCell(MA20));
            assertEquals("95", row(sheet, D0, "CCC").getCell(MA20).getStringCellValue());
            assertNoFill(row(sheet, D0, "CCC").getCell(MA20));
        }
    }

    @Test
    void missingVolatilitySheetOrColumnLeavesOlderRowsBlank() throws Exception {
        // AC-10
        OldFile noSheet = new OldFile("no-sheet", List.of(legacyCheapZone(briefing(D0, LEGACY))));
        SheetData volatility = sheet(ReportExporter.briefingSheets(briefing(D0, LEGACY)), VOLATILITY);
        OldFile noColumn = new OldFile("no-column", List.of(without(volatility, VOLATILITY_MA50),
                legacyCheapZone(briefing(D0, LEGACY))));
        for (OldFile old : List.of(noSheet, noColumn)) {
            Path dir = Files.createDirectories(tempDir.resolve(old.name()));
            Path file = dir.resolve("daily-briefing.xlsx");
            writer.write(file, D0, old.sheets());

            assertEquals(file, exporter(dir).exportBriefing(briefing(D1, new Ma("AAA", "95", "100"),
                    new Ma("BBB", "105", "100"), new Ma("DDD", "95", null))), old.name());

            try (XSSFWorkbook workbook = open(file)) {
                XSSFSheet sheet = workbook.getSheet(CHEAP_ZONE);
                assertMa(sheet, D0, "AAA", 95.0, null, false);
                assertMa(sheet, D0, "BBB", 105.0, null, false);
                assertMa(sheet, D0, "CCC", 95.0, null, false);
                assertMa(sheet, D0, "DDD", 95.0, null, false);
                assertMa(sheet, D1, "AAA", 95.0, 100.0, true);
                assertMa(sheet, D1, "BBB", 105.0, 100.0, false);
                assertMa(sheet, D1, "DDD", 95.0, null, false);
            }
        }
    }

    /** AC-10 的一種舊檔：資料夾名稱與既有的工作表。 */
    private record OldFile(String name, List<SheetData> sheets) {
    }

    @Test
    void lockedFileIsBackfilledInTheDatedCopyAndMergedBack() throws Exception {
        // AC-11：Windows 上開著的檔案無法被取代
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        writeLegacyFile();

        Path written;
        try (FileInputStream open = new FileInputStream(file().toFile())) {
            written = exporter(tempDir).exportBriefing(briefing(D1, new Ma("AAA", "105", "100")));
        }
        assertEquals(tempDir.resolve("daily-briefing-2026-11-30.xlsx"), written);
        assertBackfilled(written);
        assertSingleNote(written);
        try (XSSFWorkbook workbook = open(file())) {
            assertEquals("ATR", workbook.getSheet(CHEAP_ZONE).getRow(0).getCell(MA50).getStringCellValue());
        }

        // 解除鎖定，同一天再寫：從備用檔接著寫回原檔
        assertEquals(file(), exporter(tempDir).exportBriefing(briefing(D1, new Ma("AAA", "98", "100"))));
        assertBackfilled(file());
        assertSingleNote(file());
        assertFalse(Files.exists(written));
    }

    @Test
    void backfillReadsTheDatedCopyWhenItIsTheSource() throws Exception {
        // 需求 3：來源是備用檔時，從備用檔的波動度補值，不能固定讀原檔（原檔的波動度是 999）
        writer.write(file(), D0, List.of(
                sheet(ReportExporter.briefingSheets(briefing(D0, new Ma("AAA", "95", "999"))), VOLATILITY),
                legacyCheapZone(briefing(D0, new Ma("AAA", "95", "999")))));
        Path copy = tempDir.resolve("daily-briefing-2026-11-30.xlsx");
        writer.write(copy, D0, List.of(
                sheet(ReportExporter.briefingSheets(briefing(D0, new Ma("AAA", "95", "90"))), VOLATILITY),
                legacyCheapZone(briefing(D0, new Ma("AAA", "95", "90")))));
        Files.setLastModifiedTime(copy, java.nio.file.attribute.FileTime.fromMillis(
                Files.getLastModifiedTime(file()).toMillis() + 10_000));

        export(D1, new Ma("AAA", "95", "100"));

        assertFalse(Files.exists(copy));
        try (XSSFWorkbook workbook = open(file())) {
            assertMa(workbook.getSheet(CHEAP_ZONE), D0, "AAA", 95.0, 90.0, false);
        }
    }

    // ---- 只改顯示 ----

    @Test
    void otherSheetsKeepTheirColumnsAndColours() throws Exception {
        // AC-12：AAA 未持有、HLD 持有，兩檔都是 MA20 < MA50
        export(D1, new Ma("AAA", "95", "100"), new Ma("HLD", "95", "100"));

        try (XSSFWorkbook workbook = open(file())) {
            XSSFSheet volatility = workbook.getSheet(VOLATILITY);
            for (int c = 0; c < 18; c++) {
                assertNoFill(row(volatility, D1, "AAA").getCell(c));
                assertFill(HELD_GREEN, row(volatility, D1, "HLD").getCell(c));
            }
            assertEquals(List.of("日期", "代號", "收盤", "ATR", "ATR%", "ATR% 年百分位", "波動狀態",
                    "20 日均成交額（USD）", "流動性低", "20 日低", "20 日高", "20 日區間位置", "MA20", "MA50", "趨勢",
                    "日 K 日期", "備註", "持有"), headers(volatility));
            assertEquals(List.of("日期", "代號", "財報日", "時段", "剩餘天數"), headers(workbook.getSheet("財報")));
            assertEquals(List.of("日期", "事件日", "事件", "剩餘天數"), headers(workbook.getSheet("總經")));
            assertEquals(List.of("日期", "組別", "代號", "組內平均相關"), headers(workbook.getSheet("相關性")));
            for (Sheet sheet : workbook) {
                if (!sheet.getSheetName().equals(CHEAP_ZONE)) {
                    assertNoColour(sheet, GREEN);
                }
            }
        }
    }

    @Test
    void otherReportsHaveNoNotesAndNoGreen() throws Exception {
        // AC-12
        ReportExporter exporter = exporter(tempDir);
        for (MarketSession session : List.of(MarketSession.PRE, MarketSession.POST)) {
            exporter.exportSessionSummary(new SessionSummary(session, D1, Instant.parse("2026-11-30T14:20:00Z"),
                    List.of(new SessionSummary.Row("AAA", new BigDecimal("95"), new BigDecimal("100"),
                            new BigDecimal("-0.05"), new BigDecimal("0.04"), null))), Set.of("AAA"));
        }
        exporter.exportHoldings(D1, List.of(new ReportExporter.HoldingSnapshot("AAA", BigDecimal.TEN,
                new BigDecimal("100"), new BigDecimal("94"), new BigDecimal("95"), new BigDecimal("4"),
                new BigDecimal("94"), new BigDecimal("112"), new BigDecimal("95"), new BigDecimal("100"), null)));
        new SignalLog(writer, true, tempDir.toString(), "signal-log.xlsx").record(List.of(new TradeSignal("AAA",
                SignalStrength.fixed(SignalStrength.Side.BUY, 2, "便宜區"), TradeSignal.CHEAP_ZONE, "收盤",
                new BigDecimal("94"))), Instant.parse("2026-11-30T21:31:00Z"));
        PaperTradingFixture paper = new PaperTradingFixture(Files.createDirectories(tempDir.resolve("paper")));
        PaperAccount account = PaperTradingFixture.openAccount(D1);
        PaperTradingFixture.buyInto(account, PaperGroup.FIRST, "NKE", "37.32", D1);
        paper.seed(account, D1);

        Map<Path, List<String>> expected = Map.of(
                tempDir.resolve("premarket-summary.xlsx"), List.of("盤前摘要"),
                tempDir.resolve("postmarket-summary.xlsx"), List.of("盤後摘要"),
                tempDir.resolve("holdings-snapshot.xlsx"), List.of("持股", "合計"),
                tempDir.resolve("signal-log.xlsx"), List.of("訊號紀錄"),
                paper.reportFile(), List.of("設定", "交易明細", "目前持倉", "每日淨值", "待成交"));
        for (Map.Entry<Path, List<String>> entry : expected.entrySet()) {
            try (XSSFWorkbook workbook = open(entry.getKey())) {
                List<String> names = new ArrayList<>();
                for (Sheet sheet : workbook) {
                    names.add(sheet.getSheetName());
                    assertEquals(0, sheet.getCellComments().size(), sheet.getSheetName());
                    assertNoColour(sheet, GREEN);
                }
                assertEquals(entry.getValue(), names);
            }
            assertEquals(List.of(), parts(entry.getKey(), "xl/(comments|drawings).*"));
        }
    }

    // ---- 測試資料 ----

    private static final Ma[] LEGACY = {new Ma("AAA", "95", "100"), new Ma("BBB", "105", "100"),
            new Ma("CCC", "95", null), new Ma("DDD", "95", null)};

    /** AC-8 的舊檔：便宜區 25 欄；波動度 11/27 有 AAA、BBB、DDD（MA50 空白），CCC 只有 11/26。 */
    private void writeLegacyFile() throws Exception {
        LocalDate earlier = LocalDate.of(2026, 11, 26);
        writer.write(file(), earlier, List.of(sheet(ReportExporter.briefingSheets(
                briefing(earlier, new Ma("CCC", "95", "100"))), VOLATILITY)));
        List<SheetData> sheets = new ArrayList<>(ReportExporter.briefingSheets(briefing(D0, LEGACY)));
        sheet(sheets, VOLATILITY).rows().removeIf(row -> "CCC".equals(row.get(1)));
        sheets.set(1, legacyCheapZone(briefing(D0, LEGACY)));
        writer.write(file(), D0, sheets);
    }

    /** 加入 MA50 欄之前的便宜區工作表：沒有 MA50、底色與註解。 */
    private static SheetData legacyCheapZone(ReportExporter.Briefing briefing) {
        return without(sheet(ReportExporter.briefingSheets(briefing), CHEAP_ZONE), MA50);
    }

    private static SheetData without(SheetData data, int column) {
        List<Column> columns = new ArrayList<>(data.columns());
        columns.remove(column);
        List<List<Object>> rows = new ArrayList<>();
        for (List<Object> row : data.rows()) {
            List<Object> values = new ArrayList<>(row);
            values.remove(column);
            rows.add(values);
        }
        return new SheetData(data.name(), columns, rows);
    }

    private static SheetData sheet(List<SheetData> sheets, String name) {
        return sheets.stream().filter(data -> data.name().equals(name)).findFirst().orElseThrow();
    }

    private Path file() {
        return tempDir.resolve("daily-briefing.xlsx");
    }

    private static ReportExporter exporter(Path dir) {
        return new ReportExporter(new ExcelReportWriter(), true, dir.toString(),
                "daily-briefing.xlsx", "premarket-summary.xlsx");
    }

    private void export(LocalDate date, Ma... averages) {
        assertEquals(file(), exporter(tempDir).exportBriefing(briefing(date, averages)));
    }

    /** 波動度與便宜區都有這幾檔；HLD 是持有中的股票。 */
    private static ReportExporter.Briefing briefing(LocalDate date, Ma... averages) {
        List<VolatilityStats> stats = new ArrayList<>();
        List<CheapZone.Reading> readings = new ArrayList<>();
        Map<String, BigDecimal[]> movingAverages = new HashMap<>();
        for (Ma ma : averages) {
            BigDecimal ma20 = ma.ma20() == null ? null : new BigDecimal(ma.ma20());
            stats.add(new VolatilityStats(ma.symbol(), new BigDecimal("2"), new BigDecimal("0.02"),
                    new BigDecimal("0.5"), new BigDecimal("98"), new BigDecimal("110"), new BigDecimal("90"),
                    new BigDecimal("50000000"), date.minusDays(1)));
            movingAverages.put(ma.symbol(), new BigDecimal[]{ma20,
                    ma.ma50() == null ? null : new BigDecimal(ma.ma50())});
            readings.add(new CheapZone.Reading(ma.symbol(), date.minusDays(1), new BigDecimal("98"),
                    new BigDecimal("-0.03"), ma20, new BigDecimal("2"), new BigDecimal("-1.5"), 33.5,
                    new BigDecimal("80"), new BigDecimal("160"), new BigDecimal("0.225"), new BigDecimal("97"), 200,
                    ma.inZone(), ma.inZone(), ma.inZone(), 2,
                    new CheapZone.Prices(new BigDecimal("96.10"), new BigDecimal("95.20"), new BigDecimal("94.30"),
                            new BigDecimal("95.20"))));
        }
        return new ReportExporter.Briefing(date,
                List.of(new EarningsEvent("AAA", date.plusDays(3), "amc", null)),
                List.of(new MacroEvent(date.plusDays(9), "FOMC 利率決議")), stats, List.of(), movingAverages,
                List.of(new CorrelationGroup(List.of("AAA", "BBB"), 0.83)), new BigDecimal("20000000"),
                readings, Map.of(), Set.of("HLD"));
    }

    // ---- 讀檔與檢查 ----

    /** 11/27 的便宜區資料列，依舊格式的 25 欄讀出。 */
    private List<List<Object>> cheapZoneRows(List<Column> columns) throws Exception {
        return ExcelReportWriter.read(file(), Map.of(CHEAP_ZONE, columns)).get(CHEAP_ZONE).stream()
                .filter(row -> D0.equals(row.get(0)))
                .toList();
    }

    private static XSSFWorkbook open(Path file) throws Exception {
        return new XSSFWorkbook(new ByteArrayInputStream(Files.readAllBytes(file)));
    }

    private static List<String> parts(Path file, String pattern) throws Exception {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            return zip.stream().map(ZipEntry::getName).filter(name -> name.matches(pattern)).toList();
        }
    }

    private static List<String> headers(Sheet sheet) {
        List<String> headers = new ArrayList<>();
        sheet.getRow(0).forEach(cell -> headers.add(cell.getStringCellValue()));
        return headers;
    }

    private static Row row(Sheet sheet, LocalDate date, String symbol) {
        for (int r = 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (date.equals(row.getCell(0).getLocalDateTimeCellValue().toLocalDate())
                    && symbol.equals(row.getCell(1).getStringCellValue())) {
                return row;
            }
        }
        throw new AssertionError("no row for " + date + " " + symbol);
    }

    private static String text(Cell cell) {
        return cell == null ? "" : cell.getStringCellValue();
    }

    /** MA20、MA50 的值（null = 空白）與 MA20 是否標色；MA50 一律沒有底色。 */
    private static void assertMa(Sheet sheet, LocalDate date, String symbol, Double ma20, Double ma50,
                                 boolean green) {
        Row row = row(sheet, date, symbol);
        String label = date + " " + symbol;
        List<Double> expected = Arrays.asList(ma20, ma50);
        for (int i = 0; i < 2; i++) {
            Cell cell = row.getCell(MA20 + i);
            if (expected.get(i) == null) {
                assertTrue(cell == null || cell.getCellType() == CellType.BLANK, label);
            } else {
                assertEquals(CellType.NUMERIC, cell.getCellType(), label);
                assertEquals(expected.get(i), cell.getNumericCellValue(), 1e-9, label);
            }
        }
        if (green) {
            assertFill(GREEN, row.getCell(MA20));
        } else {
            assertNoFill(row.getCell(MA20));
        }
        assertNoFill(row.getCell(MA50));
    }

    private static void assertFill(String rgb, Cell cell) {
        assertEquals(FillPatternType.SOLID_FOREGROUND, cell.getCellStyle().getFillPattern());
        assertEquals(rgb, colour(cell));
    }

    private static void assertNoFill(Cell cell) {
        assertTrue(cell == null || cell.getCellStyle().getFillPattern() == FillPatternType.NO_FILL,
                () -> cell.getAddress() + " is filled with " + colour(cell));
    }

    private static void assertNoColour(Sheet sheet, String rgb) {
        for (Row row : sheet) {
            for (Cell cell : row) {
                assertFalse(cell.getCellStyle().getFillPattern() != FillPatternType.NO_FILL
                        && rgb.equals(colour(cell)), () -> sheet.getSheetName() + " " + cell.getAddress());
            }
        }
    }

    private static String colour(Cell cell) {
        return ((XSSFCellStyle) cell.getCellStyle()).getFillForegroundXSSFColor().getARGBHex().substring(2);
    }
}
