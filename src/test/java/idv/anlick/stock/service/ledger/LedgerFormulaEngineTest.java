package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerFormulaEngine.XlError;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTCellFormula;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellFormulaType;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 公式計算器（規格階段 3 AC-17）：和網頁離線檢視的計算器相同的規則。資料都是虛構的。 */
class LedgerFormulaEngineTest {

    /** 台北 2026-12-04 09:00:30。 */
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-04T01:00:30Z"), ZoneOffset.UTC);
    private static final String S = "S";

    /** 在空的工作表 S 算一個公式（放在 Z100）。 */
    private static Object eval(String formula) {
        return eval(new LedgerFormulaEngine(false, CLOCK), formula);
    }

    private static Object eval(LedgerFormulaEngine engine, String formula) {
        engine.formula(S, 100, 26, formula, false, null, false);
        engine.recalc();
        assertEquals(List.of(), engine.problems(), formula);
        return engine.get(S, 100, 26);
    }

    private static Object evalArray(LedgerFormulaEngine engine, String formula) {
        engine.formula(S, 100, 26, formula, true, null, false);
        engine.recalc();
        assertEquals(List.of(), engine.problems(), formula);
        return engine.get(S, 100, 26);
    }

    private static String unsupported(LedgerFormulaEngine engine, String formula) {
        engine.formula(S, 100, 26, formula, false, null, false);
        engine.recalc();
        assertEquals(1, engine.problems().size(), formula);
        assertEquals("S!Z100", engine.problems().get(0).address());
        return engine.problems().get(0).reason();
    }

    /** A1:A5 是類型、B1:B5 是金額、C1:C5 是日期序號。 */
    private static LedgerFormulaEngine ledger() {
        LedgerFormulaEngine engine = new LedgerFormulaEngine(false, CLOCK);
        Object[][] rows = {
                {"BUY", 10.0, 46023.0}, {"SELL", 20.0, 46024.0}, {"AAA", 30.0, 46022.0},
                {"DEPOSIT", 40.0, 46030.0}, {"WITHDRAW", 50.0, 46040.0}};
        for (int r = 0; r < rows.length; r++) {
            for (int c = 0; c < 3; c++) {
                engine.value(S, r + 1, c + 1, rows[r][c]);
            }
        }
        return engine;
    }

    @Test
    void operators() {
        assertEquals(4.0, eval("-2^2"));
        assertEquals(14.0, eval("2+3*4"));
        assertEquals(0.1, eval("10%"));
        assertEquals("a1.5", eval("\"a\"&1.5"));
        assertEquals("x0.3", eval("\"x\"&(0.1+0.2)"), "& 取 15 位有效數字");
        assertEquals(8.0, eval("2^3"));
        assertEquals(-1.0, eval("+-1"));
        assertEquals(3.0, eval("(1+2)"));
    }

    @Test
    void floatingPoint() {
        assertEquals(0.0, eval("0.1+0.2-0.3"));
        Object sum = eval("SUM(0.1,0.2,-0.3)");
        assertNotEquals(0.0, sum, "SUM 不做歸零，和網頁相同");
        assertTrue(Math.abs((Double) sum) < 1e-15);
    }

    @Test
    void comparisons() {
        assertEquals(true, eval("\"ABC\"=\"abc\""));
        assertEquals(true, eval("Y1=0"), "空白 = 0");
        assertEquals(true, eval("Y1=\"\""), "空白 = 空字串");
        assertEquals(true, eval("1<\"a\""), "數字 < 文字");
        assertEquals(true, eval("\"z\"<TRUE"), "文字 < 邏輯值");
        assertEquals(false, eval("\"b\"<\"A\""));
        assertEquals(true, eval("1<>2"));
        assertEquals(true, eval("(0.1+0.2)=0.3"), "浮點相等");
    }

