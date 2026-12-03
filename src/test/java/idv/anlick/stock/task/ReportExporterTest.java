package idv.anlick.stock.task;

import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.MacroEvent;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.model.SessionSummary;
import idv.anlick.stock.model.VolatilityStats;
import idv.anlick.stock.service.CheapZone;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.ExcelReportWriter.SheetData;
import idv.anlick.stock.service.VolatilityService.CorrelationGroup;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class ReportExporterTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 30);

    @TempDir
    Path tempDir;

    @Test
    void briefingSheetsCarryTheSameDataAsTheMessage() {
        List<SheetData> sheets = ReportExporter.briefingSheets(briefing());

        assertEquals(List.of("波動度", "便宜區", "財報", "總經", "相關性"),
                sheets.stream().map(SheetData::name).toList());

        List<List<Object>> volatility = sheets.get(0).rows();
        // 依 ATR% 由高到低，沒有資料的代號排最後
        assertEquals("SMCI", volatility.get(0).get(1));
        assertEquals("COST", volatility.get(1).get(1));
        assertEquals("NOK", volatility.get(2).get(1));
        assertEquals("無日 K 資料", volatility.get(2).get(16));

        List<Object> smci = volatility.get(0);
        assertEquals(MONDAY, smci.get(0));
        assertEquals(new BigDecimal("0.0612"), smci.get(4));
        assertEquals("擴大", smci.get(6));
        assertNull(smci.get(8));                                     // 流動性足夠
        assertEquals(0, new BigDecimal("0.5").compareTo((BigDecimal) smci.get(11))); // 41.95 在 38.70–45.20 正中間
        assertEquals("向上", smci.get(14));
        assertEquals("✓", smci.get(17));                            // 持有

        List<Object> cost = volatility.get(1);
        assertEquals("收縮", cost.get(6));
        assertEquals("是", cost.get(8));
        assertEquals("向下", cost.get(14));
        assertNull(cost.get(17));

        // 便宜區：在便宜區的排前面，不在便宜區的也列出讀數
        List<List<Object>> cheapZone = sheets.get(1).rows();
        assertEquals(List.of("SMCI", "COST"), cheapZone.stream().map(row -> row.get(1)).toList());
        assertEquals("超跌（趨勢向下）", cheapZone.get(0).get(2));
        assertEquals("疑似個股消息", cheapZone.get(0).get(3));      // 成因緊接在便宜區之後
        assertEquals(3, cheapZone.get(0).get(4));
        assertEquals("✓", cheapZone.get(0).get(13));
        assertEquals(28.4, cheapZone.get(0).get(15));
        assertEquals(new BigDecimal("41.50"), cheapZone.get(0).get(17));  // ② 價位
        assertEquals("MA200", cheapZone.get(0).get(23));
        assertNull(cheapZone.get(1).get(2));
        assertNull(cheapZone.get(1).get(3));
        assertNull(cheapZone.get(1).get(13));
        // 便宜價 860 ÷ 收盤 905 − 1
        assertEquals(new BigDecimal("860.00"), cheapZone.get(1).get(7));
        assertEquals(-0.0497, ((BigDecimal) cheapZone.get(1).get(8)).doubleValue(), 1e-4);

        assertEquals(List.of(MONDAY, "AMD", MONDAY.plusDays(3), "盤後", 3L), sheets.get(2).rows().get(0));
        assertEquals(List.of(MONDAY, MONDAY.plusDays(9), "FOMC 利率決議", 9L), sheets.get(3).rows().get(0));
        assertEquals(List.of(MONDAY, 1, "AMD", 0.83), sheets.get(4).rows().get(0));
        assertEquals(List.of(MONDAY, 1, "SMCI", 0.83), sheets.get(4).rows().get(1));
    }

    @Test
    void writesBriefingAndSessionSummariesToTheirOwnFiles() throws Exception {
        ReportExporter exporter = new ReportExporter(new ExcelReportWriter(), true,
                tempDir.toString(), "daily-briefing.xlsx", "premarket-summary.xlsx");

        exporter.exportBriefing(briefing());
        Instant time = Instant.parse("2026-11-30T14:20:00Z");
        exporter.exportSessionSummary(new SessionSummary(MarketSession.POST, MONDAY,
                Instant.parse("2026-11-30T21:30:00Z"), List.of(new SessionSummary.Row("CRWD",
                        new BigDecimal("190"), new BigDecimal("200"), new BigDecimal("-0.05"),
                        new BigDecimal("0.04"), Instant.parse("2026-11-30T21:29:00Z")))), Set.of("CRWD"));
        assertFalse(Files.exists(tempDir.resolve("premarket-summary.xlsx")), "post-market goes to its own file");
        try (XSSFWorkbook workbook = open(tempDir.resolve("postmarket-summary.xlsx"))) {
            var sheet = workbook.getSheet("盤後摘要");
            assertEquals("盤後價", sheet.getRow(0).getCell(3).getStringCellValue());
            assertEquals("CRWD", sheet.getRow(1).getCell(2).getStringCellValue());
            assertEquals(-1.25, sheet.getRow(1).getCell(6).getNumericCellValue(), 1e-9);
            // 持有的標的：持有欄打勾、整列草綠色
            assertEquals("持有", sheet.getRow(0).getCell(10).getStringCellValue());
            assertEquals("✓", sheet.getRow(1).getCell(10).getStringCellValue());
            assertHeldFill(sheet.getRow(1).getCell(2));
        }

        exporter.exportSessionSummary(new SessionSummary(MarketSession.PRE, MONDAY, time, List.of(
                new SessionSummary.Row("NOK", null, new BigDecimal("5"), null, null, null),
                new SessionSummary.Row("AMD", new BigDecimal("103"), new BigDecimal("100"),
                        new BigDecimal("0.03"), new BigDecimal("0.02"), time.minusSeconds(120)))), Set.of("NOK"));

        try (XSSFWorkbook workbook = open(tempDir.resolve("daily-briefing.xlsx"))) {
            assertEquals("SMCI", workbook.getSheet("波動度").getRow(1).getCell(1).getStringCellValue());
            var volatility = workbook.getSheet("波動度");
            assertEquals("持有", volatility.getRow(0).getCell(17).getStringCellValue());
            assertHeldFill(volatility.getRow(1).getCell(4));
            assertEquals(FillPatternType.NO_FILL, volatility.getRow(2).getCell(4).getCellStyle().getFillPattern());
            assertEquals("AMD", workbook.getSheet("財報").getRow(1).getCell(1).getStringCellValue());
        }
        try (XSSFWorkbook workbook = open(tempDir.resolve("premarket-summary.xlsx"))) {
            var sheet = workbook.getSheet("盤前摘要");
            // 有成交的依漲跌幅排在前面，尚無成交的排最後
            assertEquals("AMD", sheet.getRow(1).getCell(2).getStringCellValue());
            assertEquals(LocalDateTime.of(2026, 11, 30, 9, 20), sheet.getRow(1).getCell(1).getLocalDateTimeCellValue());
            assertEquals(1.5, sheet.getRow(1).getCell(6).getNumericCellValue(), 1e-9);
            assertEquals(LocalDateTime.of(2026, 11, 30, 9, 18), sheet.getRow(1).getCell(8).getLocalDateTimeCellValue());
            assertEquals("NOK", sheet.getRow(2).getCell(2).getStringCellValue());
            assertEquals("尚無成交", sheet.getRow(2).getCell(9).getStringCellValue());
            assertEquals(FillPatternType.NO_FILL, sheet.getRow(1).getCell(2).getCellStyle().getFillPattern());
            assertHeldFill(sheet.getRow(2).getCell(3));               // 尚無成交的空白欄也塗
        }
    }

    @Test
    void holdingsSnapshotShowsPnlDistancesAndTotals() throws Exception {
        // AMD：100 股、均價 100、收盤 110（前收 105）、ATR 4 → 停損線 94、停利線 112
        ReportExporter.HoldingSnapshot amd = new ReportExporter.HoldingSnapshot("AMD", new BigDecimal("100"),
                new BigDecimal("100"), new BigDecimal("110"), new BigDecimal("105"), new BigDecimal("4"),
                new BigDecimal("94"), new BigDecimal("112"), new BigDecimal("104"), new BigDecimal("98"),
                new EarningsEvent("AMD", MONDAY.plusDays(2), "amc", null));
        // NOK：沒有今日收盤
        ReportExporter.HoldingSnapshot nok = new ReportExporter.HoldingSnapshot("NOK", new BigDecimal("1000"),
                new BigDecimal("9"), null, null, null, null, null, null, null, null);

        List<SheetData> sheets = ReportExporter.holdingsSheets(MONDAY, List.of(nok, amd));

        List<Object> row = sheets.get(0).rows().get(0);
        assertEquals("AMD", row.get(1));
        assertEquals(0, new BigDecimal("11000").compareTo((BigDecimal) row.get(6)));   // 市值
        assertEquals(0, new BigDecimal("1000").compareTo((BigDecimal) row.get(8)));    // 未實現損益
        assertEquals(0, new BigDecimal("0.1").compareTo((BigDecimal) row.get(9)));     // 報酬率
        assertEquals(0, BigDecimal.ONE.compareTo((BigDecimal) row.get(10)));           // 權重（NOK 沒有市值）
        assertEquals(0, new BigDecimal("4").compareTo((BigDecimal) row.get(13)));      // 距停損 (110−94)/4
        assertEquals(0, new BigDecimal("0.5").compareTo((BigDecimal) row.get(15)));    // 距停利 (112−110)/4
        assertEquals("向上", row.get(18));
        assertEquals(2L, row.get(20));
        assertEquals("無今日收盤", sheets.get(0).rows().get(1).get(21));

        List<Object> total = sheets.get(1).rows().get(0);
        assertEquals(2, total.get(1));
        assertEquals(0, new BigDecimal("500").compareTo((BigDecimal) total.get(6)));   // 當日損益 (110−105)×100
        assertEquals("部分持股沒有今日收盤，未計入", total.get(7));

        ReportExporter exporter = new ReportExporter(new ExcelReportWriter(), true,
                tempDir.toString(), "daily-briefing.xlsx", "premarket-summary.xlsx");
        exporter.exportHoldings(MONDAY, List.of(nok, amd));
        try (XSSFWorkbook workbook = open(tempDir.resolve("holdings-snapshot.xlsx"))) {
            assertEquals("#,##0.00", workbook.getSheet("持股").getRow(1).getCell(6).getCellStyle().getDataFormatString());
            assertEquals(11000.0, workbook.getSheet("合計").getRow(1).getCell(2).getNumericCellValue(), 1e-9);
        }
    }

    @Test
    void disabledExporterWritesNothing() {
        ReportExporter exporter = new ReportExporter(new ExcelReportWriter(), false,
                tempDir.toString(), "daily-briefing.xlsx", "premarket-summary.xlsx");

        exporter.exportBriefing(briefing());

        assertFalse(Files.exists(tempDir.resolve("daily-briefing.xlsx")));
    }

    private static ReportExporter.Briefing briefing() {
        return new ReportExporter.Briefing(MONDAY,
                List.of(new EarningsEvent("AMD", MONDAY.plusDays(3), "amc", null)),
                List.of(new MacroEvent(MONDAY.plusDays(9), "FOMC 利率決議")),
                List.of(stats("COST", "0.0151", "0.15", "920", "880", "8500000"),
                        stats("SMCI", "0.0612", "0.92", "45.2", "38.7", "640000000")),
                List.of("NOK"),
                Map.of("SMCI", new BigDecimal[]{new BigDecimal("41"), new BigDecimal("40")},
                        "COST", new BigDecimal[]{new BigDecimal("899"), new BigDecimal("905")}),
                List.of(new CorrelationGroup(List.of("AMD", "SMCI"), 0.83)),
                new BigDecimal("20000000"),
                List.of(cheapReading("COST", "905", false, false, false, "860.00"),
                        cheapReading("SMCI", "40", true, true, true, "42.00")),
                Map.of("SMCI", "疑似個股消息"),
                Set.of("SMCI"));
    }

    /** 長期均線固定 50（MA200）：收盤 40 在之下 → 超跌；905 在之上。 */
    private static CheapZone.Reading cheapReading(String symbol, String close,
                                                  boolean belowMa20, boolean rsiLow, boolean nearYearLow,
                                                  String cheapPrice) {
        return new CheapZone.Reading(symbol, MONDAY.minusDays(3), new BigDecimal(close), new BigDecimal("-0.03"),
                new BigDecimal("44"), new BigDecimal("2"), new BigDecimal("-2"), 28.4,
                new BigDecimal("35"), new BigDecimal("80"), new BigDecimal("0.11"), new BigDecimal("50"), 200,
                belowMa20, rsiLow, nearYearLow, 2,
                new CheapZone.Prices(new BigDecimal("43.00"), new BigDecimal("41.50"), new BigDecimal("46.25"),
                        new BigDecimal(cheapPrice)));
    }

    private static VolatilityStats stats(String symbol, String atrPercent, String percentile,
                                         String high, String low, String dollarVolume) {
        BigDecimal close = new BigDecimal(high).add(new BigDecimal(low)).divide(BigDecimal.valueOf(2));
        return new VolatilityStats(symbol, BigDecimal.ONE, new BigDecimal(atrPercent), new BigDecimal(percentile),
                close, new BigDecimal(high), new BigDecimal(low), new BigDecimal(dollarVolume), MONDAY.minusDays(3));
    }

    private static void assertHeldFill(org.apache.poi.ss.usermodel.Cell cell) {
        XSSFCellStyle style = (XSSFCellStyle) cell.getCellStyle();
        assertEquals(FillPatternType.SOLID_FOREGROUND, style.getFillPattern());
        assertEquals("92D050", style.getFillForegroundXSSFColor().getARGBHex().substring(2));
    }

    private static XSSFWorkbook open(Path file) throws Exception {
        return new XSSFWorkbook(new ByteArrayInputStream(Files.readAllBytes(file)));
    }
}
