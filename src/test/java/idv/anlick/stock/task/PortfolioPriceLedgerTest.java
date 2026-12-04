package idv.anlick.stock.task;

import idv.anlick.stock.model.StockPrice;
import idv.anlick.stock.service.StockPriceProvider;
import idv.anlick.stock.service.StockSymbolFileLoader;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 現價排程同一輪把現價寫進 SQLite 帳本的 prices 表（規格 2a AC-10～AC-13）。全部離線，資料是虛構的。
 */
@ExtendWith(OutputCaptureExtension.class)
class PortfolioPriceLedgerTest {

    private static final Instant T1 = Instant.parse("2026-12-04T00:30:00Z");
    private static final Instant T2 = Instant.parse("2026-12-04T00:31:00Z");
    private static final String OLD_TIME = "2026-12-01T21:00:00Z";

    @TempDir
    static Path shared;
    private static Path sample;

    @TempDir
    Path dir;

    @BeforeAll
    static void createSample() throws Exception {
        sample = LedgerTestDatabases.sample(shared);
    }

    private Path db() {
        return dir.resolve("data/portfolio-ledger.db");
    }

    private Path csv() {
        return dir.resolve("portfolio-now-prices.csv");
    }

    /** 版本 2 的範例帳本，prices 表只有 BBB = 20 @ 2026-12-01T21:00:00Z。 */
    private Path ledger() throws Exception {
        Path db = LedgerTestDatabases.copy(sample, db());
        LedgerTestDatabases.execute(db, "DELETE FROM prices",
                "INSERT INTO prices VALUES ('BBB', 20, '" + OLD_TIME + "')");
        return db;
    }

    private static StockPrice quote(String ticker, String price, Instant at) {
        return new StockPrice(ticker, new BigDecimal(price), at);
    }

    /** AAA = 123.4567、BBB 沒有有效報價（0）、CCC = 7，時間都是 T1。 */
    private static Map<String, StockPrice> firstRound() {
        return Map.of("AAA", quote("AAA", "123.4567", T1), "BBB", quote("BBB", "0", T1), "CCC", quote("CCC", "7", T1));
    }

    @SafeVarargs
    private PortfolioPriceCsvScheduler scheduler(Path db, Path csv, String settingsTicker,
                                                 Map<String, StockPrice>... rounds) throws Exception {
        Path workbook = dir.resolve("portfolio-now.xlsx");
        try (XSSFWorkbook book = new XSSFWorkbook()) {
            XSSFSheet settings = book.createSheet("Settings");
            Row header = settings.createRow(0);
            header.createCell(0).setCellValue("Ticker");
            header.createCell(7).setCellValue("即時價格");
            settings.createRow(1).createCell(0).setCellValue(settingsTicker);
            settings.createRow(2).createCell(0).setCellValue("BBB");
            try (OutputStream output = Files.newOutputStream(workbook)) {
                book.write(output);
            }
        }
        Path symbols = Files.writeString(dir.resolve("stock-symbols.txt"), "CCC" + System.lineSeparator());
        StockPriceProvider provider = mock(StockPriceProvider.class);
        var stubbing = when(provider.snapshot()).thenReturn(rounds[0]);
        for (int i = 1; i < rounds.length; i++) {
            stubbing = stubbing.thenReturn(rounds[i]);
        }
        return new PortfolioPriceCsvScheduler(provider, new StockSymbolFileLoader(symbols.toString()),
                workbook.toString(), csv.toString(), new LedgerDatabase(db.toString()));
    }

    private static long lines(CapturedOutput output, String level, String text) {
        return output.getAll().lines().filter(line -> line.contains(level) && line.contains(text)).count();
    }

    // ---- AC-10 ----

