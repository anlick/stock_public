package idv.anlick.stock.service.ledger;

import idv.anlick.stock.task.PortfolioWorkbookSide;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 並行期的比對（規格階段 4 第 3.1 節、AC-7、AC-8）與 Telegram 訊息（第 3.2 節）：範例帳本 ＋ E1，直接呼叫比對的類別。
 * 全部是虛構資料，建立在測試的暫存資料夾。
 */
class LedgerComparisonTest {

    @TempDir
    static Path shared;
    private static LedgerSwitchFixture.Originals originals;

    @TempDir
    Path dir;
    private LedgerSwitchFixture f;

    @BeforeAll
    static void createOriginals() throws Exception {
        originals = LedgerSwitchFixture.originals(shared);
    }

    @BeforeEach
    void setUp() throws Exception {
        f = new LedgerSwitchFixture(dir, originals);
    }

    private List<String> compare() throws Exception {
        LedgerComparison.Side xlsx = new PortfolioWorkbookSide().read(f.workbook());
        return LedgerComparison.compare(xlsx, f.database().readPortfolio().side());
    }

    // ---- AC-7 ----

    @Test
    @DisplayName("AC-7 a：原樣 → 一致，0 項；兩邊讀到的持股、股票清單與現金相同")
    void unchanged() throws Exception {
        assertEquals(List.of(), compare());
        LedgerComparison.Side xlsx = new PortfolioWorkbookSide().read(f.workbook());
        LedgerComparison.Side web = f.database().readPortfolio().side();
        assertEquals(List.of("AAA", "BBB"), xlsx.stockList());
        assertEquals(List.of("AAA", "BBB"), web.stockList());
        assertEquals(8707.849, web.cash(), 1e-9);
        assertEquals(8707.849, xlsx.cash(), 1e-6);
    }

    @Test
    @DisplayName("AC-7 b：網頁 add BUY → 股數、平均成本、現金餘額 3 項")
    void webBuy() throws Exception {
        f.addBuy();
        assertEquals(LedgerSwitchFixture.BUY_ITEMS, compare());
    }

    @Test
    @DisplayName("AC-7 c：網頁新增股票 ccc → CCC 只在網頁帳本的股票清單")
    void webAddsStock() throws Exception {
        f.addStock("ccc");
        assertEquals(List.of("CCC 只在網頁帳本的股票清單"), compare());
    }

    @Test
    @DisplayName("AC-7 d：網頁刪除股票 BBB → BBB 只在 portfolio-now.xlsx 的股票清單")
    void webDeletesStock() throws Exception {
        f.deleteStock("BBB");
        assertEquals(List.of("BBB 只在 portfolio-now.xlsx 的股票清單"), compare());
    }

    @Test
    @DisplayName("AC-7 e：網頁賣光 AAA → 股數（網頁 0）與現金餘額，不比平均成本")
    void webSellsAll() throws Exception {
        f.addTransaction(LedgerSwitchFixture.SELL_ALL);
        assertEquals(List.of("AAA 持有股數：xlsx 90、網頁 0", "現金餘額：xlsx 8,707.85、網頁 9,877.85"), compare());
    }

    @Test
    @DisplayName("AC-7 f：E1 的 AAA 平均成本 +0.005 → 一致；+0.02 → 一項")
    void averageCostThreshold() throws Exception {
        double cost = f.holding("AAA", "平均成本");
        f.setHolding("AAA", "平均成本", cost + 0.005);
        assertEquals(List.of(), compare());
        f.setHolding("AAA", "平均成本", cost + 0.02);
        assertEquals(List.of("AAA 平均成本：xlsx 10.6973、網頁 10.6773"), compare());
    }

    @Test
    @DisplayName("AC-7 g：E1 的 AAA 持有股數 90.0000005 → 一致；90.00001 → 一項")
    void sharesThreshold() throws Exception {
        f.setHolding("AAA", "持有股數", 90.0000005);
        assertEquals(List.of(), compare());
        f.setHolding("AAA", "持有股數", 90.00001);
        assertEquals(List.of("AAA 持有股數：xlsx 90.00001、網頁 90"), compare());
    }

    @Test
    @DisplayName("AC-7 h：E1 的 BBB 持有股數 1e-12（殘股）→ 一致；5 → 一項（網頁 0）")
    void residualShares() throws Exception {
        f.setHolding("BBB", "持有股數", 1e-12);
        assertEquals(List.of(), compare());
        f.setHolding("BBB", "持有股數", 5);
        assertEquals(List.of("BBB 持有股數：xlsx 5、網頁 0"), compare());
    }