    @Test
    void errors() {
        assertEquals(new XlError("#DIV/0!"), eval("1/0"));
        assertEquals("x", eval("IFERROR(1/0,\"x\")"));
        LedgerFormulaEngine engine = ledger();
        engine.formula(S, 6, 2, "1/0", false, null, false);
        assertEquals(new XlError("#DIV/0!"), eval(engine, "SUM(B1:B6)"));
        assertEquals(new XlError("#VALUE!"), eval("\"abc\"+1"));
        assertEquals(new XlError("#N/A"), eval("#N/A"));
        assertEquals(2.0, eval("\"1\"+1"), "數字的文字可以運算");
    }

    @Test
    void blankAndText() {
        assertEquals(0.0, eval("Y1"), "公式的結果是空白參照時是 0");
        LedgerFormulaEngine engine = ledger();
        engine.value(S, 7, 2, "12");
        assertEquals(150.0, eval(engine, "SUM(B1:B7)"), "範圍裡只算數字");
        LedgerFormulaEngine single = ledger();
        single.value(S, 7, 2, "12");
        assertEquals(0.0, eval(single, "SUM(B7)"), "單格參照和範圍一樣只算數字（Calc）");
        assertEquals(12.0, eval("SUM(\"12\")"), "直接寫在參數裡的文字才轉型");
        assertEquals(0.0, eval("MIN(Y1:Y3)"));
        assertEquals(new XlError("#DIV/0!"), eval("AVERAGE(Y1:Y3)"));
        assertEquals(20.0, eval(ledger(), "AVERAGE(B1:B3)"));
        assertEquals(50.0, eval(ledger(), "MAX(B1:B5)"));
        assertEquals(3.0, eval("ABS(-3)"));
        assertEquals(true, eval("AND(1,TRUE)"));
        assertEquals(false, eval("OR(0,FALSE)"));
        assertEquals(false, eval("NOT(1)"));
        assertEquals(false, eval("IF(0,1)"));
    }

    @Test
    void sumifs() {
        LedgerFormulaEngine engine = ledger();
        assertEquals(10.0, eval(engine, "SUMIFS(B1:B5,A1:A5,\"BUY\")"));
        assertEquals(10.0, eval(ledger(), "SUMIFS(B1:B5,A1:A5,\"buy\")"), "不分大小寫");
        assertEquals(120.0, eval(ledger(), "SUMIFS(B1:B5,C1:C5,\">=46023\")"));
        assertEquals(130.0, eval(ledger(), "SUMIFS(B1:B5,A1:A5,\"<>SELL\")"));
        assertEquals(30.0, eval(ledger(), "SUMIFS(B1:B5,A1:A5,\"A*\")"));
        assertEquals(10.0, eval(ledger(), "SUMIFS(B1:B5,A1:A5,\"B?Y\")"));
        LedgerFormulaEngine blank = ledger();
        blank.value(S, 3, 1, null);
        assertEquals(30.0, eval(blank, "SUMIFS(B1:B5,A1:A5,\"\")"), "空字串的條件找空白");
        assertEquals(10.0, eval(ledger(), "SUMIFS(B1:B5,C1:C5,\">=46023\",C1:C5,\"<46024\")"), "多組條件");
        assertEquals(0.0, eval(ledger(), "SUMIFS(B1:B5,C1:C5,\">=46023\",A1:A5,\"AAA\")"));
        assertEquals(90.0, eval(ledger(), "SUM(SUMIFS(B1:B5,A1:A5,{\"DEPOSIT\",\"WITHDRAW\"}))"));
        assertEquals(-90.0, evalArray(ledger(), "-SUM(SUMIFS(B1:B5,A1:A5,{\"DEPOSIT\",\"WITHDRAW\"}))"));
        assertEquals(40.0, evalArray(ledger(), "SUMIFS(B1:B5,A1:A5,{\"DEPOSIT\",\"WITHDRAW\"})"),
                "陣列條件回陣列，陣列公式取第一個");
        assertEquals("結果是陣列", unsupported(ledger(), "SUMIFS(B1:B5,A1:A5,{\"DEPOSIT\",\"WITHDRAW\"})"));
        assertEquals(20.0, eval(ledger(), "SUMIFS(B1:B5,B1:B5,20)"), "數字條件只比數字");
    }

