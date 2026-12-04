package idv.anlick.stock.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import idv.anlick.stock.service.ledger.LedgerApi;
import idv.anlick.stock.service.ledger.LedgerBackup;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerEditor;
import idv.anlick.stock.service.ledger.LedgerExporter;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 帳本資料介面 {@code GET /api/ledger}（規格 2a AC-5～AC-9、AC-14 的讀取部分）。
 * 全部離線：MockMvc、暫存資料夾裡的虛構帳本、固定時鐘。
 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerApiTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-04T01:00:30Z"), ZoneOffset.UTC);
    private static final double DELTA = 1e-6;
    private static final double AVG = 10.677333333;
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    static Path shared;
    private static Path sample;

    @TempDir
    Path dir;

    @BeforeAll
    static void createSample() throws Exception {
        sample = LedgerTestDatabases.sample(shared);
    }

    private Path copySample() throws Exception {
        return LedgerTestDatabases.copy(sample, dir.resolve("data/portfolio-ledger.db"));
    }

    /** 同一個測試裡同一個資料庫共用一個 controller（log 只記一次的狀態在 controller 裡）。 */
    private final Map<Path, MockMvc> servers = new HashMap<>();

    private MockHttpServletResponse request(Path db) throws Exception {
        MockMvc mvc = servers.computeIfAbsent(db, path -> {
            LedgerDatabase database = new LedgerDatabase(path.toString());
            LedgerApi api = new LedgerApi(database, dir.resolve("portfolio-now.xlsx").toString(), CLOCK);
            LedgerEditor editor = new LedgerEditor(database,
                    new LedgerBackup(database, dir.resolve("backups").toString(), 30, CLOCK), CLOCK);
            LedgerExporter exporter = new LedgerExporter(api, dir.resolve("portfolio-now.xlsx").toString(),
                    dir.resolve("reports").toString(), CLOCK);
            return MockMvcBuilders.standaloneSetup(new LedgerWebController(api, editor, exporter,
                    dir.resolve("reports").toString())).addFilters(new LocalOnlyFilter()).build();
        });
        return mvc.perform(get("/api/ledger").header("Host", "localhost:8080")).andReturn().getResponse();
    }

    private JsonNode ok(Path db) throws Exception {
        MockHttpServletResponse response = request(db);
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, response.getStatus(), body);
        assertEquals("application/json", response.getContentType());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertFalse(body.contains("NaN") || body.contains("Infinity"), body);
        return JSON.readTree(body);
    }

    private String unavailable(Path db) throws Exception {
        MockHttpServletResponse response = request(db);
        assertEquals(503, response.getStatus());
        JsonNode json = JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(1, json.size());
        return json.get("error").asText();
    }

    private static void number(double expected, JsonNode node, String field) {
        assertTrue(node.get(field).isNumber(), field + "：" + node.get(field));
        assertEquals(expected, node.get(field).asDouble(), DELTA, field);
    }

    private static void isNull(JsonNode node, String field) {
        assertTrue(node.has(field) && node.get(field).isNull(), field + "：" + node.get(field));
    }

    private static JsonNode find(JsonNode array, String ticker) {
        for (JsonNode node : array) {
            if (ticker.equals(node.get("ticker").asText())) {
                return node;
            }
        }
        throw new AssertionError("沒有 " + ticker);
    }

    // ---- AC-5 ----

    /** 階段 1 共同範例表：股數變動、交易前股數、交易前均價、交易後均價、交易後股數、已實現損益、現金流；null 是空白。 */
    private static final Double[][] TRANSACTIONS = {
            {0.0, 0.0, 0.0, null, 0.0, 0.0, 10000.0},
            {100.0, 0.0, 0.0, 10.01, 100.0, 0.0, -1001.0},
            {50.0, 100.0, 10.01, AVG, 150.0, 0.0, -600.6},
            {-60.0, 150.0, AVG, AVG, 90.0, 138.56, 779.2},
            {0.0, 90.0, AVG, AVG, 90.0, 0.0, 6.3},
            {10.5, 0.0, 0.0, 20.02, 10.5, 0.0, -210.21},
            {0.0, null, null, null, null, 0.0, -500.0},
            {0.0, null, null, null, null, 0.0, -5.0},
            {0.0, null, null, null, null, 0.0, -3.0},
            {0.0, null, null, null, null, 0.0, 1.5},
            {10.0, 0.0, 0.0, 5.005, 10.0, 0.0, -50.05},
            {-10.0, 10.0, 5.005, 0.0, 0.0, 9.89, 59.94},
            {-10.5, 10.5, 20.02, 0.0, 0.0, 20.559, 230.769}};

    @Test
    @DisplayName("AC-5、AC-9：範例帳本的全部欄位，數字和階段 1 相同；log 沒有金額")
    void sampleLedger(CapturedOutput output) throws Exception {
        Path db = copySample();
        JsonNode json = ok(db);

        assertEquals("2026-12-04T01:00:30Z", json.get("generatedAt").asText());
        JsonNode source = json.get("source");
        assertEquals("2026-12-03T01:15:30Z", source.get("importedAt").asText());
        assertEquals("portfolio-now.xlsx", source.get("sourceFile").asText());
        assertEquals(LedgerTestDatabases.query(db, "SELECT value FROM meta WHERE name = 'source_modified'"),
                source.get("sourceModified").asText());

        JsonNode transactions = json.get("transactions");
        assertEquals(13, transactions.size());
        List<String> types = new ArrayList<>();
        transactions.forEach(row -> types.add(row.get("type").asText()));
        assertEquals(List.of("DEPOSIT", "BUY", "BUY", "SELL", "DIVIDEND", "BUY", "WITHDRAW", "FEE", "TAX", "INTEREST",
                "BUY", "SELL", "SELL"), types);
        String[] computed = {"sharesChange", "sharesBefore", "averageBefore", "averageAfter", "sharesAfter", "realized",
                "cashFlow"};
        for (int i = 0; i < TRANSACTIONS.length; i++) {
            for (int c = 0; c < computed.length; c++) {
                if (TRANSACTIONS[i][c] == null) {
                    isNull(transactions.get(i), computed[c]);
                } else {
                    number(TRANSACTIONS[i][c], transactions.get(i), computed[c]);
                }
            }
            isNull(transactions.get(i), "check");
        }
        // 活頁簿第 9 列、第 12 列
        number(138.56, transactions.get(3), "realized");
        number(779.2, transactions.get(3), "cashFlow");
        number(AVG, transactions.get(3), "averageBefore");
        isNull(transactions.get(6), "sharesBefore");
        assertEquals("2026-01-05", transactions.get(1).get("date").asText());
        assertTrue(transactions.get(1).get("orderId").isTextual());
        assertEquals("00123", transactions.get(1).get("orderId").asText());
        isNull(transactions.get(0), "ticker");
        isNull(transactions.get(0), "shares");
        number(10000, transactions.get(0), "amount");

        JsonNode holdings = json.get("holdings");
        assertEquals(2, holdings.size());
        assertEquals("AAA", holdings.get(0).get("ticker").asText());
        assertEquals("BBB", holdings.get(1).get("ticker").asText());
        String[] fields = {"shares", "averageCost", "price", "costBasis", "marketValue", "unrealized", "netUnrealized",
                "unrealizedReturn", "realized", "dividends", "totalProfit", "allocation", "allocationGap",
                "marketValueTwd"};
        double[][] expected = {
                {90, AVG, 13, 960.96, 1170, 209.04, 207.87, 0.217532468, 138.56, 6.3, 353.9, 1, 0.4, 37440},
                {0, 0, 21, 0, 0, 0, 0, 0, 20.559, 0, 20.559, 0, -0.4, 0}};
        for (int h = 0; h < 2; h++) {
            for (int f = 0; f < fields.length; f++) {
                number(expected[h][f], holdings.get(h), fields[f]);
            }
        }
        number(0.6, holdings.get(0), "targetAllocation");
        isNull(holdings.get(0), "exchange");
        isNull(holdings.get(0), "note");

        JsonNode dashboard = json.get("dashboard");
        Map<String, Double> totals = Map.ofEntries(Map.entry("marketValue", 1170.0), Map.entry("cash", 8707.849),
                Map.entry("totalUsd", 9877.849), Map.entry("netDeposits", 9500.0), Map.entry("totalProfit", 377.849),
                Map.entry("totalReturn", 0.039773579), Map.entry("unrealized", 209.04),
                Map.entry("realized", 159.119), Map.entry("dividends", 6.3), Map.entry("effectiveRate", 32.0),
                Map.entry("totalTwd", 316091.168));
        totals.forEach((field, value) -> number(value, dashboard, field));
        number(32, json, "effectiveRate");

        JsonNode cashFlow = json.get("cashFlow");
        assertEquals(24, cashFlow.size());
        assertEquals("2026-01", cashFlow.get(0).get("month").asText());
        assertEquals("2027-12", cashFlow.get(23).get("month").asText());
        String[] flowFields = {"deposits", "withdrawals", "buys", "sells", "dividends", "costs", "net", "cumulative"};
        double[][] flows = {{10000, 0, 1601.6, 779.2, 0, 0, 9177.6, 10000}, {0, 500, 210.21, 0, 6.3, 8, -710.41, 9500},
                {0, 0, 50.05, 290.709, 0, 0, 240.659, 9500}};
        for (int m = 0; m < 3; m++) {
            for (int f = 0; f < flowFields.length; f++) {
                number(flows[m][f], cashFlow.get(m), flowFields[f]);
            }
        }

        JsonNode performance = json.get("performance");
        assertEquals(24, performance.size());
        number(10200, performance.get(0), "endingAssets");
        number(10000, performance.get(0), "netDeposits");
        number(200, performance.get(0), "profit");
        number(0.02, performance.get(0), "monthlyReturn");
        number(10000, performance.get(0), "deposits");
        number(0, performance.get(0), "withdrawals");
        number(10000, performance.get(0), "cumulativeNetDeposits");
        number(9800, performance.get(1), "endingAssets");
        number(-500, performance.get(1), "netDeposits");
        number(100, performance.get(1), "profit");
        number(0.010309278, performance.get(1), "monthlyReturn");
        number(500, performance.get(1), "withdrawals");
        number(9500, performance.get(1), "cumulativeNetDeposits");
        assertEquals("2026-03", performance.get(2).get("month").asText());
        isNull(performance.get(2), "profit");
        isNull(performance.get(2), "endingAssets");
        number(0, performance.get(2), "monthlyReturn");

        JsonNode daily = json.get("dailyAssets");
        assertEquals(3, daily.size());
        assertEquals("2026-02-13", daily.get(0).get("date").asText());
        isNull(daily.get(0), "change");
        isNull(daily.get(0), "changePercent");
        number(50, daily.get(1), "change");
        number(50, daily.get(2), "change");
        number(0.005, daily.get(1), "changePercent");
        number(0.005235602, daily.get(2), "changePercent");
        isNull(daily.get(0), "note");
        isNull(daily.get(0), "totalTwd");
        number(-500, daily.get(1), "note");
        assertTrue(daily.get(2).get("note").isTextual());
        assertEquals("加碼", daily.get(2).get("note").asText());

        JsonNode settings = json.get("settings");
        assertEquals(6, settings.size());
        assertEquals("基準幣別", settings.get(0).get("label").asText());
        assertEquals("USD", settings.get(0).get("value").asText());
        assertEquals("2026-01-01", settings.get(4).get("value").asText());
        number(0.001, settings.get(5), "value");

        JsonNode stocks = json.get("stocks");
        assertEquals(2, stocks.size());
        number(13, stocks.get(0), "livePrice");
        number(13, stocks.get(0), "effectivePrice");
        isNull(stocks.get(0), "manualPrice");
        number(0.6, stocks.get(0), "targetAllocation");
        number(20, stocks.get(1), "livePrice");
        number(21, stocks.get(1), "manualPrice");
        number(21, stocks.get(1), "effectivePrice");
        assertEquals(LedgerTestDatabases.PRICE_TIME, stocks.get(1).get("livePriceUpdatedAt").asText());

        JsonNode prices = json.get("prices");
        assertEquals(2, prices.size());
        assertEquals("AAA", prices.get(0).get("ticker").asText());
        number(13, prices.get(0), "price");
        assertEquals(LedgerTestDatabases.PRICE_TIME, prices.get(0).get("updatedAt").asText());
        assertEquals(LedgerTestDatabases.PRICE_TIME, prices.get(1).get("updatedAt").asText());
        assertEquals(0, json.get("missingPrices").size());
        assertEquals(0, json.get("warnings").size());
        assertFalse(source.get("workbookNewer").asBoolean());

        // 讀完就關：旁邊不會留下 -wal、-shm（重新匯入靠這個判斷資料庫有沒有被使用）
        try (var files = Files.list(db.getParent())) {
            assertEquals(List.of("portfolio-ledger.db"), files.map(path -> path.getFileName().toString()).toList());
        }
        assertNoAmounts(output);
    }

    private static void assertNoAmounts(CapturedOutput output) {
        for (String amount : List.of("138.56", "8707.849", "10.677", "9877.849")) {
            assertFalse(output.getAll().contains(amount), amount);
        }
    }

    // ---- AC-6 ----

    @Test
    @DisplayName("AC-6、AC-9：沒有現價時是 null 不是 0，只列持有中的；手動價格優先")
    void missingPrices(CapturedOutput output) throws Exception {
        Path db = copySample();
        LedgerTestDatabases.execute(db, "DELETE FROM prices WHERE ticker = 'AAA'");
        JsonNode json = ok(db);
        assertEquals("[\"AAA\"]", json.get("missingPrices").toString());
        JsonNode aaa = find(json.get("holdings"), "AAA");
        for (String field : List.of("price", "marketValue", "unrealized", "totalProfit")) {
            isNull(aaa, field);
        }
        number(960.96, aaa, "costBasis");
        number(138.56, aaa, "realized");
        isNull(json.get("dashboard"), "marketValue");
        isNull(json.get("dashboard"), "totalUsd");
        number(8707.849, json.get("dashboard"), "cash");
        isNull(find(json.get("stocks"), "AAA"), "livePrice");
        isNull(find(json.get("stocks"), "AAA"), "effectivePrice");

        db = copySample();
        LedgerTestDatabases.execute(db, "DELETE FROM prices WHERE ticker = 'BBB'");
        json = ok(db);
        number(21, find(json.get("holdings"), "BBB"), "price");
        isNull(find(json.get("stocks"), "BBB"), "livePrice");
        assertEquals(0, json.get("missingPrices").size());

        LedgerTestDatabases.execute(db, "UPDATE stocks SET manual_price = NULL WHERE ticker = 'BBB'");
        json = ok(db);
        isNull(find(json.get("stocks"), "BBB"), "effectivePrice");
        isNull(find(json.get("holdings"), "BBB"), "price");
        number(0, find(json.get("holdings"), "BBB"), "marketValue");
        assertEquals(0, json.get("missingPrices").size());

        assertNoAmounts(output);
    }

    @Test
    @DisplayName("階段 3 AC-13D：期末總資產 2028-06 → cashFlow、performance 各 30 個月，最後一個是 2028-06")
    void monthsFollowData() throws Exception {
        Path db = copySample();
        LedgerTestDatabases.execute(db, "INSERT INTO monthly_assets (seq, month, total_usd) VALUES (3, '2028-06', 9900)");
        JsonNode json = ok(db);
        for (String name : List.of("cashFlow", "performance")) {
            JsonNode months = json.get(name);
            assertEquals(30, months.size(), name);
            assertEquals("2026-01", months.get(0).get("month").asText());
            assertEquals("2028-06", months.get(29).get("month").asText());
        }
        number(9900, json.get("performance").get(29), "endingAssets");
    }

    // ---- AC-7 ----

    @Test
    @DisplayName("AC-7：資料庫不存在 → 503，不會建立資料夾與檔案，也不記 log")
    void missingDatabase(CapturedOutput output) throws Exception {
        Path db = dir.resolve("nothing/data/portfolio-ledger.db");
        String error = unavailable(db);
        assertTrue(error.contains(db.toAbsolutePath().toString()), error);
        assertTrue(error.contains("請先執行 ledger-import.bat"), error);
        assertFalse(Files.exists(dir.resolve("nothing")));
        assertFalse(output.getAll().contains("Ledger API"), output.getAll());
    }

    @Test
    @DisplayName("AC-7：版本 1（階段 1 格式）→ 200、沒有現價；讀完仍是版本 1、仍然沒有 prices 表")
    void version1(CapturedOutput output) throws Exception {
        Path db = copySample();
        LedgerTestDatabases.toVersion1(db);
        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db);

        JsonNode json = ok(db);
        assertEquals(0, json.get("prices").size());
        assertEquals("[\"AAA\"]", json.get("missingPrices").toString());
        number(21, find(json.get("holdings"), "BBB"), "price");

        assertEquals(1, ((Number) LedgerTestDatabases.query(db, "PRAGMA user_version")).intValue());
        assertEquals(0, ((Number) LedgerTestDatabases.query(db,
                "SELECT count(*) FROM sqlite_master WHERE name = 'prices'")).intValue());
        assertEquals("delete", LedgerTestDatabases.query(db, "PRAGMA journal_mode"));
        assertEquals(before, LedgerTestDatabases.dump(db));
        assertNoAmounts(output);
    }

    @Test
    @DisplayName("AC-7、AC-9：版本 5（階段 4 起 4 是認得的版本）與不是 SQLite 的檔 → 503，檔案位元組不變；連續失敗只記一行 WARN")
    void unknownFiles(CapturedOutput output) throws Exception {
        Path db = copySample();
        LedgerTestDatabases.toVersion(db, 5);
        byte[] bytes = Files.readAllBytes(db);
        String error = unavailable(db);
        assertTrue(error.contains("版本是 5"), error);
        assertTrue(error.contains(db.toAbsolutePath().toString()), error);
        assertEquals(error, unavailable(db));
        assertArrayEquals(bytes, Files.readAllBytes(db));
        assertEquals(1, warnings(output));

        Path random = dir.resolve("random/portfolio-ledger.db");
        Files.createDirectories(random.getParent());
        byte[] noise = new byte[8192];
        new Random(42).nextBytes(noise);
        Files.write(random, noise);
        assertTrue(unavailable(random).contains("不是 SQLite"));
        assertArrayEquals(noise, Files.readAllBytes(random));
        try (var files = Files.list(random.getParent())) {
            assertEquals(1, files.count());
        }
        assertEquals(2, warnings(output));
    }

    private static long warnings(CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("WARN") && line.contains("Ledger API failed"))
                .count();
    }

    // ---- AC-8 ----

    @Test
    @DisplayName("AC-8：xlsx 比匯入新超過 1 秒才提醒；不存在時不提醒")
    void workbookNewerThanImport() throws Exception {
        Path db = copySample();
        Instant saved = Instant.parse((String) LedgerTestDatabases.query(db,
                "SELECT value FROM meta WHERE name = 'source_modified'"));
        Path workbook = Files.writeString(dir.resolve("portfolio-now.xlsx"), "not read");

        Files.setLastModifiedTime(workbook, FileTime.from(saved.plus(Duration.ofHours(1))));
        JsonNode json = ok(db);
        assertTrue(json.get("source").get("workbookNewer").asBoolean());
        assertEquals(saved.plus(Duration.ofHours(1)).toString(), json.get("source").get("workbookModified").asText());
        assertEquals(1, json.get("warnings").size());
        String warning = json.get("warnings").get(0).asText();
        assertTrue(warning.contains("重新匯入") && warning.contains("LEDGER_IMPORT_REPLACE=true"), warning);

        Files.setLastModifiedTime(workbook, FileTime.from(saved));
        json = ok(db);
        assertFalse(json.get("source").get("workbookNewer").asBoolean());
        assertEquals(0, json.get("warnings").size());

        Files.delete(workbook);
        json = ok(db);
        assertFalse(json.get("source").get("workbookNewer").asBoolean());
        isNull(json.get("source"), "workbookModified");
        assertEquals(0, json.get("warnings").size());
    }

    // ---- AC-14 ----

    @Test
    @DisplayName("AC-14：別的連線拿著寫入鎖 1 秒：照樣讀得到 commit 前的資料；同時開始的寫入等鎖放開後成功")
    void waitsForTheWriteLock() throws Exception {
        Path db = copySample();
        assertEquals("wal", LedgerTestDatabases.query(db, "PRAGMA journal_mode"));
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db);
                 Statement statement = connection.createStatement()) {
                statement.execute("BEGIN IMMEDIATE");
                statement.executeUpdate("INSERT INTO prices VALUES ('ZZZ', 1, NULL)");
                locked.countDown();
                Thread.sleep(1000);
                statement.execute("COMMIT");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(locked.await(10, TimeUnit.SECONDS));

        JsonNode json = ok(db);
        assertEquals(2, json.get("prices").size());

        long start = System.nanoTime();
        new LedgerDatabase(db.toString()).writePrices(Map.of("CCC", new LedgerDatabase.Price(7, null)));
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        holder.get(10, TimeUnit.SECONDS);
        assertTrue(elapsed < 5000, elapsed + " ms");

        Map<String, List<Object>> prices = LedgerTestDatabases.prices(db);
        assertEquals(Set.of("AAA", "BBB", "CCC", "ZZZ"), prices.keySet());
        assertEquals(List.of(7.0), prices.get("CCC").subList(0, 1));
        assertEquals(4, ok(db).get("prices").size());
    }
}