    @Test
    @DisplayName("AC-7 i：E1 的現金餘額 +0.009 → 一致；+0.011 → 一項")
    void cashThreshold() throws Exception {
        f.addCash(0.009);
        assertEquals(List.of(), compare());
        f.addCash(0.002);
        assertEquals(List.of("現金餘額：xlsx 8,707.86、網頁 8,707.85"), compare());
    }

    @Test
    @DisplayName("AC-7 j：網頁新增 C01～C12 再 add BUY → 15 項：C01～C12 的股票清單，接著 b 的 3 項")
    void manyItems() throws Exception {
        for (String ticker : LedgerExportFixture.tickers("C", 12)) {
            f.addStock(ticker);
        }
        f.addBuy();
        assertEquals(fifteenItems(), compare());
    }

    static List<String> fifteenItems() {
        List<String> items = new ArrayList<>();
        for (String ticker : LedgerExportFixture.tickers("C", 12)) {
            items.add(ticker + " 只在網頁帳本的股票清單");
        }
        items.addAll(LedgerSwitchFixture.BUY_ITEMS);
        return items;
    }

    // ---- AC-8 ----

    @Test
    @DisplayName("AC-8：xlsx 不存在、亂碼、Dashboard 沒有「現金餘額 (USD)」→ 無法比對，原因含路徑或標籤")
    void workbookUnavailable() throws Exception {
        PortfolioWorkbookSide side = new PortfolioWorkbookSide();
        Path missing = dir.resolve("none/portfolio-now.xlsx");
        String reason = assertThrows(LedgerComparison.Unavailable.class, () -> side.read(missing)).getMessage();
        assertTrue(reason.contains("找不到") && reason.contains(missing.toString()), reason);

        Path garbled = LedgerSwitchFixture.garbled(dir.resolve("garbled/portfolio-now.xlsx"));
        reason = assertThrows(LedgerComparison.Unavailable.class, () -> side.read(garbled)).getMessage();
        assertTrue(reason.contains("portfolio-now.xlsx"), reason);

        f.renameDashboardLabel("現金餘額 (USD)", "現金");
        reason = assertThrows(LedgerComparison.Unavailable.class, () -> side.read(f.workbook())).getMessage();
        assertTrue(reason.contains("現金餘額 (USD)"), reason);
    }

    @Test
    @DisplayName("AC-8：資料庫不存在（找不到資料庫）、版本 5（版本號 5，檔案不變）→ 無法比對")
    void databaseUnavailable() throws Exception {
        LedgerDatabaseException missing = assertThrows(LedgerDatabaseException.class,
                () -> new LedgerDatabase(dir.resolve("none/portfolio-ledger.db").toString()).readPortfolio());
        assertTrue(missing.isMissing());
        assertTrue(missing.getMessage().contains("找不到資料庫"), missing.getMessage());
        assertFalse(Files.exists(dir.resolve("none")));

        LedgerTestDatabases.toVersion(f.db(), 5);
        byte[] bytes = Files.readAllBytes(f.db());
        String reason = assertThrows(LedgerDatabaseException.class, () -> f.database().readPortfolio()).getMessage();
        assertTrue(reason.contains("5"), reason);
        assertArrayEquals(bytes, Files.readAllBytes(f.db()));
    }

    // ---- 比對規則的細節 ----

    @Test
    @DisplayName("3.1：股票清單只比集合（順序、重複不比）；持股依代號排序，同一檔先股數再平均成本；負數不算持有中")
    void rules() {
        LedgerComparison.Side xlsx = new LedgerComparison.Side(List.of("BBB", "AAA", "AAA"), List.of(
                new LedgerComparison.Position("ZZZ", 2, 5),
                new LedgerComparison.Position("AAA", 1, 5),
                new LedgerComparison.Position("BBB", -3, 7)), 0);
        LedgerComparison.Side web = new LedgerComparison.Side(List.of("AAA", "BBB"), List.of(
                new LedgerComparison.Position("AAA", 1, 5.02),
                new LedgerComparison.Position("ZZZ", 1, 5)), -0.001);
        assertEquals(List.of(
                "AAA 平均成本：xlsx 5.0000、網頁 5.0200",
                "ZZZ 持有股數：xlsx 2、網頁 1"), LedgerComparison.compare(xlsx, web));
    }