    @Test
    void lookups() {
        assertEquals(30.0, eval(ledger(), "LOOKUP(2,1/(A1:A5=\"AAA\"),B1:B5)"));
        LedgerFormulaEngine twice = ledger();
        twice.value(S, 5, 1, "AAA");
        assertEquals(50.0, eval(twice, "LOOKUP(2,1/(A1:A5=\"AAA\"),B1:B5)"), "最後一個符合的值");
        assertEquals(new XlError("#N/A"), eval(ledger(), "LOOKUP(2,1/(A1:A5=\"ZZZ\"),B1:B5)"));
        assertEquals(20.0, eval(ledger(), "VLOOKUP(\"sell\",A1:C5,2,0)"));
        assertEquals(20.0, eval(ledger(), "VLOOKUP(\"SELL\",A1:C5,2,FALSE)"));
        assertEquals(new XlError("#N/A"), eval(ledger(), "VLOOKUP(\"ZZZ\",A1:C5,2,0)"));
        assertEquals(new XlError("#REF!"), eval(ledger(), "VLOOKUP(\"SELL\",A1:C5,4,0)"));
        LedgerFormulaEngine sorted = new LedgerFormulaEngine(false, CLOCK);
        for (int r = 1; r <= 3; r++) {
            sorted.value(S, r, 1, r * 10.0);
            sorted.value(S, r, 2, "R" + r);
        }
        assertEquals("R2", eval(sorted, "VLOOKUP(25,A1:B3,2)"), "近似：小於等於的最後一列");
        assertEquals(new XlError("#N/A"), eval(sorted, "VLOOKUP(5,A1:B3,2,TRUE)"));
    }

    @Test
    void dates() {
        double jan31 = LedgerFormulaEngine.serial(LocalDate.of(2026, 1, 31), false);
        assertEquals(LedgerFormulaEngine.serial(LocalDate.of(2026, 2, 28), false), eval("EDATE(" + jan31 + ",1)"));
        assertEquals(LedgerFormulaEngine.serial(LocalDate.of(2026, 2, 28), false), eval("EOMONTH(" + jan31 + ",1)"));
        assertEquals(LedgerFormulaEngine.serial(LocalDate.of(2025, 12, 31), false), eval("EOMONTH(46023,-1)"));
        assertEquals(46023.0, eval("EOMONTH(46023,-1)+1"), "46023 是 2026-01-01");
        assertEquals(LedgerFormulaEngine.serial(LocalDate.of(2026, 12, 4), false), eval("TODAY()"),
                "Clock 的台北日期");
        Clock lateUtc = Clock.fixed(Instant.parse("2026-12-04T16:30:00Z"), ZoneOffset.UTC);
        assertEquals(LedgerFormulaEngine.serial(LocalDate.of(2026, 12, 5), false),
                eval(new LedgerFormulaEngine(false, lateUtc), "TODAY()"), "UTC 還是 12/4，台北已經是 12/5");
        LedgerFormulaEngine mac = new LedgerFormulaEngine(true, CLOCK);
        assertEquals(LedgerFormulaEngine.serial(LocalDate.of(2026, 12, 4), true), eval(mac, "TODAY()"),
                "1904 日期系統");
        assertEquals(46023.0 - 1462, LedgerFormulaEngine.serial(LocalDate.of(2026, 1, 1), true));
    }

    @Test
    void text() {
        assertEquals("2026-01", eval("TEXT(46023,\"yyyy-mm\")"));
        assertEquals("12.3%", eval("TEXT(0.1234,\"0.0%\")"));
        assertEquals("1,234.50", eval("TEXT(1234.5,\"#,##0.00\")"));
        assertEquals("2026/1/2", eval("TEXT(46024,\"yyyy/m/d\")"));
        assertEquals("(5)", eval("TEXT(-5,\"0;(0)\")"));
        assertEquals("1.01", eval("TEXT(1.005,\"0.00\")"), "以最短的十進位表示四捨五入（同 toLocaleString）");
        assertEquals("0.3333333333", eval("TEXT(1/3,\"General\")"));
    }

