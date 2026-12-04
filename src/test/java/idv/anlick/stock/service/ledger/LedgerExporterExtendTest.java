package idv.anlick.stock.service.ledger;

import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataValidationConstraint;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.util.AreaReference;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xddf.usermodel.chart.AxisPosition;
import org.apache.poi.xddf.usermodel.chart.ChartTypes;
import org.apache.poi.xddf.usermodel.chart.XDDFCategoryAxis;
import org.apache.poi.xddf.usermodel.chart.XDDFChartData;
import org.apache.poi.xddf.usermodel.chart.XDDFDataSource;
import org.apache.poi.xddf.usermodel.chart.XDDFDataSourcesFactory;
import org.apache.poi.xddf.usermodel.chart.XDDFNumericalDataSource;
import org.apache.poi.xddf.usermodel.chart.XDDFValueAxis;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFChart;
import org.apache.poi.xssf.usermodel.XSSFDataValidationHelper;
import org.apache.poi.xssf.usermodel.XSSFDrawing;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFTable;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static idv.anlick.stock.service.ledger.LedgerExportFixture.cell;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.chartRanges;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.date;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.format;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.formula;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.number;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.open;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.rangesEnding;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.tickers;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.value;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.CASH_FLOW;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.DAILY;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.DASHBOARD;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.E;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.HOLDINGS;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.LIVE;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.PERFORMANCE;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.SECRETS;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.SETTINGS;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.TX;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.check;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.exportWith;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.holdingRow;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.importInto;
import static idv.anlick.stock.service.ledger.LedgerExporterTest.onlyNoFormula;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 會長大的區域（規格階段 3 AC-13～AC-13C，4.3.1、第 11 節）：資料超過底稿的列時，匯出檔往下延伸；擋住的內容往下搬或 409；
 * 跳過與提醒。底稿是範本，增加的資料由測試產生，全部虛構。
 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerExporterExtendTest {

    @TempDir
    static Path shared;
    static Path sample;
    static XSSFWorkbook template;

    @TempDir
    Path dir;
    LedgerExportFixture f;

    @BeforeAll
    static void createSample() throws Exception {
        sample = LedgerTestDatabases.sample(shared);
        template = open(LedgerExportFixture.TEMPLATE);
    }

    @BeforeEach
    void setUp() throws Exception {
        f = new LedgerExportFixture(dir, sample);
    }

    @AfterEach
    void noSecretsInLog(CapturedOutput output) {
        for (String secret : SECRETS) {
            assertFalse(output.getAll().contains(secret), "log 不能有 " + secret);
        }
    }

    // ---- 公式文字（測試自己的寫法，不用被測的程式）----

    private static final Pattern REF = Pattern.compile("(?<![A-Za-z0-9_$.])(\\$?)([A-Z]{1,3})(\\$?)(\\d+)(?![0-9(])");

    /** 往下移 n 列：相對列號加 n（字串常數裡的不動）。 */
    static String shift(String formula, int n) {
        StringBuilder out = new StringBuilder();
        String[] parts = formula.split("\"", -1);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                out.append('"');
            }
            if (i % 2 == 1) {
                out.append(parts[i]);
                continue;
            }
            Matcher m = REF.matcher(parts[i]);
            StringBuilder text = new StringBuilder();
            while (m.find()) {
                int row = Integer.parseInt(m.group(4)) + (m.group(3).isEmpty() ? n : 0);
                m.appendReplacement(text, Matcher.quoteReplacement(m.group(1) + m.group(2) + m.group(3) + row));
            }
            m.appendTail(text);
            out.append(text);
        }
        return out.toString();
    }

    /** sheet 第 row 列的每一個公式（欄 → 公式文字）。 */
    static Map<Integer, String> formulas(XSSFWorkbook workbook, String sheet, int row) {
        Map<Integer, String> out = new java.util.TreeMap<>();
        XSSFRow r = workbook.getSheet(sheet).getRow(row - 1);
        if (r != null) {
            for (Cell cell : r) {
                XSSFCell x = (XSSFCell) cell;
                if (x.getCTCell().isSetF()) {
                    out.put(cell.getColumnIndex(), x.getCTCell().getF().getStringValue());
                }
            }
        }
        return out;
    }

    /** 第 to 列的公式等於第 from 列往下移；數字格式相同；公式格都有存檔結果。 */
    static void copiedRow(XSSFWorkbook workbook, String sheet, int from, int to, int lastCol) {
        Map<Integer, String> source = formulas(workbook, sheet, from);
        assertFalse(source.isEmpty());
        Map<Integer, String> target = formulas(workbook, sheet, to);
        assertEquals(source.keySet(), target.keySet(), sheet + " 第 " + to + " 列的公式欄");
        source.forEach((col, text) -> assertEquals(shift(text, to - from), target.get(col),
                sheet + " 第 " + to + " 列第 " + (col + 1) + " 欄"));
        for (int c = 0; c < lastCol; c++) {
            String address = CellReference.convertNumToColString(c);
            assertEquals(format(cell(workbook, sheet, address + from)), format(cell(workbook, sheet, address + to)),
                    sheet + "!" + address + to + " 的數字格式");
        }
        for (int col : target.keySet()) {
            XSSFCell x = cell(workbook, sheet, CellReference.convertNumToColString(col) + to);
            assertTrue(x.getCTCell().isSetV() || x.getCTCell().isSetT(), sheet + " 第 " + to + " 列沒有存檔結果");
        }
    }

    static boolean warned(LedgerExporter.Result result, String... parts) {
        return result.warnings().stream().anyMatch(w -> {
            for (String part : parts) {
                if (!w.contains(part)) {
                    return false;
                }
            }
            return true;
        });
    }

    static String tableRef(XSSFWorkbook workbook, String sheet, String name) {
        for (XSSFTable table : workbook.getSheet(sheet).getTables()) {
            if (table.getName().equals(name)) {
                return table.getCTTable().getRef();
            }
        }
        return null;
    }

    static List<String> validations(XSSFWorkbook workbook, String sheet) {
        List<String> out = new ArrayList<>();
        var ws = workbook.getSheet(sheet).getCTWorksheet();
        if (ws.isSetDataValidations()) {
            for (var dv : ws.getDataValidations().getDataValidationArray()) {
                out.add(String.valueOf(dv.getSqref()).replaceAll("[\\[\\]]", ""));
            }
        }
        return out;
    }

    static List<String> conditional(XSSFWorkbook workbook, String sheet) {
        List<String> out = new ArrayList<>();
        for (var cf : workbook.getSheet(sheet).getCTWorksheet().getConditionalFormattingArray()) {
            out.add(String.valueOf(cf.getSqref()).replaceAll("[\\[\\]]", ""));
        }
        return out;
    }

    static LedgerExporter.Extended extended(LedgerExporter.Result result, String area) {
        return result.extended().stream().filter(e -> e.area().equals(area)).findFirst().orElse(null);
    }

    /** 範本的公式把引用 Transactions、起始列 ≤ 6、結束列 505 的範圍（逐列的除外）換成 to（測試自己的寫法）。 */
    static String extendedTemplateFormula(String formula, String sheet, int row, int to) {
        Pattern area = Pattern.compile("(?:('[^']+'|[A-Za-z_][\\w.]*)!)?(\\$?[A-Z]{1,3}\\$?)(\\d+):(\\$?[A-Z]{1,3})(\\$?)(\\d+)");
        StringBuilder out = new StringBuilder();
        String[] parts = formula.split("\"", -1);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                out.append('"');
            }
            if (i % 2 == 1) {
                out.append(parts[i]);
                continue;
            }
            Matcher m = area.matcher(parts[i]);
            StringBuilder text = new StringBuilder();
            while (m.find()) {
                String target = m.group(1) == null ? sheet : m.group(1).replace("'", "");
                boolean perRow = m.group(5).isEmpty() && sheet.equals(TX) && row >= 6 && row <= 505;
                boolean extend = target.equals(TX) && Integer.parseInt(m.group(3)) <= 6
                        && Integer.parseInt(m.group(6)) == 505 && !perRow;
                String replacement = extend ? (m.group(1) == null ? "" : m.group(1) + "!") + m.group(2) + m.group(3)
                        + ":" + m.group(4) + m.group(5) + to : m.group();
                m.appendReplacement(text, Matcher.quoteReplacement(replacement));
            }
            m.appendTail(text);
            out.append(text);
        }
        return out.toString();
    }

    // ---- AC-13 ----

    @Test
    @DisplayName("AC-13：Transactions 501 筆：第 506 列複製第 505 列，引用的範圍延伸到 506；500 筆不延伸")
    void transactions501() throws Exception {
        f.addTransactions(488, "2026-03-31", "DEPOSIT", 1);
        LedgerExporter.Result result = f.export();
        assertEquals(List.of(new LedgerExporter.Extended(TX, TX, 505, 506, 1296)), result.extended());
        assertFalse(warned(result, "沒有延伸"), result.warnings().toString());
        try (XSSFWorkbook book = open(result.file())) {
            assertEquals(LocalDate.of(2026, 3, 31), date(book, TX, "A506"));
            assertEquals("DEPOSIT", value(book, TX, "C506"));
            assertNull(value(book, TX, "A507"));
            copiedRow(book, TX, 505, 506, 21);
            assertEquals("IF(D506=\"\",\"\",SUMIFS($N$6:N505,$D$6:D505,D506))", formula(book, TX, "O506"));
            assertEquals("G506*F506*Settings!$B$11", formula(book, TX, "I506"));
            assertEquals(0.0, value(book, TX, "I506"));
            assertEquals(List.of(), rangesEnding(book, TX, 6, 505, 6, 506));
            assertEquals("A5:U506", tableRef(book, TX, "TransactionsTable"));
            assertEquals(List.of("C6:C506", "E6:E506"), validations(book, TX));

            List<String> different = new ArrayList<>();
            for (int s = 0; s < template.getNumberOfSheets(); s++) {
                String name = template.getSheetName(s);
                for (Row row : template.getSheetAt(s)) {
                    for (Cell cell : row) {
                        XSSFCell x = (XSSFCell) cell;
                        if (!x.getCTCell().isSetF() || (name.equals(TX) && cell.getColumnIndex() == 8
                                && row.getRowNum() < 18)) {
                            continue;
                        }
                        String expected = extendedTemplateFormula(x.getCTCell().getF().getStringValue(), name,
                                row.getRowNum() + 1, 506);
                        String actual = formula(book, name, x.getReference());
                        if (!expected.equals(actual)) {
                            different.add(name + "!" + x.getReference() + " " + expected + " → " + actual);
                        }
                    }
                }
            }
            assertEquals(List.of(), different);

            assertEquals(9195.849, number(book, DASHBOARD, "D5"), E);
            assertEquals(9988, number(book, DASHBOARD, "J5"), E);
            assertEquals(10365.849, number(book, DASHBOARD, "G5"), E);
            assertEquals(377.849, number(book, DASHBOARD, "M5"), E);
            assertEquals(488, number(book, CASH_FLOW, "B8"), E);
        }
        assertEquals(0, onlyNoFormula(check(result.file(), f.db)));
        assertEquals(0, result.differences().size());

        f.sql("DELETE FROM transactions WHERE seq = " + f.maxSeq("transactions"));
        LedgerExporter.Result fits = f.export();
        assertEquals(List.of(), fits.extended());
        try (XSSFWorkbook book = open(fits.file())) {
            assertNotNull(value(book, TX, "A505"));
            for (Cell cell : book.getSheet(TX).getRow(505)) {
                assertNull(value(cell), "第 506 列 " + cell.getAddress());
                assertFalse(((XSSFCell) cell).getCTCell().isSetF());
            }
        }
    }

    @Test
    @DisplayName("AC-13：效能：3,000 筆在 30 秒內匯出，第 3,005 列有公式")
    void transactions3000() throws Exception {
        f.addTransactions(2987, "2026-03-31", "DEPOSIT", 1);
        long start = System.nanoTime();
        LedgerExporter.Result result = f.export();
        double seconds = (System.nanoTime() - start) / 1e9;
        System.out.println("AC-13 3000 transactions exported in " + String.format("%.1f", seconds) + " s");
        assertTrue(seconds <= 30, seconds + " s");
        assertEquals(List.of(new LedgerExporter.Extended(TX, TX, 505, 3005, 1299)), result.extended());
        try (XSSFWorkbook book = open(result.file())) {
            assertEquals("IF(D3005=\"\",\"\",SUMIFS($N$6:N3004,$D$6:D3004,D3005))", formula(book, TX, "O3005"));
            assertEquals("A5:U3005", tableRef(book, TX, "TransactionsTable"));
        }
    }

    @Test
    @DisplayName("AC-13：再延伸（E3 當底稿，再加 1 筆）與原樣重來（E3 → DB3 → E4 和 E3 相同）")
    void extendAgain() throws Exception {
        f.addTransactions(488, "2026-03-31", "DEPOSIT", 1);
        Path e3 = Files.copy(f.export().file(), dir.resolve("e3.xlsx"));

        Path db3 = importInto(e3, dir.resolve("db3/portfolio-ledger.db"), true);
        assertEquals(LedgerStore.read(f.db).rows(), LedgerStore.read(db3).rows());
        LedgerExporter.Result e4 = exportWith(db3, e3, dir.resolve("reports4"));
        assertEquals(List.of(), e4.extended());
        try (XSSFWorkbook a = open(e3); XSSFWorkbook b = open(e4.file())) {
            LedgerExportFixture.assertSameCells(a, b);
            assertEquals(LedgerExportFixture.structure(a), LedgerExportFixture.structure(b));
        }

        f.addTransactions(1, "2026-03-31", "DEPOSIT", 1);
        LedgerExporter.Result again = f.export(e3);
        assertEquals(1, again.extended().size());
        assertEquals(TX, again.extended().get(0).area());
        assertEquals(506, again.extended().get(0).from());
        assertEquals(507, again.extended().get(0).to());
        try (XSSFWorkbook book = open(again.file())) {
            copiedRow(book, TX, 506, 507, 21);
            assertEquals("A5:U507", tableRef(book, TX, "TransactionsTable"));
            assertEquals(List.of("C6:C507", "E6:E507"), validations(book, TX));
            assertEquals(List.of(), rangesEnding(book, TX, 6, 506, 6, 507));
            assertTrue(conditional(book, TX).contains("U6:U507"), conditional(book, TX).toString());
        }
    }

    // ---- AC-13A ----

    @Test
    @DisplayName("AC-13A：股票清單 51 檔：Settings 表格到第 64 列、Holdings 到第 56 列，引用的範圍跟著延伸")
    void stocks51() throws Exception {
        f.addStocks(1.0, tickers("Z", 49));
        LedgerExporter.Result result = f.export();
        assertEquals(List.of(new LedgerExporter.Extended(SETTINGS, "股票清單", 63, 64, 3),
                new LedgerExporter.Extended(HOLDINGS, HOLDINGS, 55, 56, 58)), result.extended());
        assertFalse(warned(result, "往下移"), result.warnings().toString());
        try (XSSFWorkbook book = open(result.file())) {
            assertEquals("A13:J64", tableRef(book, SETTINGS, "SecuritiesTable"));
            assertEquals("Z49", value(book, SETTINGS, "A64"));
            copiedRow(book, SETTINGS, 63, 64, 10);
            assertEquals("IFERROR(VLOOKUP(A64,LivePrices!$A$2:$C$109,2,0),\"\")", formula(book, SETTINGS, "H64"));
            assertEquals("A5:T56", tableRef(book, HOLDINGS, "HoldingsTable"));
            assertEquals("Z49", value(book, HOLDINGS, "A56"));
            copiedRow(book, HOLDINGS, 55, 56, 20);
            assertEquals("SUM(Holdings!$H$6:$H$56)", formula(book, DASHBOARD, "A5"));
            assertEquals(List.of(), rangesEnding(book, SETTINGS, 14, 63, 14, 64));
            assertEquals(List.of(), rangesEnding(book, HOLDINGS, 6, 55, 6, 56));
            assertEquals(List.of("B14:B64", "E14:E64"), validations(book, SETTINGS));
        }
        LedgerCheckResult check = check(result.file(), f.db);
        int noFormula = onlyNoFormula(check);
        System.out.println("AC-13A 51 stocks no-formula cells " + noFormula);
        assertEquals(noFormula, result.differences().size());
        try (XSSFWorkbook book = open(result.file())) {
            for (String ticker : tickers("Z", 49)) {
                assertTrue(holdingRow(book, ticker) > 0, ticker);
            }
        }
    }

    /** prices 表照抄。 */
    static void copyPrices(Path from, Path to) throws Exception {
        List<String> values = new ArrayList<>();
        LedgerTestDatabases.prices(from).forEach((ticker, row) -> values.add("('" + ticker + "', " + row.get(0) + ", "
                + (row.get(1) == null ? "NULL" : "'" + row.get(1) + "'") + ")"));
        LedgerTestDatabases.execute(to, "INSERT INTO prices VALUES " + String.join(", ", values));
    }

    private static final Pattern HOLDING_REF = Pattern.compile(
            "(?<![A-Za-z0-9_$.])(Settings!)?(\\$?)([A-Z]{1,3})(\\$?)(\\d+)(?![0-9(])");

    /** Holdings 來源列複製到新的列（測試自己的寫法）：引用 Settings 的相對列號加 k，其他相對列號加 rows。 */
    static String shiftHoldings(String formula, int k, int rows) {
        Matcher m = HOLDING_REF.matcher(formula);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            int n = m.group(4).isEmpty() ? (m.group(1) != null ? k : rows) : 0;
            m.appendReplacement(out, Matcher.quoteReplacement((m.group(1) == null ? "" : m.group(1)) + m.group(2)
                    + m.group(3) + m.group(4) + (Integer.parseInt(m.group(5)) + n)));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** Holdings 第 a、b 列對調（像在 Calc 剪下貼上）：引用的 Settings 列互換，同一列的參照仍指向自己。 */
    static void swapHoldings(XSSFWorkbook workbook, int a, int b, int settingsA, int settingsB) {
        XSSFSheet sheet = workbook.getSheet(HOLDINGS);
        for (int c = 0; c < 22; c++) {
            XSSFCell x = sheet.getRow(a - 1).getCell(c);
            XSSFCell y = sheet.getRow(b - 1).getCell(c);
            if (x == null || y == null || !x.getCTCell().isSetF() || !y.getCTCell().isSetF()) {
                continue;
            }
            String fx = x.getCTCell().getF().getStringValue();
            String fy = y.getCTCell().getF().getStringValue();
            x.getCTCell().getF().setStringValue(fx.replaceAll("(Settings!\\$?[A-Z]+\\$?)" + settingsA + "(?!\\d)",
                    "$1" + settingsB));
            y.getCTCell().getF().setStringValue(fy.replaceAll("(Settings!\\$?[A-Z]+\\$?)" + settingsB + "(?!\\d)",
                    "$1" + settingsA));
        }
    }

    @Test
    @DisplayName("AC-13A：來源列不是最後一列（Holdings 第 54、55 列對調）→ 第 56 列從第 54 列複製，引用 Settings 第 64 列")
    void holdingsSourceNotLast() throws Exception {
        f.changeBase(workbook -> swapHoldings(workbook, 54, 55, 62, 63));
        f.addStocks(1.0, tickers("Z", 49));
        LedgerExporter.Result result = f.export();
        try (XSSFWorkbook book = open(result.file())) {
            assertEquals("Z49", value(book, HOLDINGS, "A56"));
            Map<Integer, String> source = formulas(book, HOLDINGS, 54);
            Map<Integer, String> row56 = formulas(book, HOLDINGS, 56);
            assertEquals(source.keySet(), row56.keySet());
            source.forEach((col, text) -> assertEquals(shiftHoldings(text, 1, 2), row56.get(col),
                    "第 " + (col + 1) + " 欄"));
            for (String text : row56.values()) {
                Matcher m = Pattern.compile("Settings!\\$?[A-Z]+(\\d+)").matcher(text);
                while (m.find()) {
                    assertEquals("64", m.group(1), text);
                }
            }
            assertEquals("IF(Settings!A64=\"\",\"\",Settings!A64)", row56.get(0));
        }
    }

    @Test
    @DisplayName("AC-13A：Holdings 對不上股票清單的最後一列 → 51 檔 409，50 檔 200")
    void holdingsMismatch() throws Exception {
        f.changeBase(workbook -> {
            XSSFCell ticker = workbook.getSheet(HOLDINGS).getRow(54).getCell(0);
            ticker.getCTCell().getF().setStringValue("IF(Settings!A14=\"\",\"\",Settings!A14)");
        });
        f.addStocks(1.0, tickers("Z", 48));
        f.export();
        f.addStocks(1.0, "Z49");
        LedgerExportException e = f.fails(409);
        assertTrue(e.getMessage().contains("Holdings"), e.getMessage());
    }

    @Test
    @DisplayName("AC-13A：範本 52 檔不搬；53 檔「資料來源與限制」往下移 3 列；E5 原樣重來")
    void stocksMoveNotes() throws Exception {
        f.addStocks(1.0, tickers("Z", 50));
        LedgerExporter.Result r52 = f.export();
        assertFalse(warned(r52, "往下移"), r52.warnings().toString());

        f.addStocks(1.0, "Z51");
        LedgerExporter.Result r53 = f.export();
        assertTrue(warned(r53, "Settings", "往下移了 3 列"), r53.warnings().toString());
        try (XSSFWorkbook book = open(r53.file())) {
            assertEquals("A13:J66", tableRef(book, SETTINGS, "SecuritiesTable"));
            for (int r = 66; r <= 70; r++) {
                XSSFRow before = template.getSheet(SETTINGS).getRow(r - 1);
                XSSFRow after = book.getSheet(SETTINGS).getRow(r + 2);
                assertEquals(before.getHeight(), after.getHeight(), "第 " + r + " 列的列高");
                for (int c = 0; c < 10; c++) {
                    String from = CellReference.convertNumToColString(c) + r;
                    String to = CellReference.convertNumToColString(c) + (r + 3);
                    assertEquals(value(template, SETTINGS, from), value(book, SETTINGS, to), to);
                    assertEquals(format(cell(template, SETTINGS, from)), format(cell(book, SETTINGS, to)), to);
                    XSSFCell a = cell(template, SETTINGS, from);
                    XSSFCell b = cell(book, SETTINGS, to);
                    if (a != null) {
                        assertNotNull(b, to);
                        assertEquals(a.getCellStyle().getFont().getBold(), b.getCellStyle().getFont().getBold(), to);
                        assertEquals(a.getCellStyle().getFillForegroundColor(), b.getCellStyle().getFillForegroundColor(),
                                to);
                    }
                }
            }
            assertTrue(book.getSheet(SETTINGS).getMergedRegions().stream()
                    .anyMatch(region -> region.formatAsString().equals("A69:D69")));
            assertFalse(book.getSheet(SETTINGS).getMergedRegions().stream()
                    .anyMatch(region -> region.formatAsString().equals("A66:D66")));
            assertEquals("Z51", value(book, SETTINGS, "A66"));
            for (String address : List.of("A67", "B67", "A68", "D68")) {
                assertNull(value(book, SETTINGS, address), address);
            }
        }
        assertEquals(r53.differences().size(), onlyNoFormula(check(r53.file(), f.db)));

        Path e5 = Files.copy(r53.file(), dir.resolve("e5.xlsx"));
        Path db5 = importInto(e5, dir.resolve("db5/portfolio-ledger.db"), false);
        copyPrices(f.db, db5);
        LedgerExporter.Result e6 = exportWith(db5, e5, dir.resolve("reports6"));
        assertFalse(warned(e6, "往下移"), e6.warnings().toString());
        assertEquals(List.of(), e6.extended());
        try (XSSFWorkbook a = open(e5); XSSFWorkbook b = open(e6.file())) {
            LedgerExportFixture.assertSameCells(a, b);
            assertEquals(LedgerExportFixture.structure(a), LedgerExportFixture.structure(b));
        }
    }

    @Test
    @DisplayName("AC-13A：Settings A65 只有文字：51 檔不搬；52 檔「備註」移到 A67、說明區移到第 68～72 列")
    void stocksMoveText() throws Exception {
        f.changeBase(workbook -> workbook.getSheet(SETTINGS).createRow(64).createCell(0).setCellValue("備註"));
        f.addStocks(1.0, tickers("Z", 49));
        LedgerExporter.Result r51 = f.export();
        assertFalse(warned(r51, "往下移"), r51.warnings().toString());
        try (XSSFWorkbook book = open(r51.file())) {
            assertEquals("備註", value(book, SETTINGS, "A65"));
        }
        f.addStocks(1.0, "Z50");
        LedgerExporter.Result r52 = f.export();
        assertTrue(warned(r52, "Settings", "往下移了 2 列"), r52.warnings().toString());
        try (XSSFWorkbook book = open(r52.file())) {
            assertEquals("Z50", value(book, SETTINGS, "A65"));
            assertEquals("備註", value(book, SETTINGS, "A67"));
            assertEquals("資料來源與限制", value(book, SETTINGS, "A68"));
            assertEquals(value(template, SETTINGS, "A70"), value(book, SETTINGS, "A72"));
            assertNull(value(book, SETTINGS, "A66"));
        }
    }

    @Test
    @DisplayName("AC-13A：Settings A65 有公式：51 檔不搬；52 檔 409（Settings、65、公式）")
    void stocksMoveFormula(CapturedOutput output) throws Exception {
        f.changeBase(workbook -> workbook.getSheet(SETTINGS).createRow(64).createCell(0).setCellFormula("1+1"));
        f.addStocks(1.0, tickers("Z", 49));
        try (XSSFWorkbook book = open(f.export().file())) {
            assertEquals("1+1", formula(book, SETTINGS, "A65"));
        }
        f.addStocks(1.0, "Z50");
        LedgerExportException e = f.fails(409);
        for (String part : List.of("Settings", "65", "公式")) {
            assertTrue(e.getMessage().contains(part), e.getMessage());
        }
        assertTrue(output.getAll().contains("Ledger export rejected (cannot extend)"), output.getAll());
    }

    @Test
    @DisplayName("AC-13A：Settings A65 被其他工作表引用 → 52 檔 409（隨手記!A1）")
    void stocksMoveReferenced() throws Exception {
        f.changeBase(workbook -> {
            workbook.getSheet(SETTINGS).createRow(64).createCell(0).setCellValue("備註");
            workbook.createSheet("隨手記").createRow(0).createCell(0).setCellFormula("Settings!A65");
        });
        f.addStocks(1.0, tickers("Z", 50));
        LedgerExportException e = f.fails(409);
        assertTrue(e.getMessage().contains("隨手記!A1"), e.getMessage());
    }

    @Test
    @DisplayName("AC-13A：要搬的列上有資料驗證 → 53 檔 409（Settings、資料驗證）")
    void stocksMoveValidation() throws Exception {
        f.changeBase(workbook -> {
            XSSFSheet sheet = workbook.getSheet(SETTINGS);
            XSSFDataValidationHelper helper = new XSSFDataValidationHelper(sheet);
            DataValidationConstraint list = helper.createExplicitListConstraint(new String[]{"是", "否"});
            sheet.addValidationData(helper.createValidation(list, new CellRangeAddressList(67, 67, 0, 0)));
        });
        f.addStocks(1.0, tickers("Z", 51));
        LedgerExportException e = f.fails(409);
        assertTrue(e.getMessage().contains("Settings") && e.getMessage().contains("資料驗證"), e.getMessage());
    }

    @Test
    @DisplayName("AC-13A：Holdings A57 只有文字 → 52 檔「x」移到 A59；A57 有公式 → 409（Holdings、57、公式）")
    void holdingsMove() throws Exception {
        f.changeBase(workbook -> workbook.getSheet(HOLDINGS).createRow(56).createCell(0).setCellValue("x"));
        f.addStocks(1.0, tickers("Z", 50));
        LedgerExporter.Result result = f.export();
        assertTrue(warned(result, "Holdings", "往下移了 2 列"), result.warnings().toString());
        try (XSSFWorkbook book = open(result.file())) {
            assertEquals("x", value(book, HOLDINGS, "A59"));
            assertEquals("Z50", value(book, HOLDINGS, "A57"));
            assertEquals("A5:T57", tableRef(book, HOLDINGS, "HoldingsTable"));
        }

        f.changeBase(workbook -> workbook.getSheet(HOLDINGS).getRow(56).getCell(0).setCellFormula("1"));
        LedgerExportException e = f.fails(409);
        for (String part : List.of("Holdings", "57", "公式")) {
            assertTrue(e.getMessage().contains(part), e.getMessage());
        }
    }

    // ---- AC-13B ----

    /** 在 Daily Assets 加一個折線圖：類別 A6:A496、值 B6:B496。 */
    static void addDailyChart(XSSFWorkbook workbook) {
        XSSFSheet sheet = workbook.getSheet(DAILY);
        XSSFDrawing drawing = sheet.createDrawingPatriarch();
        XSSFChart chart = drawing.createChart(drawing.createAnchor(0, 0, 0, 0, 8, 1, 16, 4));
        XDDFCategoryAxis x = chart.createCategoryAxis(AxisPosition.BOTTOM);
        XDDFValueAxis y = chart.createValueAxis(AxisPosition.LEFT);
        XDDFDataSource<Double> categories = XDDFDataSourcesFactory.fromNumericCellRange(sheet,
                new CellRangeAddress(5, 495, 0, 0));
        XDDFNumericalDataSource<Double> values = XDDFDataSourcesFactory.fromNumericCellRange(sheet,
                new CellRangeAddress(5, 495, 1, 1));
        XDDFChartData data = chart.createData(ChartTypes.LINE, x, y);
        data.addSeries(categories, values);
        chart.plot(data);
    }

    @Test
    @DisplayName("AC-13B：Daily Assets 492 筆：跳過第 67 列、延伸到第 498 列，條件格式與圖表跟著延伸")
    void dailyAssets() throws Exception {
        f.changeBase(LedgerExporterExtendTest::addDailyChart);
        f.addDaily(489, LocalDate.of(2026, 2, 19));
        LedgerExporter.Result result = f.export();
        assertTrue(warned(result, "67"), result.warnings().toString());
        assertFalse(warned(result, "沒有延伸"), result.warnings().toString());
        assertEquals(new LedgerExporter.Extended(DAILY, DAILY, 496, 498, 4), extended(result, DAILY));
        try (XSSFWorkbook book = open(result.file())) {
            assertEquals(LocalDate.of(2026, 2, 13), date(book, DAILY, "A6"));
            assertNotNull(value(book, DAILY, "A66"));
            assertNull(value(book, DAILY, "A67"));
            assertEquals("SUM(F7:F66)", formula(book, DAILY, "F67"));
            assertNotNull(value(book, DAILY, "A68"));
            assertNotNull(value(book, DAILY, "A498"));
            assertNull(value(book, DAILY, "A499"));
            for (int row : List.of(497, 498)) {
                for (String col : List.of("D", "E")) {
                    assertEquals(shift(formula(book, DAILY, col + 496), row - 496), formula(book, DAILY, col + row));
                    assertEquals(format(cell(book, DAILY, col + 496)), format(cell(book, DAILY, col + row)));
                    assertTrue(cell(book, DAILY, col + row).getCTCell().isSetV(), col + row);
                }
            }
            List<String> cf = conditional(book, DAILY);
            assertTrue(cf.contains("D7:D498") && cf.contains("E7:E498") && cf.contains("D7:D443"), cf.toString());
            assertEquals(List.of(List.of("'Daily Assets'!$A$6:$A$498", "'Daily Assets'!$B$6:$B$498")),
                    chartRanges(book.getSheet(DAILY)));
        }
    }

    @Test
    @DisplayName("AC-13B：期末總資產 2028-06：Cash Flow、Performance 延伸到第 35 列；一筆 2028-02 的交易延伸到第 31 列")
    void months() throws Exception {
        f.addMonthly("2028-06", 9900);
        LedgerExporter.Result result = f.export();
        assertFalse(warned(result, "2028-06"), result.warnings().toString());
        assertEquals(new LedgerExporter.Extended(CASH_FLOW, CASH_FLOW, 29, 35, 1), extended(result, CASH_FLOW));
        assertEquals(new LedgerExporter.Extended(PERFORMANCE, PERFORMANCE, 29, 35, 2), extended(result, PERFORMANCE));
        try (XSSFWorkbook book = open(result.file())) {
            for (String sheet : List.of(CASH_FLOW, PERFORMANCE)) {
                for (int r = 30; r <= 35; r++) {
                    assertEquals(YearMonth.of(2028, r - 29).atDay(1), date(book, sheet, "A" + r), sheet + r);
                    assertEquals(shift(formula(book, sheet, "A29"), r - 29), formula(book, sheet, "A" + r));
                }
                assertNull(value(book, sheet, "A36"));
            }
            assertEquals(9900.0, value(book, PERFORMANCE, "B35"));
            assertEquals("A5:I35", tableRef(book, CASH_FLOW, "CashFlowTable"));
            assertEquals("A5:H35", tableRef(book, PERFORMANCE, "PerformanceTable"));
            assertTrue(conditional(book, PERFORMANCE).contains("F6:F35"), conditional(book, PERFORMANCE).toString());
            assertEquals(List.of(), rangesEnding(book, CASH_FLOW, 6, 29, 6, 35));
            assertEquals(List.of(), rangesEnding(book, PERFORMANCE, 6, 29, 6, 35));
        }
        LedgerCheckResult check = check(result.file(), f.db);
        assertEquals(result.differences().size(), onlyNoFormula(check));
        for (String sheet : List.of(CASH_FLOW, PERFORMANCE)) {
            assertTrue(check.differences().stream().noneMatch(d -> d.sheet().equals(sheet)),
                    check.differences().toString());
        }

        LedgerExportFixture other = new LedgerExportFixture(dir.resolve("deposit"), sample);
        other.sql("INSERT INTO transactions (seq, trade_date, type, amount) VALUES (14, '2028-02-15', 'DEPOSIT', 1)");
        try (XSSFWorkbook book = open(other.export().file())) {
            for (String sheet : List.of(CASH_FLOW, PERFORMANCE)) {
                assertEquals(LocalDate.of(2028, 2, 1), date(book, sheet, "A31"));
                assertNull(value(book, sheet, "A32"));
            }
            assertEquals(1, number(book, CASH_FLOW, "B31"), E);
        }
    }

    @Test
    @DisplayName("AC-13B：月份表下面有內容：Performance A30「合計」往下移 6 列；B30 有公式 → 409")
    void monthsMove() throws Exception {
        f.addMonthly("2028-06", 9900);
        f.changeBase(workbook -> workbook.getSheet(PERFORMANCE).getRow(29).createCell(0).setCellValue("合計"));
        LedgerExporter.Result result = f.export();
        assertTrue(warned(result, "Performance", "往下移了 6 列"), result.warnings().toString());
        try (XSSFWorkbook book = open(result.file())) {
            assertEquals("合計", value(book, PERFORMANCE, "A36"));
            for (int r = 30; r <= 35; r++) {
                assertEquals(YearMonth.of(2028, r - 29).atDay(1), date(book, PERFORMANCE, "A" + r));
            }
        }

        f.changeBase(workbook -> workbook.getSheet(PERFORMANCE).getRow(29).createCell(1).setCellFormula("SUM(B6:B29)"));
        LedgerExportException e = f.fails(409);
        for (String part : List.of("Performance", "30", "公式")) {
            assertTrue(e.getMessage().contains(part), e.getMessage());
        }
    }

    @Test
    @DisplayName("AC-13B：LivePrices 120 檔：Settings 即時價格的範圍延伸到第 121 列；108 檔不變")
    void livePrices() throws Exception {
        for (String ticker : tickers("Y", 96)) {
            f.addPrice(ticker, 1, LedgerTestDatabases.PRICE_TIME);
        }
        for (String ticker : tickers("X", 10)) {
            f.addPrice(ticker, 1, LedgerTestDatabases.PRICE_TIME);
        }
        LedgerExporter.Result fits = f.export();
        assertEquals(List.of(), fits.extended());
        try (XSSFWorkbook book = open(fits.file())) {
            assertEquals("IFERROR(VLOOKUP(A14,LivePrices!$A$2:$C$109,2,0),\"\")", formula(book, SETTINGS, "H14"));
            assertNotNull(value(book, LIVE, "A109"));
        }
        for (String ticker : tickers("W", 12)) {
            f.addPrice(ticker, 1, LedgerTestDatabases.PRICE_TIME);
        }
        LedgerExporter.Result result = f.export();
        assertEquals(List.of(new LedgerExporter.Extended(LIVE, LIVE, 109, 121, 50)), result.extended());
        try (XSSFWorkbook book = open(result.file())) {
            assertNotNull(value(book, LIVE, "A121"));
            assertNull(value(book, LIVE, "A122"));
            for (int r = 14; r <= 63; r++) {
                assertEquals("IFERROR(VLOOKUP(A" + r + ",LivePrices!$A$2:$C$121,2,0),\"\")",
                        formula(book, SETTINGS, "H" + r));
            }
        }
    }

    // ---- AC-13C ----

    @Test
    @DisplayName("AC-13C：Daily Assets 第 497 列只有備註「合計」：跳過、不補公式，第 498 列從第 496 列複製")
    void dailyTotalRow() throws Exception {
        f.changeBase(workbook -> workbook.getSheet(DAILY).createRow(496).createCell(5).setCellValue("合計"));
        f.addDaily(488, LocalDate.of(2026, 2, 19));
        LedgerExporter.Result result = f.export();
        assertTrue(warned(result, "67") && warned(result, "497"), result.warnings().toString());
        try (XSSFWorkbook book = open(result.file())) {
            assertNotNull(value(book, DAILY, "A496"));
            assertNull(value(book, DAILY, "A497"));
            assertEquals("合計", value(book, DAILY, "F497"));
            assertNull(formula(book, DAILY, "D497"));
            assertNull(formula(book, DAILY, "E497"));
            assertNotNull(value(book, DAILY, "A498"));
            assertEquals(shift(formula(book, DAILY, "D496"), 2), formula(book, DAILY, "D498"));
            assertEquals(shift(formula(book, DAILY, "E496"), 2), formula(book, DAILY, "E498"));
        }
    }

    @Test
    @DisplayName("AC-13C：Transactions 第 12 列的備註「隔開」：跳過；E1′ 匯入再匯出每一格相同、沒有「跳過」的提醒")
    void transactionGap() throws Exception {
        f.changeBase(workbook -> workbook.getSheet(TX).getRow(11).createCell(11).setCellValue("隔開"));
        LedgerExporter.Result result = f.export();
        assertTrue(warned(result, "12", "跳過"), result.warnings().toString());
        try (XSSFWorkbook book = open(result.file())) {
            assertNotNull(value(book, TX, "A11"));
            assertNull(value(book, TX, "A12"));
            assertEquals("隔開", value(book, TX, "L12"));
            assertNotNull(value(book, TX, "A19"));
            assertNull(value(book, TX, "A20"));
        }
        Path e1 = Files.copy(result.file(), dir.resolve("e1-gap.xlsx"));
        Path db2 = importInto(e1, dir.resolve("db2/portfolio-ledger.db"), true);
        assertEquals(LedgerStore.read(f.db).rows(), LedgerStore.read(db2).rows());
        LedgerExporter.Result again = exportWith(db2, e1, dir.resolve("reports2"));
        assertFalse(warned(again, "跳過"), again.warnings().toString());
        try (XSSFWorkbook a = open(e1); XSSFWorkbook b = open(again.file())) {
            LedgerExportFixture.assertSameCells(a, b);
        }
    }

    @Test
    @DisplayName("AC-13C：Transactions 第 507 列的備註「隔開」：503 筆放在第 6～506、508～509 列，延伸到第 509 列")
    void transactionGapBelow() throws Exception {
        f.changeBase(workbook -> workbook.getSheet(TX).createRow(506).createCell(11).setCellValue("隔開"));
        f.addTransactions(490, "2026-03-31", "DEPOSIT", 1);
        LedgerExporter.Result result = f.export();
        assertTrue(warned(result, "507"), result.warnings().toString());
        assertEquals(List.of(new LedgerExporter.Extended(TX, TX, 505, 509, 1299)), result.extended());
        try (XSSFWorkbook book = open(result.file())) {
            assertNotNull(value(book, TX, "A506"));
            assertNull(value(book, TX, "A507"));
            assertEquals("隔開", value(book, TX, "L507"));
            assertTrue(formulas(book, TX, 507).isEmpty());
            assertNotNull(value(book, TX, "A508"));
            assertNotNull(value(book, TX, "A509"));
            assertNull(value(book, TX, "A510"));
            Map<Integer, String> source = formulas(template, TX, 505);
            for (int row : List.of(508, 509)) {
                Map<Integer, String> target = formulas(book, TX, row);
                assertEquals(source.keySet(), target.keySet());
                int r = row;
                source.forEach((col, text) -> assertEquals(shift(text, r - 505), target.get(col)));
            }
        }
    }

    @Test
    @DisplayName("AC-13C：沒有跟著延伸的範圍（隨手記!A1 = SUM(Transactions!$A$100:$A$505)）：501 筆提醒，500 筆不提醒")
    void notExtended() throws Exception {
        f.changeBase(workbook -> workbook.createSheet("隨手記").createRow(0).createCell(0)
                .setCellFormula("SUM(Transactions!$A$100:$A$505)"));
        f.addTransactions(487, "2026-03-31", "DEPOSIT", 1);
        assertFalse(warned(f.export(), "沒有延伸"));
        f.addTransactions(1, "2026-03-31", "DEPOSIT", 1);
        LedgerExporter.Result result = f.export();
        assertTrue(warned(result, "隨手記!A1", "沒有延伸"), result.warnings().toString());
        try (XSSFWorkbook book = open(result.file())) {
            assertEquals("SUM(Transactions!$A$100:$A$505)", formula(book, "隨手記", "A1"));
        }
    }

    @Test
    @DisplayName("AC-13C：底稿有樞紐分析表：延伸時提醒範圍不會跟著延伸")
    void pivotTable() throws Exception {
        f.changeBase(workbook -> {
            XSSFSheet pivot = workbook.createSheet("樞紐");
            pivot.createPivotTable(new AreaReference("Transactions!A5:U505", SpreadsheetVersion.EXCEL2007),
                    new CellReference("A1"), workbook.getSheet(TX)).addRowLabel(2);
        });
        f.addTransactions(488, "2026-03-31", "DEPOSIT", 1);
        LedgerExporter.Result result = f.export();
        assertTrue(warned(result, "樞紐分析表"), result.warnings().toString());
    }
}
