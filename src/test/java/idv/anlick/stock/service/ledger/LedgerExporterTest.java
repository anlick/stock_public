package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerExportFixture.CellInfo;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterAll;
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
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static idv.anlick.stock.service.ledger.LedgerExportFixture.CLOCK;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.FILE_NAME;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.TEMPLATE;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.cell;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.cells;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.date;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.files;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.formula;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.number;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.open;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.structure;
import static idv.anlick.stock.service.ledger.LedgerExportFixture.value;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 匯出 xlsx 的內容（規格階段 3 AC-3～AC-12、AC-15、AC-16）：範例帳本用範本當底稿匯出（E1），以及改過的資料、現價、
 * 不能匯出的情況。全部離線，資料是虛構的範例帳本。
 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerExporterTest {

    static final String TX = "Transactions";
    static final String SETTINGS = "Settings";
    static final String HOLDINGS = "Holdings";
    static final String DASHBOARD = "Dashboard";
    static final String DAILY = "Daily Assets";
    static final String PERFORMANCE = "Performance";
    static final String CASH_FLOW = "Cash Flow";
    static final String LIVE = "LivePrices";
    /** 範例帳本留在 log 裡就是外洩（AC-16）。 */
    static final List<String> SECRETS = List.of("138.56", "8707.849", "9877.849", "10.677", "AAA", "BBB", "CCC",
            "Z49", "00123", "加碼");
    static final double E = 1e-6;

    @TempDir
    static Path shared;
    static Path sample;
    static Path e1File;
    static LedgerExporter.Result e1;
    static XSSFWorkbook e1Book;
    static XSSFWorkbook template;

    @TempDir
    Path dir;
    LedgerExportFixture f;

    @BeforeAll
    static void exportE1() throws Exception {
        sample = LedgerTestDatabases.sample(shared.resolve("sample"));
        LedgerExportFixture fixture = new LedgerExportFixture(shared.resolve("e1"), sample);
        e1 = fixture.export();
        e1File = e1.file();
        e1Book = open(e1File);
        template = open(TEMPLATE);
    }

    @AfterAll
    static void close() throws Exception {
        e1Book.close();
        template.close();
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

    /** 這個測試的報表資料夾的成功 log 行數（@BeforeAll 匯出 E1 的那一行不算）。 */
    static int infoLines(CapturedOutput output, Path reports) {
        return (int) output.getAll().lines()
                .filter(line -> line.contains("INFO") && line.contains("Ledger export saved " + reports)).count();
    }

    // ---- AC-3 ----

    @Test
    @DisplayName("AC-3：檔名、路徑、底稿、revision；同一秒再匯出加 -2；報表資料夾的其他檔不變；每次成功一行 INFO")
    void fileAndResponse(CapturedOutput output) throws Exception {
        LedgerExporter.Result first = f.export();
        Map<String, Object> json = first.json();
        assertEquals(FILE_NAME, json.get("name"));
        assertEquals(f.reports.resolve(FILE_NAME).toAbsolutePath().toString(), json.get("file"));
        assertEquals(f.base.toAbsolutePath().normalize().toString(), json.get("base"));
        assertEquals(0L, json.get("revision"));
        assertEquals(List.of(FILE_NAME), files(f.reports));
        try (XSSFWorkbook workbook = open(first.file())) {
            assertEquals(8, workbook.getNumberOfSheets());
        }
        byte[] firstBytes = Files.readAllBytes(first.file());

        LedgerExporter.Result second = f.export();
        assertEquals("portfolio-now-export-20261204-090030-2.xlsx", second.file().getFileName().toString());
        assertArrayEquals(firstBytes, Files.readAllBytes(first.file()));

        Path page = Files.writeString(f.reports.resolve("portfolio-now.xlsx"), "fake workbook");
        Path briefing = Files.writeString(f.reports.resolve("daily-briefing.xlsx"), "fake briefing");
        FileTime past = FileTime.from(Instant.parse("2026-01-01T00:00:00Z"));
        Files.setLastModifiedTime(page, past);
        Files.setLastModifiedTime(briefing, past);
        f.export();
        assertEquals("fake workbook", Files.readString(page));
        assertEquals("fake briefing", Files.readString(briefing));
        assertEquals(past, Files.getLastModifiedTime(page));
        assertEquals(past, Files.getLastModifiedTime(briefing));
        assertEquals(Set.of("daily-briefing.xlsx", FILE_NAME, "portfolio-now-export-20261204-090030-2.xlsx",
                "portfolio-now-export-20261204-090030-3.xlsx", "portfolio-now.xlsx"), Set.copyOf(files(f.reports)));
        assertEquals(3, infoLines(output, f.reports), output.getAll());
        assertTrue(output.getAll().contains(first.file().toString()), output.getAll());
    }

    // ---- AC-4 ----

    /** AC-5 換成資料庫值的輸入格（手續費公式的結果和資料庫不同：資料庫是空白、公式是 0）。 */
    static final Set<String> REPLACED_FEES = Set.of("Transactions!I6", "Transactions!I10", "Transactions!I12",
            "Transactions!I13", "Transactions!I14", "Transactions!I15");

    /** 4.3 會寫入的輸入格（範例帳本）。 */
    static boolean input(String key) {
        String sheet = key.substring(0, key.indexOf('!'));
        String address = key.substring(key.indexOf('!') + 1);
        String col = address.replaceAll("\\d", "");
        int row = Integer.parseInt(address.replaceAll("\\D", ""));
        return switch (sheet) {
            case TX -> row >= 6 && row <= 18 && col.length() == 1 && col.charAt(0) <= 'M';
            case SETTINGS -> (row >= 6 && row <= 11 && "AB".contains(col))
                    || (row >= 14 && row <= 15 && List.of("A", "B", "D", "E", "F", "G", "J").contains(col));
            case DAILY -> row >= 6 && row <= 8 && List.of("A", "B", "C", "F").contains(col);
            case PERFORMANCE -> row >= 6 && row <= 29 && col.equals("B");
            default -> false;
        };
    }

    @Test
    @DisplayName("AC-4：E1 的版面和範本相同：工作表、結構、數字格式、公式文字、其他格的值")
    void layout() {
        assertEquals(List.of(), e1.extended());
        assertEquals(structure(template), structure(e1Book));
        Map<String, CellInfo> before = cells(template, name -> false);
        Map<String, CellInfo> after = cells(e1Book, name -> false);
        List<String> problems = new ArrayList<>();
        Set<String> lostFormulas = new LinkedHashSet<>();
        for (String key : LedgerExportFixture.union(before, after)) {
            CellInfo a = before.get(key);
            CellInfo b = after.get(key);
            String formatA = a == null ? "General" : a.format();
            String formatB = b == null ? "General" : b.format();
            if (!formatA.equals(formatB)) {
                problems.add(key + " 數字格式 " + formatA + " → " + formatB);
            }
            if (a != null && a.formula() != null) {
                if (b == null || b.formula() == null) {
                    lostFormulas.add(key);
                } else if (!a.formula().equals(b.formula())) {
                    problems.add(key + " 公式 " + a.formula() + " → " + b.formula());
                }
                continue;
            }
            if (b != null && b.formula() != null) {
                problems.add(key + " 多了公式 " + b.formula());
            }
            if (key.startsWith(LIVE + "!") || input(key)) {
                continue;
            }
            Object va = a == null ? null : a.value();
            Object vb = b == null ? null : b.value();
            String ta = a == null || va == null ? "BLANK" : a.type();
            String tb = b == null || vb == null ? "BLANK" : b.type();
            if (!Objects.equals(va, vb) || !ta.equals(tb)) {
                problems.add(key + " 值 " + va + " → " + vb);
            }
        }
        assertEquals(List.of(), problems);
        assertEquals(REPLACED_FEES, lostFormulas);
    }

    // ---- AC-5 ----

    @Test
    @DisplayName("AC-5：輸入資料：Transactions、一般設定、股票清單、Daily Assets、Performance 的期末總資產")
    void inputs() throws Exception {
        List<List<Object>> transactions = LedgerStore.read(f.db).rows().get(LedgerTable.TRANSACTIONS);
        assertEquals(13, transactions.size());
        String columns = "ABCDEFGHIJKLM";
        for (int i = 0; i < transactions.size(); i++) {
            int row = 6 + i;
            for (int k = 0; k < columns.length(); k++) {
                String address = columns.charAt(k) + "" + row;
                Object expected = transactions.get(i).get(k);
                if (expected instanceof LocalDate day) {
                    assertEquals(day, date(e1Book, TX, address), address);
                } else {
                    assertEquals(expected, value(e1Book, TX, address), address);
                }
            }
        }
        assertEquals(LocalDate.of(2026, 1, 2), date(e1Book, TX, "A6"));
        assertEquals("00123", value(e1Book, TX, "M7"));
        for (int row = 19; row <= 505; row++) {
            for (char c : columns.toCharArray()) {
                assertEquals(value(template, TX, c + "" + row), value(e1Book, TX, c + "" + row), c + "" + row);
            }
        }
        Map<Integer, Double> fees = Map.of(7, 1.0, 8, 0.6, 9, 0.78, 11, 0.21, 16, 0.05, 17, 0.06, 18, 0.231);
        fees.forEach((row, fee) -> {
            assertEquals("G" + row + "*F" + row + "*Settings!$B$11", formula(e1Book, TX, "I" + row));
            assertEquals(fee, value(e1Book, TX, "I" + row), "I" + row);
        });
        for (int row : List.of(6, 10, 12, 13, 14, 15)) {
            assertNull(formula(e1Book, TX, "I" + row));
            assertNull(value(e1Book, TX, "I" + row));
        }

        assertEquals("USD", value(e1Book, SETTINGS, "B6"));
        assertEquals("TWD", value(e1Book, SETTINGS, "B7"));
        assertEquals(31.0, value(e1Book, SETTINGS, "B8"));
        assertEquals(32.0, value(e1Book, SETTINGS, "B9"));
        assertEquals(LocalDate.of(2026, 1, 1), date(e1Book, SETTINGS, "B10"));
        assertEquals(0.001, value(e1Book, SETTINGS, "B11"));
        assertEquals("AAA", value(e1Book, SETTINGS, "A14"));
        assertEquals("BBB", value(e1Book, SETTINGS, "A15"));
        assertEquals(0.6, value(e1Book, SETTINGS, "F14"));
        assertEquals(0.4, value(e1Book, SETTINGS, "F15"));
        assertNull(value(e1Book, SETTINGS, "G14"));
        assertEquals(21.0, value(e1Book, SETTINGS, "G15"));
        for (int row = 16; row <= 63; row++) {
            for (String c : List.of("A", "B", "D", "E", "F", "G", "J")) {
                assertEquals(value(template, SETTINGS, c + row), value(e1Book, SETTINGS, c + row), c + row);
            }
        }

        assertEquals(LocalDate.of(2026, 2, 13), date(e1Book, DAILY, "A6"));
        assertEquals(10000.0, value(e1Book, DAILY, "B6"));
        assertEquals(LocalDate.of(2026, 2, 17), date(e1Book, DAILY, "A7"));
        assertEquals(9550.0, value(e1Book, DAILY, "B7"));
        assertEquals(-500.0, value(e1Book, DAILY, "F7"));
        assertEquals(LocalDate.of(2026, 2, 18), date(e1Book, DAILY, "A8"));
        assertEquals(9600.0, value(e1Book, DAILY, "B8"));
        assertEquals("加碼", value(e1Book, DAILY, "F8"));
        assertNull(value(e1Book, DAILY, "A9"));

        assertEquals(10200.0, value(e1Book, PERFORMANCE, "B6"));
        assertEquals(9800.0, value(e1Book, PERFORMANCE, "B7"));
        for (int row = 8; row <= 29; row++) {
            assertNull(value(e1Book, PERFORMANCE, "B" + row), "B" + row);
        }
    }

    // ---- AC-6 ----

    static int holdingRow(XSSFWorkbook workbook, String ticker) {
        for (int row = 6; row <= 200; row++) {
            if (ticker.equals(value(workbook, HOLDINGS, "A" + row))) {
                return row;
            }
        }
        return 0;
    }

    static double holding(XSSFWorkbook workbook, String ticker, String col) {
        int row = holdingRow(workbook, ticker);
        assertTrue(row > 0, "Holdings 沒有 " + ticker);
        return number(workbook, HOLDINGS, col + row);
    }

    @Test
    @DisplayName("AC-6：E1 的存檔結果：Transactions、Holdings、Dashboard、Cash Flow、Performance、Settings、LivePrices")
    void results() {
        assertEquals(100, number(e1Book, TX, "O8"), E);
        assertEquals(10.01, number(e1Book, TX, "P8"), E);
        assertEquals(10.677333333, number(e1Book, TX, "Q8"), E);
        assertEquals(138.56, number(e1Book, TX, "R9"), E);
        assertEquals(779.2, number(e1Book, TX, "S9"), E);
        assertEquals("", value(e1Book, TX, "O12"));
        assertEquals(20.559, number(e1Book, TX, "R18"), E);
        Object[][] expected = {
                {0, 0, 0, null, 0, 10000, 0}, {100, 0, 0, 10.01, 0, -1001, 100}, {50, 100, 10.01, 10.677333333, 0, -600.6, 150},
                {-60, 150, 10.677333333, 10.677333333, 138.56, 779.2, 90}, {0, 90, 10.677333333, 10.677333333, 0, 6.3, 90},
                {10.5, 0, 0, 20.02, 0, -210.21, 10.5}, {0, null, null, null, 0, -500, null}, {0, null, null, null, 0, -5, null},
                {0, null, null, null, 0, -3, null}, {0, null, null, null, 0, 1.5, null}, {10, 0, 0, 5.005, 0, -50.05, 10},
                {-10, 10, 5.005, 0, 9.89, 59.94, 0}, {-10.5, 10.5, 20.02, 0, 20.559, 230.769, 0}};
        for (int i = 0; i < expected.length; i++) {
            int row = 6 + i;
            for (int k = 0; k < 7; k++) {
                String address = "NOPQRST".charAt(k) + "" + row;
                Object want = expected[i][k];
                Object got = value(e1Book, TX, address);
                if (want == null) {
                    assertTrue(got == null || "".equals(got), address + " " + got);
                } else {
                    assertEquals(((Number) want).doubleValue(), (Double) got, E, address);
                }
            }
            Object check = value(e1Book, TX, "U" + row);
            assertTrue(check == null || "".equals(check), "U" + row);
        }
        // Q6 交易後均價（DEPOSIT）照範本公式
        assertNotNull(value(e1Book, TX, "Q6"));

        assertEquals(13, holding(e1Book, "AAA", "F"), E);
        assertEquals(1170, holding(e1Book, "AAA", "H"), E);
        assertEquals(209.04, holding(e1Book, "AAA", "I"), E);
        assertEquals(207.87, holding(e1Book, "AAA", "J"), E);
        assertEquals(37440, holding(e1Book, "AAA", "S"), E);
        assertEquals(21, holding(e1Book, "BBB", "F"), E);
        assertEquals(20.559, holding(e1Book, "BBB", "L"), E);

        assertEquals(1170, number(e1Book, DASHBOARD, "A5"), E);
        assertEquals(8707.849, number(e1Book, DASHBOARD, "D5"), E);
        assertEquals(9877.849, number(e1Book, DASHBOARD, "G5"), E);
        assertEquals(9500, number(e1Book, DASHBOARD, "J5"), E);
        assertEquals(377.849, number(e1Book, DASHBOARD, "M5"), E);
        assertEquals(0.039773579, number(e1Book, DASHBOARD, "J9"), E);
        assertEquals(209.04, number(e1Book, DASHBOARD, "A9"), E);
        assertEquals(159.119, number(e1Book, DASHBOARD, "D9"), E);
        assertEquals(6.3, number(e1Book, DASHBOARD, "G9"), E);
        assertEquals(316091.168, number(e1Book, DASHBOARD, "M9"), E);
        assertEquals(32, number(e1Book, SETTINGS, "F5"), E);

        double[][] cashFlow = {{10000, 0, 1601.6, 779.2, 0, 0, 9177.6, 10000}, {0, 500, 210.21, 0, 6.3, 8, -710.41, 9500},
                {0, 0, 50.05, 290.709, 0, 0, 240.659, 9500}};
        for (int i = 0; i < 3; i++) {
            assertEquals(LocalDate.of(2026, 1 + i, 1), date(e1Book, CASH_FLOW, "A" + (6 + i)));
            for (int k = 0; k < 8; k++) {
                assertEquals(cashFlow[i][k], number(e1Book, CASH_FLOW, "BCDEFGHI".charAt(k) + "" + (6 + i)), E);
            }
        }
        assertEquals(10000, number(e1Book, PERFORMANCE, "E6"), E);
        assertEquals(200, number(e1Book, PERFORMANCE, "F6"), E);
        assertEquals(0.02, number(e1Book, PERFORMANCE, "G6"), E);
        assertEquals(-500, number(e1Book, PERFORMANCE, "E7"), E);
        assertEquals(100, number(e1Book, PERFORMANCE, "F7"), E);
        assertEquals(0.010309278, number(e1Book, PERFORMANCE, "G7"), E);
        assertEquals("", value(e1Book, PERFORMANCE, "F8"));
        assertEquals(0, number(e1Book, PERFORMANCE, "G8"), E);

        assertEquals(13, number(e1Book, SETTINGS, "H14"), E);
        assertEquals(13, number(e1Book, SETTINGS, "I14"), E);
        assertEquals(20, number(e1Book, SETTINGS, "H15"), E);
        assertEquals(21, number(e1Book, SETTINGS, "I15"), E);

        assertEquals(List.of("Ticker", "CurrentPrice", "UpdatedAt"), row(e1Book, LIVE, 1));
        assertEquals(List.of("AAA", 13.0, LedgerTestDatabases.PRICE_TIME), row(e1Book, LIVE, 2));
        assertEquals(List.of("BBB", 20.0, LedgerTestDatabases.PRICE_TIME), row(e1Book, LIVE, 3));
        for (int r = 4; r <= 120; r++) {
            assertEquals(java.util.Arrays.asList(null, null, null), row(e1Book, LIVE, r), "LivePrices 第 " + r + " 列");
        }

        // Daily Assets：範本公式算出來的值（不是網頁的算法，Q2）
        assertNull(formula(e1Book, DAILY, "D6"));
        assertNull(value(e1Book, DAILY, "D6"));
        assertEquals(-950, number(e1Book, DAILY, "D7"), E);
        assertEquals(-0.095, number(e1Book, DAILY, "E7"), E);
        assertEquals("#VALUE!", value(e1Book, DAILY, "D8"));
        assertEquals("", value(e1Book, DAILY, "E8"));

        // 每一個公式格都有存檔結果
        List<String> missing = new ArrayList<>();
        for (int s = 0; s < e1Book.getNumberOfSheets(); s++) {
            for (Row row : e1Book.getSheetAt(s)) {
                for (Cell cell : row) {
                    XSSFCell x = (XSSFCell) cell;
                    if (x.getCTCell().isSetF() && !x.getCTCell().isSetV()
                            && !(x.getCTCell().isSetT() && x.getCTCell().getT().toString().equals("inlineStr"))) {
                        missing.add(e1Book.getSheetName(s) + "!" + x.getReference());
                    }
                }
            }
        }
        assertEquals(List.of(), missing);
    }

    static List<Object> row(XSSFWorkbook workbook, String sheet, int row) {
        List<Object> values = new ArrayList<>();
        for (String c : List.of("A", "B", "C")) {
            values.add(value(workbook, sheet, c + row));
        }
        return values;
    }

    // ---- AC-7 ----

    static LedgerCheckResult check(Path file, Path db) throws Exception {
        try (LedgerWorkbook workbook = LedgerWorkbookReader.read(Files.readAllBytes(file))) {
            return LedgerChecker.check(workbook, LedgerStore.read(db).rows());
        }
    }

    static int count(LedgerCheckResult result, String kind, LedgerCheckResult.Outcome outcome) {
        return result.tallies().stream().filter(t -> t.kind().equals(kind)).mapToInt(t -> t.count(outcome)).sum();
    }

    /** 計算結果的不一致只有「這格沒有公式」，回傳格數。 */
    static int onlyNoFormula(LedgerCheckResult result) {
        assertEquals(0, count(result, LedgerCheckResult.INPUT, LedgerCheckResult.Outcome.MISMATCHED));
        List<LedgerCheckResult.Difference> computed = result.differences().stream()
                .filter(d -> d.outcome() == LedgerCheckResult.Outcome.MISMATCHED).toList();
        for (LedgerCheckResult.Difference d : computed) {
            assertEquals(LedgerChecker.NO_FORMULA, d.note(), d.toString());
        }
        return computed.size();
    }

    @Test
    @DisplayName("AC-7：E1 跑 LedgerChecker：輸入資料不一致 0、無法比對 0、計算結果只有「這格沒有公式」；拿掉 AAA 的配置差異公式多一格")
    void checked() throws Exception {
        LedgerCheckResult result = check(e1File, f.db);
        int noFormula = onlyNoFormula(result);
        assertEquals(0, noFormula);
        assertEquals(0, result.count(LedgerCheckResult.Outcome.UNCOMPARABLE));
        assertEquals(noFormula, e1.differences().size());
        assertEquals(0, ((Map<?, ?>) e1.json().get("differences")).get("count"));

        f.changeBase(workbook -> {
            XSSFCell q7 = workbook.getSheet(HOLDINGS).getRow(6).getCell(16);
            q7.removeFormula();
            q7.setBlank();
        });
        LedgerExporter.Result result2 = f.export();
        assertEquals(1, result2.differences().size());
        LedgerCheckResult.Difference d = result2.differences().get(0);
        assertEquals(HOLDINGS, d.sheet());
        assertEquals("Q7", d.cell());
        assertEquals(0.4, (Double) d.computed(), E);
        assertEquals(LedgerChecker.NO_FORMULA, d.note());
        @SuppressWarnings("unchecked")
        Map<String, Object> json = (Map<String, Object>) result2.json().get("differences");
        assertEquals(1, json.get("count"));
        @SuppressWarnings("unchecked")
        Map<String, Object> item = ((List<Map<String, Object>>) json.get("items")).get(0);
        assertEquals("AAA", item.get("item"));
        assertEquals("配置差異", item.get("column"));
        assertNull(item.get("xlsx"));
        assertEquals(0.4, (Double) item.get("web"), E);
        assertEquals(LedgerChecker.NO_FORMULA, item.get("note"));
    }

    // ---- AC-8、AC-9 ----

    /** 用階段 1 的匯入工具把 file 匯入新的資料庫。 */
    static Path importInto(Path file, Path db, boolean prices) throws Exception {
        new LedgerImporter(file.toString(), db.toString(), false, db.getParent().resolve("import-reports"), CLOCK).run();
        if (prices) {
            LedgerTestDatabases.execute(db, "INSERT INTO prices VALUES ('AAA', 13, '" + LedgerTestDatabases.PRICE_TIME
                    + "'), ('BBB', 20, '" + LedgerTestDatabases.PRICE_TIME + "')");
        }
        return db;
    }

    static LedgerExporter.Result exportWith(Path db, Path base, Path reports) throws Exception {
        LedgerApi api = new LedgerApi(new LedgerDatabase(db.toString()), db.resolveSibling("none.xlsx").toString(),
                CLOCK);
        return new LedgerExporter(api, base.toString(), reports.toString(), CLOCK).export();
    }

    @Test
    @DisplayName("AC-8：E1 匯入 DB2 再用 E1 當底稿匯出：E2 和 E1 每一格相同")
    void roundTrip() throws Exception {
        Path db2 = importInto(e1File, dir.resolve("db2/portfolio-ledger.db"), true);
        assertEquals(LedgerStore.read(f.db).rows(), LedgerStore.read(db2).rows());
        Path base = Files.copy(e1File, dir.resolve("e1.xlsx"));
        LedgerExporter.Result e2 = exportWith(db2, base, dir.resolve("reports2"));
        assertEquals(List.of(), e2.extended());
        try (XSSFWorkbook book = open(e2.file())) {
            LedgerExportFixture.assertSameCells(e1Book, book);
            assertEquals(structure(e1Book), structure(book));
        }
    }

    @Test
    @DisplayName("AC-9：範本匯入 DB0 再用範本當底稿匯出：和範本逐格相同（LivePrices、用到 TODAY() 的格子除外）")
    void templateItself() throws Exception {
        Path db0 = importInto(TEMPLATE, dir.resolve("db0/portfolio-ledger.db"), false);
        LedgerExporter.Result result = exportWith(db0, f.base, f.reports);
        Set<String> today = Set.of("Dashboard!N3");
        try (XSSFWorkbook book = open(result.file())) {
            Map<String, CellInfo> before = cells(template, LIVE::equals);
            Map<String, CellInfo> after = cells(book, LIVE::equals);
            List<String> different = new ArrayList<>();
            int compared = 0;
            for (String key : LedgerExportFixture.union(before, after)) {
                if (today.contains(key)) {
                    continue;
                }
                compared++;
                CellInfo a = before.get(key);
                CellInfo b = after.get(key);
                if (!Objects.equals(a == null ? null : a.formula(), b == null ? null : b.formula())) {
                    different.add(key + " 公式");
                    continue;
                }
                Object va = a == null ? null : a.value();
                Object vb = b == null ? null : b.value();
                if (va instanceof Double x && vb instanceof Double y) {
                    if (Math.abs(x - y) > Math.max(1e-6, Math.abs(x) * 1e-9)) {
                        different.add(key + " " + x + " → " + y);
                    }
                } else if (!Objects.equals(va, vb)) {
                    different.add(key + " " + va + " → " + vb);
                }
            }
            assertEquals(List.of(), different);
            assertTrue(compared > 0);
            System.out.println("AC-9 compared cells " + compared);
        }
    }

    // ---- AC-10 ----

    @Test
    @DisplayName("AC-10a：新增交易：新的列的手續費是固定值，後面的列跟著重算")
    void addedTransaction() throws Exception {
        f.edit("transactions", "add", null, "{\"date\":\"2026-01-12\",\"type\":\"buy\",\"ticker\":\" aaa\","
                + "\"shares\":10,\"price\":11,\"fee\":0.011}");
        try (XSSFWorkbook book = open(f.export().file())) {
            assertNotNull(value(book, TX, "A19"));
            assertNull(value(book, TX, "A20"));
            assertEquals("BUY", value(book, TX, "C9"));
            assertEquals("AAA", value(book, TX, "D9"));
            assertEquals(0.011, value(book, TX, "I9"));
            assertNull(formula(book, TX, "I9"));
            assertEquals("SELL", value(book, TX, "C10"));
            assertEquals(160, number(book, TX, "O10"), E);
            assertEquals(10.69756875, number(book, TX, "P10"), E);
            assertEquals(137.345875, number(book, TX, "R10"), E);
            assertEquals(100, number(book, TX, "T10"), E);
            assertEquals(100, holding(book, "AAA", "D"), E);
            assertEquals(8597.838, number(book, DASHBOARD, "D5"), E);
        }
    }

    @Test
    @DisplayName("AC-10b：手續費率改 0.002：手續費公式的結果和資料庫不同，換成固定值")
    void feeRate() throws Exception {
        int seq = ((Number) LedgerTestDatabases.query(f.db,
                "SELECT seq FROM settings WHERE label LIKE '手續費率%'")).intValue();
        f.edit("settings", "update", seq, "{\"value\":0.002}");
        try (XSSFWorkbook book = open(f.export().file())) {
            assertEquals(0.002, value(book, SETTINGS, "B11"));
            Map<Integer, Double> fees = Map.of(7, 1.0, 8, 0.6, 9, 0.78, 11, 0.21, 16, 0.05, 17, 0.06, 18, 0.231);
            fees.forEach((row, fee) -> {
                assertNull(formula(book, TX, "I" + row), "I" + row);
                assertEquals(fee, value(book, TX, "I" + row), "I" + row);
            });
            assertEquals(206.70, holding(book, "AAA", "J"), E);
        }
    }

    @Test
    @DisplayName("AC-10c：股票清單新增 CCC：Settings 第 16 列、Holdings 有 CCC、LivePrices 第 4 列")
    void addedStock() throws Exception {
        f.edit("stocks", "add", null, "{\"ticker\":\"ccc\"}");
        f.addPrice("CCC", 5, LedgerTestDatabases.PRICE_TIME);
        try (XSSFWorkbook book = open(f.export().file())) {
            assertEquals("CCC", value(book, SETTINGS, "A16"));
            assertEquals(0, holding(book, "CCC", "D"), E);
            assertEquals(9.89, holding(book, "CCC", "L"), E);
            assertEquals(169.009, number(book, DASHBOARD, "D9"), E);
            assertEquals("CCC", value(book, LIVE, "A4"));
        }
    }

    @Test
    @DisplayName("AC-10d：刪除 BBB：Settings 第 15 列空白、Holdings 沒有 BBB")
    void deletedStock() throws Exception {
        f.edit("stocks", "delete", 2, null);
        try (XSSFWorkbook book = open(f.export().file())) {
            for (String c : List.of("A", "B", "D", "E", "F", "G", "J")) {
                assertNull(value(book, SETTINGS, c + 15), c + 15);
            }
            assertEquals(0, holdingRow(book, "BBB"));
            assertEquals(138.56, number(book, DASHBOARD, "D9"), E);
        }
    }

    @Test
    @DisplayName("AC-10e：新增每日總資產與期末總資產")
    void addedAssets() throws Exception {
        f.edit("dailyAssets", "add", null, "{\"date\":\"2026-02-19\",\"totalUsd\":9650}");
        f.edit("monthlyAssets", "add", null, "{\"month\":\"2026-03\",\"totalUsd\":9900}");
        try (XSSFWorkbook book = open(f.export().file())) {
            assertEquals(LocalDate.of(2026, 2, 19), date(book, DAILY, "A9"));
            assertEquals(9650.0, value(book, DAILY, "B9"));
            assertNull(value(book, DAILY, "A10"));
            assertEquals(9900.0, value(book, PERFORMANCE, "B8"));
            assertEquals(100, number(book, PERFORMANCE, "F8"), E);
            assertEquals(0.010204082, number(book, PERFORMANCE, "G8"), E);
        }
    }

    @Test
    @DisplayName("AC-10f：用 E1 當底稿、刪除 SELL AAA：E1 最後一列的輸入欄清空，計算欄仍是公式")
    void deletedTransactionOnE1() throws Exception {
        f.edit("transactions", "delete", 4, null);
        Path base = Files.copy(e1File, dir.resolve("e1.xlsx"));
        LedgerExporter.Result result = f.export(base);
        try (XSSFWorkbook book = open(result.file())) {
            List<List<Object>> transactions = LedgerStore.read(f.db).rows().get(LedgerTable.TRANSACTIONS);
            assertEquals(12, transactions.size());
            for (int i = 0; i < 12; i++) {
                int row = 6 + i;
                for (int k = 0; k < 13; k++) {
                    String address = "ABCDEFGHIJKLM".charAt(k) + "" + row;
                    Object expected = transactions.get(i).get(k);
                    if (expected instanceof LocalDate day) {
                        assertEquals(day, date(book, TX, address), address);
                    } else {
                        assertEquals(expected, value(book, TX, address), address);
                    }
                }
            }
            // E1 的手續費公式：結果和新的資料相同的保留（第 8、16、17 列），不同的換成值（第 9、11 列是空白）
            for (int row : List.of(7, 8, 16, 17)) {
                assertEquals("G" + row + "*F" + row + "*Settings!$B$11", formula(book, TX, "I" + row));
            }
            assertEquals(0.231, value(book, TX, "I17"));
            for (int row : List.of(9, 11, 18)) {
                assertNull(formula(book, TX, "I" + row), "I" + row);
            }
            assertNull(value(book, TX, "I9"));
            assertEquals(0.21, value(book, TX, "I10"));
            for (char c : "ABCDEFGHIJKLM".toCharArray()) {
                assertNull(value(book, TX, c + "18"), c + "18");
            }
            for (char c : "NOPQRSTU".toCharArray()) {
                assertNotNull(formula(book, TX, c + "18"), c + "18");
            }
            assertEquals(150, holding(book, "AAA", "D"), E);
            assertEquals(20.559, number(book, DASHBOARD, "D9"), E);
        }
        assertEquals(0, onlyNoFormula(check(result.file(), f.db)));
    }

    @Test
    @DisplayName("AC-10g：一般設定依標籤：刪除的列清空、新增的放進清出來的列；範本沒有空列時提醒「沒有位置」")
    void settingsByLabel() throws Exception {
        f.edit("settings", "delete", 1, null);
        try (XSSFWorkbook book = open(f.export().file())) {
            assertNull(value(book, SETTINGS, "A6"));
            assertNull(value(book, SETTINGS, "B6"));
            assertEquals("換算幣別", value(book, SETTINGS, "A7"));
        }
        f.edit("settings", "add", null, "{\"label\":\"自訂\",\"value\":\"abc\"}");
        try (XSSFWorkbook book = open(f.export().file())) {
            assertEquals("自訂", value(book, SETTINGS, "A6"));
            assertEquals("abc", value(book, SETTINGS, "B6"));
        }
    }

    @Test
    @DisplayName("AC-10g：只新增「自訂」：範本沒有空列 → warnings；底稿副本有空列 → 放進第一個空列")
    void settingWithoutPlace() throws Exception {
        f.edit("settings", "add", null, "{\"label\":\"自訂\",\"value\":\"abc\"}");
        LedgerExporter.Result result = f.export();
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("自訂") && w.contains("沒有位置")),
                result.warnings().toString());
        // 底稿副本把第 12 列（股票清單的標題）清空，設定區多一個空列
        f.changeBase(workbook -> {
            XSSFSheet sheet = workbook.getSheet(SETTINGS);
            for (int i = sheet.getNumMergedRegions() - 1; i >= 0; i--) {
                if (sheet.getMergedRegion(i).getFirstRow() == 11) {
                    sheet.removeMergedRegion(i);
                }
            }
            sheet.getRow(11).getCell(0).setBlank();
        });
        LedgerExporter.Result placed = f.export();
        assertFalse(placed.warnings().stream().anyMatch(w -> w.contains("沒有位置")), placed.warnings().toString());
        try (XSSFWorkbook book = open(placed.file())) {
            assertEquals("自訂", value(book, SETTINGS, "A12"));
            assertEquals("abc", value(book, SETTINGS, "B12"));
        }
    }

    @Test
    @DisplayName("AC-10h：績效起始月份之前的期末總資產：沒有匯出，warnings 列出月份")
    void monthBeforeStart() throws Exception {
        f.addMonthly("2025-12", 9000);
        LedgerExporter.Result result = f.export();
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("2025-12")), result.warnings().toString());
        assertEquals(List.of(), result.extended());
        try (XSSFWorkbook book = open(result.file())) {
            for (int row = 8; row <= 29; row++) {
                assertNull(value(book, PERFORMANCE, "B" + row));
            }
        }
    }

    // ---- AC-11 ----

    @Test
    @DisplayName("AC-11：現價：沒有現價的股票、改價格、不在清單的股票排在後面、更新時間空白")
    void prices() throws Exception {
        f.sql("DELETE FROM prices WHERE ticker = 'AAA'");
        LedgerExporter.Result missing = f.export();
        assertTrue(missing.warnings().stream().anyMatch(w -> w.contains("沒有現價") && w.contains("AAA（持有中）")),
                missing.warnings().toString());
        assertEquals(0, missing.differences().size());
        try (XSSFWorkbook book = open(missing.file())) {
            assertEquals(List.of("BBB", 20.0, LedgerTestDatabases.PRICE_TIME), row(book, LIVE, 2));
            assertEquals(java.util.Arrays.asList(null, null, null), row(book, LIVE, 3));
            assertEquals("", value(book, SETTINGS, "H14"));
        }

        f.addPrice("AAA", 14, LedgerTestDatabases.PRICE_TIME);
        f.addPrice("ZZZ", 1, LedgerTestDatabases.PRICE_TIME);
        f.addPrice("CCC", 2, null);
        f.sql("UPDATE prices SET updated_at = NULL WHERE ticker = 'BBB'");
        try (XSSFWorkbook book = open(f.export().file())) {
            assertEquals(14, holding(book, "AAA", "F"), E);
            assertEquals(1260, holding(book, "AAA", "H"), E);
            assertEquals(1260, number(book, DASHBOARD, "A5"), E);
            assertEquals(9967.849, number(book, DASHBOARD, "G5"), E);
            assertEquals(318971.168, number(book, DASHBOARD, "M9"), E);
            assertEquals(List.of("AAA", 14.0, LedgerTestDatabases.PRICE_TIME), row(book, LIVE, 2));
            assertEquals(java.util.Arrays.asList("BBB", 20.0, null), row(book, LIVE, 3));
            assertEquals(java.util.Arrays.asList("CCC", 2.0, null), row(book, LIVE, 4));
            assertEquals(List.of("ZZZ", 1.0, LedgerTestDatabases.PRICE_TIME), row(book, LIVE, 5));
        }
    }

    // ---- AC-12 ----

    @Test
    @DisplayName("AC-12：自我核對不一致 → 409，訊息含位址與「用 Calc 開啟底稿並存檔」；log 只有原因類別")
    void selfCheckMismatch(CapturedOutput output) throws Exception {
        f.changeBase(workbook -> workbook.getSheet(DASHBOARD).getRow(4).getCell(6).setCellValue(123));
        LedgerExportException e = f.fails(409);
        assertTrue(e.getMessage().contains("Dashboard!G5"), e.getMessage());
        assertTrue(e.getMessage().contains("用 Calc 開啟底稿並存檔"), e.getMessage());
        assertTrue(output.getAll().contains("Ledger export rejected (self-check mismatch): Dashboard!G5"),
                output.getAll());
    }

    @Test
    @DisplayName("AC-12：不支援的公式、循環參照、缺表頭、太多格 → 409")
    void unusableBase(CapturedOutput output) throws Exception {
        f.changeBase(workbook -> workbook.createSheet("隨手記").createRow(0).createCell(0)
                .setCellFormula("INDIRECT(\"B1\")"));
        LedgerExportException e = f.fails(409);
        assertTrue(e.getMessage().contains("隨手記!A1") && e.getMessage().contains("不支援"), e.getMessage());
        assertFalse(output.getAll().contains("INDIRECT"));

        f.changeBase(workbook -> {
            XSSFSheet sheet = workbook.getSheet("隨手記");
            sheet.getRow(0).getCell(0).setCellFormula("B1+1");
            sheet.getRow(0).createCell(1).setCellFormula("A1+1");
        });
        e = f.fails(409);
        assertTrue(e.getMessage().contains("（循環參照）"), e.getMessage());
        assertTrue(output.getAll().contains("Ledger export rejected (circular reference)"), output.getAll());

        f.changeBase(workbook -> {
            workbook.removeSheetAt(workbook.getSheetIndex("隨手記"));
            workbook.getSheet(TX).getRow(4).getCell(2).setCellValue("種類");
        });
        e = f.fails(409);
        assertTrue(e.getMessage().contains("Transactions") && e.getMessage().contains("類型"), e.getMessage());

        f.changeBase(workbook -> {
            workbook.getSheet(TX).getRow(4).getCell(2).setCellValue("類型");
            XSSFSheet sheet = workbook.createSheet("隨手記");
            for (int i = 0; i < 25; i++) {
                sheet.createRow(i).createCell(0).setCellFormula("INDIRECT(\"B1\")");
            }
        });
        e = f.fails(409);
        assertTrue(e.getMessage().contains("隨手記!A20") && !e.getMessage().contains("隨手記!A21"), e.getMessage());
        assertTrue(e.getMessage().contains("等 5 格"), e.getMessage());
    }

    // ---- AC-15 ----

    @Test
    @DisplayName("AC-15：成功與失敗（409、503）之後，資料庫（含 meta）、備份資料夾、底稿都不變")
    void unchanged() throws Exception {
        f.edit("stocks", "add", null, "{\"ticker\":\"CCC\"}");
        LedgerExportFixture.State before = f.state(f.base);
        f.export();
        before.assertUnchanged(f.state(f.base));

        LedgerExportFixture other = new LedgerExportFixture(dir.resolve("other"), sample);
        Files.createDirectories(other.reports.getParent());
        Files.writeString(other.reports, "not a folder");
        LedgerExportFixture.State failed = other.state(other.base);
        LedgerExportException e = org.junit.jupiter.api.Assertions.assertThrows(LedgerExportException.class,
                other::export);
        assertEquals(503, e.status());
        failed.assertUnchanged(other.state(other.base));
        assertEquals("not a folder", Files.readString(other.reports));
        assertEquals(List.of("portfolio-now.xlsx"), files(other.base.getParent()));

        f.changeBase(workbook -> workbook.getSheet(DASHBOARD).getRow(4).getCell(6).setCellValue(123));
        f.fails(409);
    }
}
