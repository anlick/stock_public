package idv.anlick.stock.service;

import idv.anlick.stock.service.ExcelReportWriter.Column;
import idv.anlick.stock.service.ExcelReportWriter.SheetData;
import idv.anlick.stock.service.ExcelReportWriter.Type;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ExcelReportWriterTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 30);
    private static final List<Column> COLUMNS = List.of(
            new Column("日期", Type.DATE), new Column("代號", Type.TEXT),
            new Column("漲跌幅", Type.PERCENT), new Column("時間", Type.DATETIME), new Column("備註", Type.TEXT));

    @TempDir
    Path tempDir;

    private final ExcelReportWriter writer = new ExcelReportWriter();

    @Test
    void appendsNewDaysAndReplacesTheSameDay() throws Exception {
        Path file = tempDir.resolve("reports").resolve("test.xlsx");

        writer.write(file, MONDAY, List.of(sheet(
                row(MONDAY, "AMD", new BigDecimal("0.012"), LocalDateTime.of(2026, 11, 30, 9, 20), null),
                row(MONDAY, "NVDA", new BigDecimal("-0.005"), LocalDateTime.of(2026, 11, 30, 9, 20), "x"))));
        writer.write(file, MONDAY.plusDays(1), List.of(sheet(
                row(MONDAY.plusDays(1), "AMD", new BigDecimal("0.02"), null, null))));
        // 同一天重跑：取代 12/01 的列，11/30 保留
        writer.write(file, MONDAY.plusDays(1), List.of(sheet(
                row(MONDAY.plusDays(1), "META", new BigDecimal("0.03"), null, null))));

        try (XSSFWorkbook workbook = open(file)) {
            Sheet sheet = workbook.getSheet("測試");
            assertEquals(3, sheet.getLastRowNum());
            assertEquals("日期", sheet.getRow(0).getCell(0).getStringCellValue());

            Row amd = sheet.getRow(1);
            assertEquals(MONDAY, amd.getCell(0).getLocalDateTimeCellValue().toLocalDate());
            assertEquals("yyyy-mm-dd", amd.getCell(0).getCellStyle().getDataFormatString());
            assertEquals(0.012, amd.getCell(2).getNumericCellValue(), 1e-12);
            assertEquals("0.00%", amd.getCell(2).getCellStyle().getDataFormatString());
            assertEquals(LocalDateTime.of(2026, 11, 30, 9, 20), amd.getCell(3).getLocalDateTimeCellValue());
            assertNull(amd.getCell(4));

            assertEquals("x", sheet.getRow(2).getCell(4).getStringCellValue());
            assertEquals("META", sheet.getRow(3).getCell(1).getStringCellValue());
            assertEquals(MONDAY.plusDays(1), sheet.getRow(3).getCell(0).getLocalDateTimeCellValue().toLocalDate());
        }
        try (var files = Files.list(file.getParent())) {
            assertEquals(List.of(file), files.toList(), "no temp files left behind");
        }
    }

    @Test
    void keepsOtherSheetsUntouched() throws Exception {
        Path file = tempDir.resolve("test.xlsx");
        writer.write(file, MONDAY, List.of(sheet(row(MONDAY, "AMD", null, null, null)),
                new SheetData("其他", List.of(new Column("日期", Type.DATE), new Column("值", Type.INTEGER)),
                        List.of(row(MONDAY, 7)))));
        writer.write(file, MONDAY.plusDays(1), List.of(sheet(row(MONDAY.plusDays(1), "NVDA", null, null, null))));

        try (XSSFWorkbook workbook = open(file)) {
            assertEquals("測試", workbook.getSheetName(0));
            assertEquals("其他", workbook.getSheetName(1));
            assertEquals(7.0, workbook.getSheet("其他").getRow(1).getCell(1).getNumericCellValue());
            assertEquals(2, workbook.getSheet("測試").getLastRowNum());
        }
    }

    @Test
    void savesToDatedFileWhenTheReportIsLocked() throws Exception {
        // Windows 上開著的檔案（Excel 開啟時也一樣）無法被取代
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path file = tempDir.resolve("locked.xlsx");
        writer.write(file, MONDAY, List.of(sheet(row(MONDAY, "AMD", null, null, null))));

        Path written;
        try (FileInputStream open = new FileInputStream(file.toFile())) {
            written = writer.write(file, MONDAY.plusDays(1),
                    List.of(sheet(row(MONDAY.plusDays(1), "NVDA", null, null, null))));
        }

        assertEquals(tempDir.resolve("locked-2026-12-01.xlsx"), written);
        try (XSSFWorkbook workbook = open(written)) {
            // 改存的檔案包含原本的歷史資料與這次的新資料
            assertEquals(2, workbook.getSheet("測試").getLastRowNum());
        }
        try (XSSFWorkbook workbook = open(file)) {
            assertEquals(1, workbook.getSheet("測試").getLastRowNum());
        }

        // 關掉檔案後同一天再寫入：從改存的檔案接著寫回原檔，並刪掉改存的檔案
        Path merged = writer.update(file, MONDAY.plusDays(1), List.of(new ExcelReportWriter.SheetUpdate("測試", COLUMNS,
                rows -> {
                    rows.add(row(MONDAY.plusDays(1), "META", null, null, null));
                    return rows;
                })));
        assertEquals(file, merged);
        assertFalse(Files.exists(written));
        try (XSSFWorkbook workbook = open(file)) {
            assertEquals(3, workbook.getSheet("測試").getLastRowNum());
            assertEquals("META", workbook.getSheet("測試").getRow(3).getCell(1).getStringCellValue());
        }
    }

    @Test
    void insertedColumnsDoNotShiftOlderRows() throws Exception {
        Path file = tempDir.resolve("columns.xlsx");
        writer.write(file, MONDAY, List.of(sheet(row(MONDAY, "AMD", new BigDecimal("0.01"), null, "舊"))));

        // 隔天在「代號」後面插入一欄：舊的列依標題對應，不會錯位
        List<Column> inserted = List.of(new Column("日期", Type.DATE), new Column("代號", Type.TEXT),
                new Column("成因", Type.TEXT), new Column("漲跌幅", Type.PERCENT),
                new Column("時間", Type.DATETIME), new Column("備註", Type.TEXT));
        writer.write(file, MONDAY.plusDays(1), List.of(new SheetData("測試", inserted, List.of(
                row(MONDAY.plusDays(1), "NVDA", "技術性回落", new BigDecimal("0.02"), null, null)))));

        try (XSSFWorkbook workbook = open(file)) {
            Row amd = workbook.getSheet("測試").getRow(1);
            assertEquals("AMD", amd.getCell(1).getStringCellValue());
            assertNull(amd.getCell(2));
            assertEquals(0.01, amd.getCell(3).getNumericCellValue(), 1e-12);
            assertEquals("舊", amd.getCell(5).getStringCellValue());
            assertEquals("技術性回落", workbook.getSheet("測試").getRow(2).getCell(2).getStringCellValue());
        }
    }

    @Test
    void highlightsMarkedRowsAndKeepsThemColouredOnLaterDays() throws Exception {
        Path file = tempDir.resolve("highlight.xlsx");
        ExcelReportWriter.Highlight held = new ExcelReportWriter.Highlight(4, "92D050");
        writer.write(file, MONDAY, List.of(new SheetData("測試", COLUMNS, List.of(
                row(MONDAY, "AMD", new BigDecimal("0.01"), null, "✓"),
                row(MONDAY, "NVDA", new BigDecimal("0.02"), null, null)), held)));
        // 隔天再寫：前一天的列是從檔案讀回的值重建，底色要跟著資料保留
        writer.write(file, MONDAY.plusDays(1), List.of(new SheetData("測試", COLUMNS, List.of(
                row(MONDAY.plusDays(1), "META", null, null, "✓")), held)));

        try (XSSFWorkbook workbook = open(file)) {
            Sheet sheet = workbook.getSheet("測試");
            Row amd = sheet.getRow(1);
            for (int c = 0; c < COLUMNS.size(); c++) {
                assertFill("92D050", amd.getCell(c));              // 空白的時間欄也塗
            }
            assertEquals("0.00%", amd.getCell(2).getCellStyle().getDataFormatString(), "keeps the number format");
            assertEquals("yyyy-mm-dd", amd.getCell(0).getCellStyle().getDataFormatString());

            Row nvda = sheet.getRow(2);
            assertEquals(FillPatternType.NO_FILL, nvda.getCell(2).getCellStyle().getFillPattern());
            assertNull(nvda.getCell(3));

            Row meta = sheet.getRow(3);
            assertEquals("META", meta.getCell(1).getStringCellValue());
            assertFill("92D050", meta.getCell(2));
        }
    }

    @Test
    void cellHighlightColoursOneCellAndSharesOneStyle() throws Exception {
        Path file = tempDir.resolve("cell-highlight.xlsx");
        // 第 2 欄（漲跌幅）小於 0 時只標那一格；備註有值的列另外整列塗草綠色
        SheetData data = new SheetData("測試", COLUMNS, List.of(
                row(MONDAY, "AMD", new BigDecimal("-0.01"), null, null),
                row(MONDAY, "NVDA", new BigDecimal("0.02"), null, null),
                row(MONDAY, "META", new BigDecimal("-0.03"), null, null),
                row(MONDAY, "TSM", new BigDecimal("-0.04"), null, "✓")),
                new ExcelReportWriter.Highlight(4, "92D050"),
                new ExcelReportWriter.CellHighlight(2, "C6EFCE",
                        values -> values.get(2) instanceof Number number && number.doubleValue() < 0), null);
        writer.write(file, MONDAY, List.of(data));

        try (XSSFWorkbook workbook = open(file)) {
            Sheet sheet = workbook.getSheet("測試");
            Cell amd = sheet.getRow(1).getCell(2);
            assertFill("C6EFCE", amd);
            assertEquals("0.00%", amd.getCellStyle().getDataFormatString(), "keeps the number format");
            assertEquals(FillPatternType.NO_FILL, sheet.getRow(1).getCell(0).getCellStyle().getFillPattern());
            assertEquals(FillPatternType.NO_FILL, sheet.getRow(1).getCell(1).getCellStyle().getFillPattern());
            assertNull(sheet.getRow(1).getCell(3));
            assertEquals(FillPatternType.NO_FILL, sheet.getRow(2).getCell(2).getCellStyle().getFillPattern());
            assertEquals(amd.getCellStyle().getIndex(), sheet.getRow(3).getCell(2).getCellStyle().getIndex());
            // 兩種底色都符合時，這一格以 CellHighlight 為準，其他格仍是整列的顏色
            assertFill("C6EFCE", sheet.getRow(4).getCell(2));
            assertFill("92D050", sheet.getRow(4).getCell(1));
        }
    }

    @Test
    void headerNoteIsRecreatedOnEveryWriteAndOffByDefault() throws Exception {
        Path file = tempDir.resolve("note.xlsx");
        SheetData noted = new SheetData("測試", COLUMNS, List.of(row(MONDAY, "AMD", null, null, null)), null, null,
                new ExcelReportWriter.HeaderNote(2, "第一行\n第二行"));
        SheetData plain = new SheetData("其他", COLUMNS,
                List.of(row(MONDAY, "AMD", new BigDecimal("-0.01"), null, null)));
        writer.write(file, MONDAY, List.of(noted, plain));
        writer.write(file, MONDAY, List.of(noted, plain));

        try (XSSFWorkbook workbook = open(file)) {
            var notes = workbook.getSheet("測試").getCellComments();
            assertEquals(1, notes.size());
            assertEquals("第一行\n第二行", notes.get(new org.apache.poi.ss.util.CellAddress("C1")).getString().getString());
            // 預設（既有建構子）不標色、不加註解
            assertEquals(0, workbook.getSheet("其他").getCellComments().size());
            for (Cell cell : workbook.getSheet("其他").getRow(1)) {
                assertEquals(FillPatternType.NO_FILL, cell.getCellStyle().getFillPattern());
            }
        }

        // 不再需要註解時，重建的工作表就沒有
        writer.update(file, MONDAY, List.of(new ExcelReportWriter.SheetUpdate("測試", COLUMNS, rows -> rows)));
        try (XSSFWorkbook workbook = open(file)) {
            assertEquals(0, workbook.getSheet("測試").getCellComments().size());
        }
    }

    private static void assertFill(String rgb, Cell cell) {
        XSSFCellStyle style = (XSSFCellStyle) cell.getCellStyle();
        assertEquals(FillPatternType.SOLID_FOREGROUND, style.getFillPattern());
        assertEquals(rgb, style.getFillForegroundXSSFColor().getARGBHex().substring(2));
    }

    private static SheetData sheet(List<Object>... rows) {
        return new SheetData("測試", COLUMNS, new ArrayList<>(Arrays.asList(rows)));
    }

    private static List<Object> row(Object... values) {
        return new ArrayList<>(Arrays.asList(values));
    }

    private static XSSFWorkbook open(Path file) throws Exception {
        return new XSSFWorkbook(new ByteArrayInputStream(Files.readAllBytes(file)));
    }
}
