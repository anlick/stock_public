package idv.anlick.stock.service;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaperSettingsReaderTest {

    /** 規格 1 節的預設表：項目 → {第一組, 第二組}。 */
    static Map<String, Object[]> defaultTable() {
        Map<String, Object[]> rows = new LinkedHashMap<>();
        rows.put("停利 %", new Object[]{0.035, null});
        rows.put("停利 ×ATR", new Object[]{null, 1.5});
        rows.put("停損 %", new Object[]{0.07, null});
        rows.put("停損 ×ATR", new Object[]{null, 2});
        rows.put("每筆占淨值", new Object[]{0.10, 0.10});
        rows.put("單檔上限", new Object[]{0.16, 0.16});
        rows.put("最多檔數", new Object[]{6, 6});
        rows.put("最低強度", new Object[]{2, 2});
        rows.put("訊號來源", new Object[]{"便宜區、觀察買點", "便宜區、觀察買點"});
        rows.put("賣出後不買（交易日）", new Object[]{3, 3});
        rows.put("財報前不買（天）", new Object[]{14, 14});
        rows.put("時間停損（天）", new Object[]{28, 28});
        rows.put("手續費率", new Object[]{0.0008, 0.0008});
        return rows;
    }

    /** 標題列「項目｜第一組｜第二組｜說明」，之後每列一個項目。 */
    static XSSFWorkbook workbook(String sheetName, Map<String, Object[]> table, String... extraHeaders) {
        XSSFWorkbook workbook = new XSSFWorkbook();
        XSSFSheet sheet = workbook.createSheet(sheetName);
        Row header = sheet.createRow(0);
        List<String> headers = new ArrayList<>(List.of("項目", "第一組", "第二組", "說明"));
        headers.addAll(List.of(extraHeaders));
        for (int i = 0; i < headers.size(); i++) {
            header.createCell(i).setCellValue(headers.get(i));
        }
        int r = 1;
        for (Map.Entry<String, Object[]> entry : table.entrySet()) {
            Row row = sheet.createRow(r++);
            row.createCell(0).setCellValue(entry.getKey());
            for (int i = 0; i < entry.getValue().length; i++) {
                Object value = entry.getValue()[i];
                if (value instanceof Number number) {
                    row.createCell(1 + i).setCellValue(number.doubleValue());
                } else if (value != null) {
                    row.createCell(1 + i).setCellValue(value.toString());
                }
            }
            row.createCell(3).setCellValue("說明文字");
        }
        return workbook;
    }

    private static PaperSettingsReader.Result parse(Map<String, Object[]> table, String... extraHeaders) {
        return PaperSettingsReader.parse(workbook(PaperSettingsReader.SHEET, table, extraHeaders));
    }

    private static void assertDefaults(PaperSettingsReader.Result result) {
        PaperSettings first = result.groups().get(PaperGroup.FIRST).settings();
        PaperSettings second = result.groups().get(PaperGroup.SECOND).settings();
        assertEquals(0, new BigDecimal("0.035").compareTo(first.takeProfitPercent()));
        assertNull(first.takeProfitAtr());
        assertEquals(0, new BigDecimal("0.07").compareTo(first.stopPercent()));
        assertNull(first.stopAtr());
        assertNull(second.takeProfitPercent());
        assertEquals(0, new BigDecimal("1.5").compareTo(second.takeProfitAtr()));
        assertNull(second.stopPercent());
        assertEquals(0, new BigDecimal("2").compareTo(second.stopAtr()));
        for (PaperSettings settings : List.of(first, second)) {
            assertEquals(0, new BigDecimal("0.10").compareTo(settings.positionSize()));
            assertEquals(0, new BigDecimal("0.16").compareTo(settings.maxPosition()));
            assertEquals(6, settings.maxHoldings());
            assertEquals(2, settings.minStrength());
            assertEquals(List.of("便宜區", "觀察買點"), settings.sources());
            assertEquals(3, settings.cooldownDays());
            assertEquals(14, settings.earningsDays());
            assertEquals(28, settings.timeStopDays());
            assertEquals(0, new BigDecimal("0.0008").compareTo(settings.feeRate()));
        }
        assertEquals(PaperSettings.defaults(PaperGroup.FIRST), first);
        assertEquals(PaperSettings.defaults(PaperGroup.SECOND), second);
    }

    @Test
    void parsesTheDefaultTable() {
        // AC-1
        PaperSettingsReader.Result result = parse(defaultTable());

        assertTrue(result.groups().get(PaperGroup.FIRST).valid());
        assertTrue(result.groups().get(PaperGroup.SECOND).valid());
        assertDefaults(result);
        assertTrue(result.warnings().isEmpty(), result.warnings().toString());
    }

    @Test
    void percentAsNumberOrTextGivesTheSameValue() {
        // AC-1：同一格存 0.035 或填文字「3.5%」都是 0.035
        Map<String, Object[]> table = defaultTable();
        table.put("停利 %", new Object[]{"3.5%", null});
        table.put("停損 %", new Object[]{"7%", null});
        table.put("手續費率", new Object[]{"0.08%", "0.0008"});

        assertDefaults(parse(table));
    }

    @Test
    void projectDefaultFileMatchesTheBuiltInDefaults() throws Exception {
        // AC-1：專案根目錄的預設檔（Maven 執行測試時工作目錄是專案根目錄）
        assertDefaults(PaperSettingsReader.read(Path.of("paper-trading-settings.xlsx")));
    }

    @Test
    void rowsCanBeReorderedAndTheFirstSheetIsUsedWithoutASettingsSheet() {
        Map<String, Object[]> reversed = new LinkedHashMap<>();
        List<String> items = new ArrayList<>(defaultTable().keySet());
        java.util.Collections.reverse(items);
        items.forEach(item -> reversed.put(item, defaultTable().get(item)));

        assertDefaults(PaperSettingsReader.parse(workbook("Sheet1", reversed)));
    }

    @Test
    void bothTakeProfitFieldsMakeOnlyThatGroupInvalid() {
        // AC-4
        Map<String, Object[]> table = defaultTable();
        table.put("停利 ×ATR", new Object[]{1.5, 1.5});

        PaperSettingsReader.Result result = parse(table);

        assertFalse(result.groups().get(PaperGroup.FIRST).valid());
        assertEquals("停利 % 與停利 ×ATR 都有填", result.groups().get(PaperGroup.FIRST).error());
        assertTrue(result.groups().get(PaperGroup.SECOND).valid());
    }

    @Test
    void percentNumberAboveOneIsAnInputError() {
        // AC-4：「停損 %」填數值 7 不會被當成 7%
        Map<String, Object[]> table = defaultTable();
        table.put("停損 %", new Object[]{7, null});

        PaperSettingsReader.Parsed first = parse(table).groups().get(PaperGroup.FIRST);

        assertFalse(first.valid());
        assertTrue(first.error().startsWith("停損 % 填了 7，超過 100%"), first.error());
    }

    @Test
    void validatesEveryRule() {
        assertInvalid("停損 %", new Object[]{"100%", null}, "停損 % 要小於 100%");
        assertInvalid("停利 %", new Object[]{0, null}, "停利 % 要大於 0");
        assertInvalid("停損 %", new Object[]{null, null}, "停損 % 與停損 ×ATR 都沒填");
        assertInvalid("每筆占淨值", new Object[]{0.2, 0.10}, "要符合 0 < 每筆占淨值 ≤ 單檔上限 ≤ 100%");
        assertInvalid("最多檔數", new Object[]{0, 6}, "最多檔數要是 ≥ 1 的整數");
        assertInvalid("最多檔數", new Object[]{6.5, 6}, "最多檔數 要是整數（6.5）");
        assertInvalid("最低強度", new Object[]{4, 2}, "最低強度要是 1～3 的整數");
        assertInvalid("賣出後不買（交易日）", new Object[]{-1, 3}, "賣出後不買（交易日）要是 ≥ 0 的整數");
        assertInvalid("財報前不買（天）", new Object[]{null, 14}, "財報前不買（天）要是 ≥ 0 的整數");
        assertInvalid("時間停損（天）", new Object[]{0, 28}, "時間停損（天）要是 ≥ 1 的整數");
        assertInvalid("手續費率", new Object[]{"-0.1%", 0.0008}, "手續費率要 ≥ 0");
        assertInvalid("停利 %", new Object[]{"abc", null}, "停利 % 不是數字（abc）");
        assertInvalid("訊號來源", new Object[]{"火箭、月亮", "便宜區"}, "訊號來源沒有認得的名稱");
    }

    private static void assertInvalid(String item, Object[] values, String expectedError) {
        Map<String, Object[]> table = defaultTable();
        table.put(item, values);
        PaperSettingsReader.Result result = parse(table);
        PaperSettingsReader.Parsed first = result.groups().get(PaperGroup.FIRST);
        assertFalse(first.valid(), item);
        assertTrue(first.error().startsWith(expectedError), first.error());
        assertTrue(result.groups().get(PaperGroup.SECOND).valid(), item + " 不影響第二組");
    }

    @Test
    void unknownSourcesAreSkippedWithAWarningAndExtraColumnsIgnored() {
        Map<String, Object[]> table = defaultTable();
        table.put("訊號來源", new Object[]{"便宜區, 火箭 ,收盤訊號", "portfolio.xlsx 價位"});

        PaperSettingsReader.Result result = parse(table, "第三組");

        assertEquals(List.of("便宜區", "收盤訊號"), result.groups().get(PaperGroup.FIRST).settings().sources());
        assertEquals(List.of("portfolio.xlsx 價位"), result.groups().get(PaperGroup.SECOND).settings().sources());
        assertTrue(result.warnings().contains("第一組的訊號來源「火箭」不認得，已略過"), result.warnings().toString());
        assertTrue(result.warnings().stream().anyMatch(warning -> warning.contains("第三組")), result.warnings().toString());
    }

    @Test
    void missingHeaderMakesBothGroupsInvalid() {
        XSSFWorkbook workbook = new XSSFWorkbook();
        workbook.createSheet("設定").createRow(0).createCell(0).setCellValue("隨便寫");

        PaperSettingsReader.Result result = PaperSettingsReader.parse(workbook);

        assertFalse(result.groups().get(PaperGroup.FIRST).valid());
        assertFalse(result.groups().get(PaperGroup.SECOND).valid());
    }
}