    @Test
    @DisplayName("AC-10：只寫有效報價；沒有報價的保留舊的一列；每檔一列；只動 prices 表；CSV 不變；log 沒有價格")
    void writesValidQuotes(CapturedOutput output) throws Exception {
        Path db = ledger();
        List<Object> inputs = LedgerTestDatabases.inputs(db);
        PortfolioPriceCsvScheduler scheduler = scheduler(db, csv(), "AAA", firstRound(),
                Map.of("AAA", quote("AAA", "124", T2)));

        scheduler.scheduledExport();
        Map<String, List<Object>> prices = LedgerTestDatabases.prices(db);
        assertEquals(List.of(123.4567, T1.toString()), prices.get("AAA"));
        assertEquals(List.of(20.0, OLD_TIME), prices.get("BBB"));
        assertEquals(List.of(7.0, T1.toString()), prices.get("CCC"));
        assertEquals(3, prices.size());

        scheduler.scheduledExport();
        prices = LedgerTestDatabases.prices(db);
        assertEquals(List.of(124.0, T2.toString()), prices.get("AAA"));
        assertEquals(List.of(20.0, OLD_TIME), prices.get("BBB"));
        assertEquals(1, ((Number) LedgerTestDatabases.query(db,
                "SELECT count(*) FROM prices WHERE ticker = 'AAA'")).intValue());

        assertEquals(inputs, LedgerTestDatabases.inputs(db));
        assertFalse(output.getAll().contains("123.4567"));
        try (var files = Files.list(db.getParent())) {
            assertEquals(List.of("portfolio-ledger.db"), files.map(path -> path.getFileName().toString()).toList());
        }
    }

    @Test
    @DisplayName("AC-10：CSV 的內容和沒有資料庫時相同")
    void csvIsUnchanged() throws Exception {
        scheduler(ledger(), csv(), "AAA", firstRound()).scheduledExport();
        Path withoutLedger = dir.resolve("without/portfolio-now-prices.csv");
        scheduler(dir.resolve("none/portfolio-ledger.db"), withoutLedger, "AAA", firstRound()).scheduledExport();
        String content = Files.readString(csv(), StandardCharsets.UTF_8);
        assertEquals(Files.readString(withoutLedger, StandardCharsets.UTF_8), content);
        assertTrue(content.contains("AAA,123.4567," + T1) && content.contains("CCC,7," + T1), content);
    }

    @Test
    @DisplayName("AC-10：Settings 的 Ticker 是「 aaa」→ 資料庫裡是 AAA")
    void normalizesTickers() throws Exception {
        Path db = ledger();
        scheduler(db, csv(), " aaa", firstRound()).scheduledExport();
        assertEquals(List.of("BBB", "AAA", "CCC"), List.copyOf(LedgerTestDatabases.prices(db).keySet()));
    }

    // ---- AC-11 ----

    @Test
    @DisplayName("AC-11：版本 1、非 WAL → 升到版本 4（階段 4）、切成 WAL、寫入 prices，其他資料表不變")
    void upgradesVersion1() throws Exception {
        Path db = LedgerTestDatabases.copy(sample, db());
        LedgerTestDatabases.toVersion1(db);
        assertEquals("delete", LedgerTestDatabases.query(db, "PRAGMA journal_mode"));
        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db);

        scheduler(db, csv(), "AAA", firstRound()).scheduledExport();

