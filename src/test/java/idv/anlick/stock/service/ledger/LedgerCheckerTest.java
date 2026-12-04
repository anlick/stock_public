package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerCheckResult.DailyLine;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Difference;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Outcome;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Tally;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Consumer;

import static idv.anlick.stock.service.ledger.LedgerFixtures.CASH_FLOW;
import static idv.anlick.stock.service.ledger.LedgerFixtures.DAILY;
import static idv.anlick.stock.service.ledger.LedgerFixtures.DASHBOARD;
import static idv.anlick.stock.service.ledger.LedgerFixtures.HOLDINGS;
import static idv.anlick.stock.service.ledger.LedgerFixtures.PERFORMANCE;
import static idv.anlick.stock.service.ledger.LedgerFixtures.SETTINGS;
import static idv.anlick.stock.service.ledger.LedgerFixtures.TX;
import static idv.anlick.stock.service.ledger.LedgerFixtures.error;
import static idv.anlick.stock.service.ledger.LedgerFixtures.errors;
import static idv.anlick.stock.service.ledger.LedgerFixtures.input;
import static idv.anlick.stock.service.ledger.LedgerFixtures.noResult;
import static idv.anlick.stock.service.ledger.LedgerFixtures.saved;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 核對（AC-15～AC-19、AC-21）。每次都走完整流程：產生活頁簿 → 匯入 SQLite → 讀回來核對。
 * isClean() 為 true 就是結束碼 0、false 是 2（對應關係在 LedgerImportRunnerTest 驗證）。
 */
class LedgerCheckerTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-03T01:15:30Z"), ZoneOffset.UTC);
    private static final List<String> AAA_PRICED = List.of("H6", "I6", "J6", "K6", "N6", "O6", "Q6", "S6");
    private static final List<String> BBB_PRICED = List.of("H7", "I7", "J7", "K7", "N7", "O7", "Q7", "S7");
    private static final List<String> DASHBOARD_PRICED = List.of("A5", "G5", "M5", "A9", "J9", "M9");

    @TempDir
    Path dir;

    private LedgerCheckResult check(XSSFWorkbook workbook) throws Exception {
        Path source = LedgerFixtures.save(workbook, dir.resolve("portfolio-now.xlsx"));
        Path db = dir.resolve("ledger.db");
        Files.deleteIfExists(db);
        LedgerCheckResult result = new LedgerImporter(source.toString(), db.toString(), false, dir.resolve("reports"),
                CLOCK).run().result();
        assertTrue(Files.exists(db));
        return result;
    }

    private LedgerCheckResult check(Consumer<XSSFWorkbook> change) throws Exception {
        XSSFWorkbook workbook = LedgerFixtures.common();
        change.accept(workbook);
        return check(workbook);
    }

    private static void assertCounts(LedgerCheckResult result, int mismatched, int known, int uncomparable) {
        assertEquals(List.of(mismatched, known, uncomparable), List.of(result.count(Outcome.MISMATCHED),
                result.count(Outcome.KNOWN), result.count(Outcome.UNCOMPARABLE)), result.differences().toString());
        assertEquals(mismatched + known + uncomparable, result.differences().size());
        assertEquals(mismatched + uncomparable == 0, result.isClean());
    }

    private Difference only(Consumer<XSSFWorkbook> change, Outcome outcome) throws Exception {
        LedgerCheckResult result = check(change);
        assertEquals(1, result.differences().size(), result.differences().toString());
        assertEquals(outcome, result.differences().get(0).outcome());
        return result.differences().get(0);
    }

    private static Tally tally(LedgerCheckResult result, String sheet, String kind) {
        return result.tallies().stream().filter(t -> t.sheet().equals(sheet) && t.kind().equals(kind)).findFirst()
                .orElseThrow();
    }

    private static List<String> warnings(LedgerCheckResult result, String category) {
        return result.warnings().stream().filter(w -> w.category().equals(category))
                .map(w -> w.sheet() + "：" + w.message()).toList();
    }

    // ---- AC-15、AC-16 ----

    @Test
    @DisplayName("AC-15：共同範例全部一致，各工作表的比對格數")
    void everythingMatches() throws Exception {
        LedgerCheckResult result = check(workbook -> {
        });

        assertCounts(result, 0, 0, 0);
        assertEquals(13 * 8, tally(result, TX, LedgerCheckResult.COMPUTED).compared());
        assertEquals(13 * 13, tally(result, TX, LedgerCheckResult.INPUT).compared());
        assertEquals(2 * 14, tally(result, HOLDINGS, LedgerCheckResult.COMPUTED).compared());
        assertEquals(11, tally(result, DASHBOARD, LedgerCheckResult.COMPUTED).compared());
        assertEquals(24 * 8, tally(result, CASH_FLOW, LedgerCheckResult.COMPUTED).compared());
        assertEquals(24 * 3, tally(result, PERFORMANCE, LedgerCheckResult.COMPUTED).compared());
        assertEquals(6 * 2 + 2 * 7, tally(result, SETTINGS, LedgerCheckResult.INPUT).compared());
    }

    @Test
    @DisplayName("AC-16：抓得到算錯的數字，門檻是 1e-6")
    void findsWrongNumbers() throws Exception {
        Difference realized = only(workbook -> saved(workbook, TX, "R9", 138.57), Outcome.MISMATCHED);
        assertEquals(TX, realized.sheet());
        assertEquals("R9", realized.cell());
        assertEquals("2026-01-20", realized.key());
        assertEquals("已實現損益 (USD)", realized.column());
        assertEquals(138.57, realized.saved());
        assertEquals(138.56, (Double) realized.computed(), 1e-6);
        assertEquals(0.01, Math.abs(realized.gap()), 1e-6);

        assertCounts(check(workbook -> saved(workbook, TX, "R9", 138.5600005)), 0, 0, 0);
        assertCounts(check(workbook -> saved(workbook, TX, "R9", 138.560002)), 1, 0, 0);
    }

    @Test
    @DisplayName("AC-16：錯誤值是不一致，沒有存檔結果是無法比對，空白和 0 不同")
    void errorsAndBlanks() throws Exception {
        assertEquals("#VALUE!", only(workbook -> error(workbook, TX, "R9", FormulaError.VALUE), Outcome.MISMATCHED)
                .saved());
        assertEquals(LedgerChecker.NO_RESULT, only(workbook -> noResult(workbook, TX, "R9"), Outcome.UNCOMPARABLE)
                .note());

        Difference zeroSaved = only(workbook -> saved(workbook, TX, "O12", 0), Outcome.MISMATCHED);
        assertNull(zeroSaved.computed());
        Difference blankSaved = only(workbook -> saved(workbook, PERFORMANCE, "G8", ""), Outcome.MISMATCHED);
        assertEquals("2026-03", blankSaved.key());
        assertEquals(0.0, blankSaved.computed());
        assertNull(blankSaved.saved());
    }

    @Test
    @DisplayName("AC-16：不模仿公式錯誤；沒有公式的空白格會註明")
    void formulaMistakes() throws Exception {
        assertEquals(100.0, only(workbook -> saved(workbook, TX, "O8", 0), Outcome.MISMATCHED).computed());

        Difference blank = only(workbook -> input(workbook, HOLDINGS, "Q6", null), Outcome.MISMATCHED);
        assertEquals("AAA", blank.key());
        assertEquals(0.4, (Double) blank.computed(), 1e-6);
        assertEquals(LedgerChecker.NO_FORMULA, blank.note());
    }

    // ---- AC-17、AC-17A ----

    @Test
    @DisplayName("AC-17：Holdings 依 Ticker 對應，Cash Flow 依月份對應，少一列記 1 格不一致")
    void matchesRowsByKey() throws Exception {
        assertCounts(check(workbook -> {
            LedgerFixtures.holding(workbook, 6, "BBB", 0, 0, 21, 0, 0, 0, 0, 0, 20.559, 0, 20.559, 0, 0.4, -0.4, 0);
            LedgerFixtures.holding(workbook, 7, "AAA", 90, 10.677333333, 13, 960.96, 1170, 209.04, 207.87, 0.217532468,
                    138.56, 6.3, 353.9, 1, 0.6, 0.4, 37440);
        }), 0, 0, 0);

        assertEquals("BBB", only(workbook -> LedgerFixtures.emptyHolding(workbook, 7), Outcome.MISMATCHED).key());
        assertEquals("2027-12", only(workbook -> LedgerFixtures.clearRow(workbook, CASH_FLOW, 29), Outcome.MISMATCHED)
                .key());
        assertEquals("DDD", only(workbook -> saved(workbook, HOLDINGS, "A9", "DDD"), Outcome.MISMATCHED).key());
    }

    @Test
    @DisplayName("階段 3 AC-13D：只有 24 列月份的活頁簿、資料有 2028-02 的交易 → Cash Flow、Performance 各缺 2 個月（不一致）")
    void missingMonths() throws Exception {
        LedgerCheckResult result = check(workbook -> {
            LedgerFixtures.transaction(workbook, 19, "2028-02-15", "DEPOSIT", null, null, null, 0, null, null);
            LedgerFixtures.results(workbook, 19, 0, null, null, null, null, 0, 0, null);
        });
        assertEquals(4, result.count(Outcome.MISMATCHED));
        for (String sheet : List.of(CASH_FLOW, PERFORMANCE)) {
            assertEquals(List.of("2028-01", "2028-02"), result.differences().stream()
                    .filter(d -> d.sheet().equals(sheet) && d.outcome() == Outcome.MISMATCHED)
                    .map(Difference::key).toList(), sheet);
        }
    }

    private static void priced(XSSFWorkbook workbook, List<String> stock, List<String> others) {
        errors(workbook, HOLDINGS, FormulaError.VALUE, stock);
        errors(workbook, HOLDINGS, FormulaError.VALUE, others);
        errors(workbook, DASHBOARD, FormulaError.VALUE, DASHBOARD_PRICED);
    }

    private static void assertNoPrice(LedgerCheckResult result, int holdings, int dashboard) {
        assertCounts(result, 0, 0, holdings + dashboard);
        assertEquals(holdings, tally(result, HOLDINGS, LedgerCheckResult.COMPUTED).count(Outcome.UNCOMPARABLE));
        assertEquals(dashboard, tally(result, DASHBOARD, LedgerCheckResult.COMPUTED).count(Outcome.UNCOMPARABLE));
        result.differences().forEach(difference -> assertEquals(LedgerChecker.NO_PRICE, difference.note()));
    }

    @Test
    @DisplayName("AC-17A：持有中的 AAA 沒有現價 → 16 格無法比對")
    void heldStockWithoutPrice() throws Exception {
        LedgerCheckResult result = check(workbook -> {
            LedgerFixtures.stock(workbook, 14, "AAA", 0.6, null, null);
            saved(workbook, HOLDINGS, "F6", "");
            priced(workbook, AAA_PRICED, List.of("O7", "Q7"));
        });

        assertNoPrice(result, 10, 6);
        List<String> warnings = warnings(result, LedgerChecker.NO_PRICE);
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("AAA（持有中）") && warnings.get(0).contains("在 Settings 填手動價格"));
    }

    @Test
    @DisplayName("AC-17A：沒有持股的 BBB 沒有現價 → 16 格無法比對；存檔結果和 Java 相同時全部一致，警告仍在")
    void unheldStockWithoutPrice() throws Exception {
        Consumer<XSSFWorkbook> noPrice = workbook -> {
            LedgerFixtures.stock(workbook, 15, "BBB", 0.4, null, null);
            saved(workbook, HOLDINGS, "F7", "");
        };
        assertNoPrice(check(noPrice.andThen(workbook -> priced(workbook, BBB_PRICED, List.of("O6", "Q6")))), 10, 6);

        LedgerCheckResult clean = check(noPrice);
        assertCounts(clean, 0, 0, 0);
        assertTrue(warnings(clean, LedgerChecker.NO_PRICE).get(0).contains("BBB（沒有持股）"));
    }

    @Test
    @DisplayName("AC-17A：即時價格是 #N/A 當作沒有現價（17 格）；都有現價時 #VALUE! 是不一致")
    void errorPrices() throws Exception {
        assertNoPrice(check(workbook -> {
            error(workbook, SETTINGS, "H14", FormulaError.NA);
            error(workbook, HOLDINGS, "F6", FormulaError.NA);
            priced(workbook, AAA_PRICED, List.of("O7", "Q7"));
        }), 11, 6);

        assertEquals("H6", only(workbook -> error(workbook, HOLDINGS, "H6", FormulaError.VALUE), Outcome.MISMATCHED)
                .cell());
    }

    // ---- AC-18 ----

    /** 買 0.1 股三次、賣 0.3 股；計算欄以外的數字都是手算的正確值。 */
    private static XSSFWorkbook residue(double savedShares, double savedAverage) {
        XSSFWorkbook workbook = LedgerFixtures.withoutTransactions();
        double[] before = {0, 0.1, 0.2};
        for (int i = 0; i < 3; i++) {
            LedgerFixtures.transaction(workbook, 6 + i, "2026-01-05", "BUY", "AAA", 0.1, 10, null, null, null);
            LedgerFixtures.results(workbook, 6 + i, 0.1, before[i], i == 0 ? 0 : 10, 10, before[i] + 0.1, 0, -1, null);
        }
        LedgerFixtures.transaction(workbook, 9, "2026-01-06", "SELL", "AAA", 0.3, 12, null, null, null);
        LedgerFixtures.results(workbook, 9, -0.3, 0.3, 10, savedAverage, savedShares, 0.6, 3.6, null);
        LedgerFixtures.holding(workbook, 6, "AAA", 0, 0, 13, 0, 0, 0, 0, 0, 0.6, 0, 0.6, 0, 0.6, -0.6, 0);
        LedgerFixtures.holding(workbook, 7, "BBB", 0, 0, 21, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.4, -0.4, 0);
        Object[][] dashboard = {{"A5", 0}, {"D5", 0.6}, {"G5", 0.6}, {"J5", 0}, {"M5", 0.6}, {"A9", 0}, {"D9", 0.6},
                {"G9", 0}, {"J9", 0}, {"M9", 19.2}};
        for (Object[] item : dashboard) {
            saved(workbook, DASHBOARD, (String) item[0], item[1]);
        }
        for (int r = 6; r <= 29; r++) {
            for (char column = 'B'; column <= 'I'; column++) {
                saved(workbook, CASH_FLOW, column + "" + r, 0);
            }
            saved(workbook, PERFORMANCE, "E" + r, 0);
            saved(workbook, PERFORMANCE, "F" + r, "");
            saved(workbook, PERFORMANCE, "G" + r, 0);
        }
        saved(workbook, CASH_FLOW, "D6", 3);
        saved(workbook, CASH_FLOW, "E6", 3.6);
        saved(workbook, CASH_FLOW, "H6", 0.6);
        input(workbook, PERFORMANCE, "B6", null);
        input(workbook, PERFORMANCE, "B7", null);
        return workbook;
    }

    @Test
    @DisplayName("AC-18：浮點殘股造成的均價與「檢查」差異是已知差異")
    void floatingPointResidue() throws Exception {
        LedgerCheckResult known = check(residue(5.6e-17, 10));
        assertCounts(known, 0, 1, 0);
        assertEquals("Q9", known.differences().get(0).cell());

        assertCounts(check(residue(0, 10)), 1, 0, 0);

        XSSFWorkbook oversold = residue(0, 0);
        saved(oversold, TX, "O9", 0.3 - 1e-16);
        saved(oversold, TX, "U9", "⚠ 超賣");
        LedgerCheckResult check = check(oversold);
        assertCounts(check, 0, 1, 0);
        assertEquals("檢查", check.differences().get(0).column());
    }

    // ---- AC-19、AC-21 ----

    @Test
    @DisplayName("AC-19：每日增減另外列出，不算不一致")
    void dailyChangesAreListedSeparately() throws Exception {
        LedgerCheckResult result = check(workbook -> {
            LedgerFixtures.addDailyAssets(workbook);
            saved(workbook, DAILY, "D7", -950);
        });

        assertCounts(result, 0, 0, 0);
        DailyLine line = result.dailyLines().get(1);
        assertEquals(LocalDate.of(2026, 2, 17), line.date());
        assertEquals(-950.0, line.saved());
        assertEquals(50, line.computed(), 1e-6);
        assertEquals(-500.0, line.note());
        assertFalse(result.tallies().stream().anyMatch(t -> t.sheet().equals(DAILY)
                && t.kind().equals(LedgerCheckResult.COMPUTED)));
    }

    @Test
    @DisplayName("AC-21：有公式但沒有比對的欄位與儲存格都列出來")
    void listsUncomparedFormulas() throws Exception {
        List<String> warnings = warnings(check(workbook -> {
            input(workbook, HOLDINGS, "U5", "測試欄");
            saved(workbook, HOLDINGS, "U6", 1);
            saved(workbook, HOLDINGS, "W21", 1);
        }), LedgerChecker.UNCOMPARED);

        assertTrue(warnings.contains("Holdings：「測試欄」有 1 格公式沒有比對"), warnings.toString());
        assertTrue(warnings.contains("Holdings：W21 的公式沒有比對"), warnings.toString());
        assertTrue(warnings.stream().anyMatch(w -> w.startsWith("Settings：「Google Ticker」")), warnings.toString());
        assertTrue(warnings.stream().anyMatch(w -> w.startsWith("Settings：「有效價格」")), warnings.toString());
        assertTrue(warnings.contains("Dashboard：N3 的公式沒有比對"), warnings.toString());
        // 已經比對過、或在輸入資料比對過的欄位不列
        assertTrue(warnings.stream().noneMatch(w -> w.startsWith("Transactions") || w.contains("持有股數")
                || w.contains("有效匯率") || w.contains("「Ticker」")), warnings.toString());
    }
}
