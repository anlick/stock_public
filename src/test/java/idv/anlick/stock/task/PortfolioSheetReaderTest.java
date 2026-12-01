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

    /**
     * 與實際 Dashboard 相同的版面：第 4 列標籤「持倉市值 (USD)｜現金餘額 (USD)｜總資產 (USD)｜累計淨投入｜總損益」，
     * 總資產 (USD) 下方是公式 =A5+D5；第 8 列另有「總資產 (TWD)」，下方是 ×32 的公式。
     *
     * @param usd 總資產 (USD) 正下方那一格：Number → 持倉 + 現金的公式結果；String → 文字；null → 空白
     */
    static void writeDashboard(Path file, Object usd) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet dashboard = workbook.createSheet("Dashboard");
            dashboard.createRow(0).createCell(0).setCellValue("🇺🇸 US STOCK PORTFOLIO｜美股投資帳本");
            // 「總資產 (TWD)」放在上面，確認不會被部分比對抓到
            Row twdLabel = dashboard.createRow(1);
            twdLabel.createCell(12).setCellValue("總資產 (TWD)");
            Row labels = dashboard.createRow(3);
            String[] headers = {"持倉市值 (USD)", null, null, "現金餘額 (USD)", null, null, "總資產 (USD)", null, null,
                    "累計淨投入", null, null, "總損益"};
            for (int i = 0; i < headers.length; i++) {
                if (headers[i] != null) {
                    labels.createCell(i).setCellValue(headers[i]);
                }
            }
            Row values = dashboard.createRow(4);
            if (usd instanceof Number number) {
                values.createCell(0).setCellValue(number.doubleValue() - 10_000);
                values.createCell(3).setCellValue(10_000);
                values.createCell(6).setCellFormula("A5+D5");
            } else if (usd != null) {
                values.createCell(6).setCellValue(usd.toString());
            }
            dashboard.createRow(2).createCell(12).setCellFormula("G5*32");
            Row twd = dashboard.createRow(7);
            twd.createCell(12).setCellValue("總資產 (TWD)");
            dashboard.createRow(8).createCell(12).setCellFormula("IF(ISNUMBER(G5),G5*32,0)");
            workbook.createSheet("Holdings");
            // 模擬 Calc 存檔：公式帶有計算結果
            workbook.getCreationHelper().createFormulaEvaluator().evaluateAll();
            try (OutputStream output = Files.newOutputStream(file)) {
                workbook.write(output);
            }
        }
    }

    @Test
    void readsTheUsdTotalAssetsBelowTheExactLabel() throws Exception {
        // AC-5：讀到 30,000，不是總資產 (TWD) 的 960,000
        Path file = tempDir.resolve("dashboard.xlsx");
        writeDashboard(file, 30_000);

        assertEquals(0, new BigDecimal("30000").compareTo(PortfolioSheetReader.readTotalAssetsUsd(file)));
    }

    @Test
    void failsWhenTheUsdTotalCannotBeRead() throws Exception {
        // AC-6：檔案不存在、標籤下方不是數值、值 ≤ 0、找不到標籤
        assertThrows(java.io.IOException.class,
                () -> PortfolioSheetReader.readTotalAssetsUsd(tempDir.resolve("missing.xlsx")));

        Path text = tempDir.resolve("text.xlsx");
        writeDashboard(text, "待計算");
        assertThrows(java.io.IOException.class, () -> PortfolioSheetReader.readTotalAssetsUsd(text));

        Path blank = tempDir.resolve("blank.xlsx");
        writeDashboard(blank, null);
        assertThrows(java.io.IOException.class, () -> PortfolioSheetReader.readTotalAssetsUsd(blank));

        Path zero = tempDir.resolve("zero.xlsx");
        writeDashboard(zero, 0);
        assertThrows(java.io.IOException.class, () -> PortfolioSheetReader.readTotalAssetsUsd(zero));

        Path noLabel = tempDir.resolve("no-label.xlsx");
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Row row = workbook.createSheet("Dashboard").createRow(3);
            row.createCell(6).setCellValue("總資產");
            workbook.getSheet("Dashboard").createRow(4).createCell(6).setCellValue(30_000);
            try (OutputStream output = Files.newOutputStream(noLabel)) {
                workbook.write(output);
            }
        }
        assertThrows(java.io.IOException.class, () -> PortfolioSheetReader.readTotalAssetsUsd(noLabel));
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