    @Test
    void round() {
        assertEquals(-3.0, eval("ROUND(-2.5,0)"));
        assertEquals(3.0, eval("ROUND(2.5,0)"));
        assertEquals(2.35, eval("ROUND(2.345,2)"));
        assertEquals(-2.35, eval("ROUND(-2.345,2)"));
        assertEquals(1200.0, eval("ROUND(1234.5,-2)"));
        assertEquals(1.0, eval("ROUND(0.5)"));
    }

    @Test
    void numberToText() {
        assertEquals("0.1", LedgerFormulaEngine.str(0.1));
        assertEquals("100", LedgerFormulaEngine.str(100.0));
        assertEquals("1e+21", LedgerFormulaEngine.str(1e21));
        assertEquals("1e-7", LedgerFormulaEngine.str(1e-7));
        assertEquals("0.000001", LedgerFormulaEngine.str(1e-6));
        assertEquals("-12.5", LedgerFormulaEngine.str(-12.5));
        assertEquals("0", LedgerFormulaEngine.str(-0.0));
        assertEquals("0.3", LedgerFormulaEngine.str(0.1 + 0.2));
    }

    @Test
    void unsupported() {
        assertTrue(unsupported(new LedgerFormulaEngine(false, CLOCK), "INDIRECT(\"B1\")").contains("不支援"));
        assertTrue(unsupported(new LedgerFormulaEngine(false, CLOCK), "TaxRate*2").contains("名稱"));
        assertTrue(unsupported(new LedgerFormulaEngine(false, CLOCK), "[1]Sheet1!A1+1").contains("外部"));
        assertTrue(unsupported(new LedgerFormulaEngine(false, CLOCK), "'[book.xlsx]Sheet1'!A1").contains("外部"));
        assertTrue(unsupported(new LedgerFormulaEngine(false, CLOCK), "SUM(Table1[Amount])").contains("結構化"));
        assertTrue(unsupported(new LedgerFormulaEngine(false, CLOCK), "SUM(A:A)").contains("不支援")
                || !unsupported(new LedgerFormulaEngine(false, CLOCK), "SUM(A:A)").isEmpty());
        assertTrue(unsupported(new LedgerFormulaEngine(false, CLOCK), "NOW()").contains("NOW"));
        assertEquals("結果是陣列", unsupported(ledger(), "B1:B2"));
    }

    @Test
    void cycles() {
        LedgerFormulaEngine engine = new LedgerFormulaEngine(false, CLOCK);
        engine.formula(S, 1, 1, "B1+1", false, null, false);
        engine.formula(S, 1, 2, "A1+1", false, null, false);
        engine.formula(S, 1, 3, "C1", false, null, false);
        engine.recalc();
        List<String> reasons = engine.problems().stream().map(LedgerFormulaEngine.Problem::reason).toList();
        assertTrue(reasons.contains(LedgerFormulaEngine.CYCLE), reasons.toString());
        assertTrue(engine.problems().stream().anyMatch(p -> p.address().equals("S!C1")), "自己引用自己");
    }

    @Test
    void todayMarks() {
        LedgerFormulaEngine engine = new LedgerFormulaEngine(false, CLOCK);
        engine.formula(S, 1, 1, "TODAY()", false, null, false);
        engine.formula(S, 2, 1, "A1-1", false, null, false);
        engine.formula(S, 3, 1, "SUM($A$1:$A$2)", false, null, false);
        engine.formula(S, 4, 1, "SUM($A$1:$A$2)+1", false, null, false);
        engine.formula(S, 5, 1, "IF(1,5,A1)", false, null, false);
        engine.formula(S, 6, 1, "B6+1", false, null, false);
        engine.recalc();
        assertTrue(engine.usesToday(S, 1, 1));
        assertTrue(engine.usesToday(S, 2, 1), "間接");
        assertTrue(engine.usesToday(S, 3, 1), "範圍");
        assertTrue(engine.usesToday(S, 4, 1), "快取的範圍也要帶標記");
        assertFalse(engine.usesToday(S, 5, 1), "沒有算到的分支");
        assertFalse(engine.usesToday(S, 6, 1));
    }