    @Test
    @DisplayName("3.1 數字格式：股數最多 6 位小數、平均成本 4 位、現金 2 位；HALF_UP、千分位、負號在前、沒有 -0")
    void formats() {
        assertEquals("90", LedgerComparison.shares(90));
        assertEquals("90.00001", LedgerComparison.shares(90.00001));
        assertEquals("1,234.5", LedgerComparison.shares(1234.5));
        assertEquals("0.000001", LedgerComparison.shares(0.0000005));
        assertEquals("10.6773", LedgerComparison.cost(1601.6 / 150));
        assertEquals("10.6976", LedgerComparison.cost(10.69756875));
        assertEquals("8,707.85", LedgerComparison.cash(8707.849));
        assertEquals("8,597.84", LedgerComparison.cash(8597.838));
        assertEquals("-1,234.57", LedgerComparison.cash(-1234.565));
        assertEquals("0.00", LedgerComparison.cash(-0.001));
        assertEquals("0", LedgerComparison.shares(-0.0000001));
    }

    @Test
    @DisplayName("3.2 連續一致次數：依日期由新到舊數到第一筆不一致；最新一筆")
    void streak() {
        List<LedgerComparison.Recorded> records = List.of(
                new LedgerComparison.Recorded(LocalDate.of(2026, 12, 3), 0),
                new LedgerComparison.Recorded(LocalDate.of(2026, 12, 1), 2),
                new LedgerComparison.Recorded(LocalDate.of(2026, 12, 4), 0),
                new LedgerComparison.Recorded(LocalDate.of(2026, 11, 30), 0));
        assertEquals(2, LedgerComparison.streak(records));
        assertEquals(LocalDate.of(2026, 12, 4), LedgerComparison.latest(records).date());
        assertEquals(0, LedgerComparison.streak(List.of()));
        assertNull(LedgerComparison.latest(List.of()));
    }

    // ---- 3.2 的訊息 ----

    @Test
    @DisplayName("3.2：不一致的訊息（有網頁記帳旗標）和規格的範例全文相同")
    void mismatchMessage() {
        String expected = """
                📒 帳本比對不一致｜美東 12/07
                portfolio-now.xlsx 和網頁帳本（SQLite）有 3 項不同：
                ・AAA 持有股數：xlsx 90、網頁 100
                ・AAA 平均成本：xlsx 10.6773、網頁 10.6976
                ・現金餘額：xlsx 8,707.85、網頁 8,597.84
                兩邊記的帳不同：把記錯的那一邊改好（Calc 要存檔），網頁頁首會馬上顯示新的比對結果
                買賣訊號仍讀 portfolio-now.xlsx。每日比對已連續一致 0 次（建議 10 次後再切換）""";
        assertEquals(expected, LedgerSwitchFixture.lf(LedgerComparison.mismatchMessage(LocalDate.of(2026, 12, 7),
                LedgerSwitchFixture.BUY_ITEMS, true, LedgerTestDatabases.IMPORT_CLOCK.instant(), 0, 10)));
    }

    @Test
    @DisplayName("3.2：沒有網頁記帳旗標 → 提示是台北的匯入時間；超過 10 項 → 列 10 項再加「…等 N 項」")
    void mismatchMessageVariants() {
        Instant imported = LedgerTestDatabases.IMPORT_CLOCK.instant();
        assertEquals("網頁帳本是台北 12/03 09:15 匯入的：在 Calc 改過帳本，就用 ledger-reimport.bat 重新匯入",
                LedgerComparison.hint(false, imported));

        List<String> items = fifteenItems();
        String text = LedgerSwitchFixture.lf(LedgerComparison.mismatchMessage(LocalDate.of(2026, 12, 7), items,
                false, imported, 0, 7));
        String listed = IntStream.rangeClosed(1, 10).mapToObj(i -> String.format("・C%02d 只在網頁帳本的股票清單", i))
                .collect(Collectors.joining("\n"));
        assertEquals("📒 帳本比對不一致｜美東 12/07\nportfolio-now.xlsx 和網頁帳本（SQLite）有 15 項不同：\n" + listed
                + "\n・…等 5 項\n" + LedgerComparison.hint(false, imported)
                + "\n買賣訊號仍讀 portfolio-now.xlsx。每日比對已連續一致 0 次（建議 7 次後再切換）", text);
    }

    @Test
    @DisplayName("3.2：可以切換的訊息和規格的範例全文相同")
    void readyMessage() {
        String expected = """
                📒 帳本比對已連續 10 次一致
                portfolio-now.xlsx 和網頁帳本（SQLite）的股票清單、持股與現金餘額，最近 10 次每日比對都一致。
                可以切換成讀網頁帳本：在 .env.local 加 LEDGER_READ_FROM=sqlite，重新啟動主程式（TRADING_GUIDE §2.14）""";
        assertEquals(expected, LedgerSwitchFixture.lf(LedgerComparison.readyMessage(10)));
    }
}
