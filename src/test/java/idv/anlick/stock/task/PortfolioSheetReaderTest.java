package idv.anlick.stock.task;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortfolioSheetReaderTest {

    @TempDir
    Path tempDir;

    @Test
    void readsHoldingsByHeaderAndSettingsTickers() throws Exception {
        Path file = tempDir.resolve("portfolio-now.xlsx");
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            // 與實際檔案相同：Holdings 標題在第 5 列，股數與均價由公式計算
            XSSFSheet holdings = workbook.createSheet("Holdings");
            holdings.createRow(0).createCell(0).setCellValue("💼 Holdings｜目前持倉");
            Row header = holdings.createRow(4);
            String[] headers = {"Ticker", "Exchange", "名稱/分類", "持有股數", "平均成本 (USD)", "現價 (USD)"};
            for (int i = 0; i < headers.length; i++) {
                header.createCell(i).setCellValue(headers[i]);
            }
            Row nok = holdings.createRow(5);
            nok.createCell(0).setCellValue("nok");
            nok.createCell(3).setCellFormula("1000+100");
            nok.createCell(4).setCellFormula("9.73443152899405");
            Row crwd = holdings.createRow(6);
            crwd.createCell(0).setCellValue("CRWD");
            crwd.createCell(3).setCellValue(0);
            crwd.createCell(4).setCellValue(0);

            XSSFSheet settings = workbook.createSheet("Settings");
            Row settingsHeader = settings.createRow(12);
            settingsHeader.createCell(0).setCellValue("Ticker");
            settingsHeader.createCell(1).setCellValue("Exchange");
            settings.createRow(13).createCell(0).setCellValue("NOK");
            settings.createRow(14).createCell(0).setCellValue("pltr");
            settings.createRow(15);
            settings.createRow(16).createCell(0).setCellValue("GLW");

            // 模擬 Calc 存檔：公式帶有計算結果
            workbook.getCreationHelper().createFormulaEvaluator().evaluateAll();
            try (OutputStream output = Files.newOutputStream(file)) {
                workbook.write(output);
            }
        }

        PortfolioSheetReader.PortfolioSheet sheet = PortfolioSheetReader.read(file);

        assertEquals(2, sheet.holdings().size());
        PortfolioSheetReader.Holding first = sheet.holdings().get(0);
        assertEquals("NOK", first.symbol());
        assertEquals(0, new BigDecimal("1100").compareTo(first.shares()));
        assertEquals(0, new BigDecimal("9.73443152899405").compareTo(first.averageCost()));
        assertTrue(first.isHeld());
        assertFalse(sheet.holdings().get(1).isHeld());
        assertEquals(List.of("NOK", "PLTR", "GLW"), sheet.settingsTickers());
    }

    @Test
    void ignoresNotesBelowTheSettingsTable() throws Exception {
        Path file = tempDir.resolve("with-notes.xlsx");
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet holdings = workbook.createSheet("Holdings");
            Row header = holdings.createRow(4);
            header.createCell(0).setCellValue("Ticker");
            header.createCell(1).setCellValue("持有股數");
            header.createCell(2).setCellValue("平均成本 (USD)");

            XSSFSheet settings = workbook.createSheet("Settings");
            Row settingsHeader = settings.createRow(12);
            settingsHeader.createCell(0).setCellValue("Ticker");
            settingsHeader.createCell(1).setCellValue("Exchange");
            settings.createRow(13).createCell(0).setCellValue("NOK");
            settings.createRow(14).createCell(0).setCellValue("TTD");
            settings.createTable(new org.apache.poi.ss.util.AreaReference("A13:B16",
                    org.apache.poi.ss.SpreadsheetVersion.EXCEL2007));
            // 與實際檔案相同：表格下方有說明文字
            settings.createRow(20).createCell(0).setCellValue("NOTE");
            settings.createRow(21).createCell(0).setCellValue("資料來源與限制");
            settings.createRow(22).createCell(0).setCellValue("GOOGLEFINANCE");
            try (OutputStream output = Files.newOutputStream(file)) {
                workbook.write(output);
            }
        }

        assertEquals(List.of("NOK", "TTD"), PortfolioSheetReader.read(file).settingsTickers());
    }

    @Test
    void tickerFormat() {
        assertTrue(PortfolioSheetReader.isTicker("BRK.B"));
        assertTrue(PortfolioSheetReader.isTicker("nok"));
        assertFalse(PortfolioSheetReader.isTicker("GOOGLEFINANCE"));
        assertFalse(PortfolioSheetReader.isTicker("TICKER 格式"));
        assertFalse(PortfolioSheetReader.isTicker("項目"));
        assertFalse(PortfolioSheetReader.isTicker(""));
    }

    @Test
    void failsClearlyWhenHoldingsSheetIsMissing() throws Exception {
        Path file = tempDir.resolve("broken.xlsx");
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            workbook.createSheet("Settings");
            try (OutputStream output = Files.newOutputStream(file)) {
                workbook.write(output);
            }
        }

        assertThrows(java.io.IOException.class, () -> PortfolioSheetReader.read(file));
    }
}