    @Test
    void sharedAndArrayFormulasFromPoi() {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet("Data");
            for (int r = 0; r < 3; r++) {
                XSSFRow row = sheet.createRow(r);
                row.createCell(0).setCellValue(r + 1);
                row.createCell(1).setCellValue(r % 2 == 0 ? "FEE" : "TAX");
                XSSFCell cell = row.createCell(2);
                CTCellFormula f = cell.getCTCell().addNewF();
                f.setT(STCellFormulaType.SHARED);
                f.setSi(0);
                if (r == 0) {
                    f.setRef("C1:C3");
                    f.setStringValue("A1*10");
                }
                cell.getCTCell().setV("0");
            }
            XSSFCell array = sheet.createRow(4).createCell(0);
            CTCellFormula f = array.getCTCell().addNewF();
            f.setT(STCellFormulaType.ARRAY);
            f.setRef("A5");
            f.setStringValue("SUM(SUMIFS(A1:A3,B1:B3,{\"FEE\",\"TAX\"}))");
            array.getCTCell().setV("0");
            LedgerFormulaEngine engine = LedgerFormulaEngine.read(workbook, CLOCK);
            engine.recalc();
            assertEquals(List.of(), engine.problems());
            assertEquals(10.0, engine.get("Data", 1, 3));
            assertEquals(20.0, engine.get("Data", 2, 3), "共用公式往下移");
            assertEquals(30.0, engine.get("Data", 3, 3));
            assertEquals(6.0, engine.get("Data", 5, 1), "陣列公式");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void overriddenInputs() {
        LedgerFormulaEngine engine = new LedgerFormulaEngine(false, CLOCK);
        engine.value(S, 1, 1, 2.0);
        engine.formula(S, 1, 2, "A1*3", false, null, false);
        engine.formula(S, 1, 3, "B1+1", false, null, false);
        engine.override(S, 1, 2, 10.0);
        engine.recalc();
        assertEquals(11.0, engine.get(S, 1, 3), "其他格用資料庫的值");
        assertEquals(6.0, engine.formulaResult(S, 1, 2), "輸入格自己的公式照算");
    }

    /** 需求 0 第 8 項：Java 計算器重算公開範本，逐格和存檔結果比對。 */
    @Test
    void templateSelfCheck(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path copy = dir.resolve("template.xlsx");
        Files.copy(Path.of("portfolio-now-template.xlsx"), copy);
        try (InputStream in = Files.newInputStream(copy); XSSFWorkbook workbook = new XSSFWorkbook(in)) {
            LedgerFormulaEngine engine = LedgerFormulaEngine.read(workbook, CLOCK);
            LedgerFormulaEngine.SelfCheck check = engine.selfCheck();
            assertEquals(List.of(), engine.problems(), "不支援的格子");
            assertEquals(List.of(), check.mismatched(), "不一致的格子");
            assertTrue(check.compared() > 7000, "比對的格數：" + check.compared());
            assertTrue(engine.usesToday("Dashboard", 3, 14), "Dashboard!N3 = TODAY()");
            System.out.println("template self-check compared " + check.compared());
        }
    }

    @Test
    void criterionValues() {
        assertTrue(LedgerFormulaEngine.criterion(">=5").test(5.0));
        assertFalse(LedgerFormulaEngine.criterion(">=5").test("6"));
        assertTrue(LedgerFormulaEngine.criterion("<>5").test("x"), "<> 數字時，不是數字的都符合");
        assertTrue(LedgerFormulaEngine.criterion("").test(null));
        assertTrue(LedgerFormulaEngine.criterion("<>").test("x"));
        assertInstanceOf(Double.class, LedgerFormulaEngine.jsNumber(" 12 "));
    }
}