        assertEquals(4, ((Number) LedgerTestDatabases.query(db, "PRAGMA user_version")).intValue());
        assertEquals("wal", LedgerTestDatabases.query(db, "PRAGMA journal_mode"));
        Map<String, List<Object>> prices = LedgerTestDatabases.prices(db);
        assertEquals(List.of("AAA", "CCC"), List.copyOf(prices.keySet()));
        Map<String, List<List<Object>>> after = LedgerTestDatabases.dump(db);
        after.remove("prices");
        // 版本 3、4 多出來的資料表（規格 2b 第 1 節、階段 4 第 4 節），是空的
        assertEquals(List.of(), after.remove("holdings_snapshots"));
        assertEquals(List.of(), after.remove("parallel_checks"));
        assertEquals(before, after);
    }

    @Test
    @DisplayName("AC-11：版本 5（階段 4 起 4 是認得的版本）→ 檔案位元組不變，兩輪只記一行 WARN，CSV 照常寫出")
    void leavesUnknownVersionsAlone(CapturedOutput output) throws Exception {
        Path db = LedgerTestDatabases.copy(sample, db());
        LedgerTestDatabases.toVersion(db, 5);
        byte[] bytes = Files.readAllBytes(db);
        PortfolioPriceCsvScheduler scheduler = scheduler(db, csv(), "AAA", firstRound());

        scheduler.scheduledExport();
        scheduler.scheduledExport();

        assertArrayEquals(bytes, Files.readAllBytes(db));
        assertEquals(1, lines(output, "WARN", "Ledger price write failed"));
        assertTrue(output.getAll().lines().anyMatch(line -> line.contains("Ledger price write failed")
                && line.contains(db.toString())));
        assertTrue(Files.readString(csv()).startsWith("Ticker,CurrentPrice,UpdatedAt"));
    }

    // ---- AC-12 ----

    @Test
    @DisplayName("AC-12：資料庫不存在 → 不建立資料夾與檔案，CSV 照常，INFO 只記一次；之後出現了就開始寫")
    void doesNotCreateTheDatabase(CapturedOutput output) throws Exception {
        Path db = dir.resolve("later/data/portfolio-ledger.db");
        PortfolioPriceCsvScheduler scheduler = scheduler(db, csv(), "AAA", firstRound());

        scheduler.scheduledExport();
        scheduler.scheduledExport();
        assertFalse(Files.exists(dir.resolve("later")));
        assertTrue(Files.readString(csv()).contains("AAA,123.4567,"));
        assertEquals(1, lines(output, "INFO", "Ledger price write skipped"));
        assertEquals(0, lines(output, "WARN", "Ledger price write"));

        LedgerTestDatabases.copy(sample, db);
        scheduler.scheduledExport();
        assertEquals(List.of(123.4567, T1.toString()), LedgerTestDatabases.prices(db).get("AAA"));
    }

    // ---- AC-13 ----

    @Test
    @DisplayName("AC-13：資料庫是隨機位元組 → 不丟例外、CSV 照常、WARN 只一行；換成正常的資料庫就寫入並記一行 INFO")
    void databaseFailureDoesNotStopTheCsv(CapturedOutput output) throws Exception {
        Files.createDirectories(db().getParent());
        byte[] noise = new byte[8192];
        new Random(7).nextBytes(noise);
        Files.write(db(), noise);
        PortfolioPriceCsvScheduler scheduler = scheduler(db(), csv(), "AAA", firstRound());

        assertDoesNotThrow(scheduler::scheduledExport);
        assertTrue(Files.readString(csv()).contains("AAA,123.4567,"));
        assertDoesNotThrow(scheduler::scheduledExport);
        assertEquals(1, lines(output, "WARN", "Ledger price write failed"));
        assertArrayEquals(noise, Files.readAllBytes(db()));

        LedgerTestDatabases.copy(sample, db());
        scheduler.scheduledExport();
        assertEquals(List.of(123.4567, T1.toString()), LedgerTestDatabases.prices(db()).get("AAA"));
        assertEquals(1, lines(output, "INFO", "Ledger price write resumed"));
        assertEquals(1, lines(output, "WARN", "Ledger price write failed"));
    }

    @Test
    @DisplayName("AC-13：CSV 寫不進去（路徑是資料夾）→ 資料庫仍然寫入")
    void csvFailureDoesNotStopTheDatabase(CapturedOutput output) throws Exception {
        Path db = ledger();
        Path folder = Files.createDirectories(dir.resolve("csv-is-a-folder"));
        assertDoesNotThrow(scheduler(db, folder, "AAA", firstRound())::scheduledExport);
        assertTrue(Files.isDirectory(folder));
        assertTrue(lines(output, "WARN", "Cannot export current prices") >= 1);
        assertEquals(List.of(123.4567, T1.toString()), LedgerTestDatabases.prices(db).get("AAA"));
        assertEquals(List.of(7.0, T1.toString()), LedgerTestDatabases.prices(db).get("CCC"));
    }

    @Test
    @DisplayName("排程方法不讓任何例外傳出去（報價快取出錯時也一樣）")
    void neverThrows() throws Exception {
        PortfolioPriceCsvScheduler scheduler = scheduler(ledger(), csv(), "AAA", firstRound());
        StockPriceProvider broken = mock(StockPriceProvider.class);
        when(broken.snapshot()).thenThrow(new IllegalStateException("broken"));
        PortfolioPriceCsvScheduler failing = new PortfolioPriceCsvScheduler(broken,
                new StockSymbolFileLoader(dir.resolve("stock-symbols.txt").toString()),
                dir.resolve("portfolio-now.xlsx").toString(), csv().toString(), new LedgerDatabase(db().toString()));
        assertDoesNotThrow(failing::scheduledExport);
        assertDoesNotThrow(scheduler::scheduledExport);
        Map<String, List<Object>> prices = new LinkedHashMap<>(LedgerTestDatabases.prices(db()));
        assertEquals(Arrays.asList(123.4567, T1.toString()), prices.get("AAA"));
    }
}
