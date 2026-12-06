package idv.anlick.stock.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import idv.anlick.stock.service.ledger.LedgerApi;
import idv.anlick.stock.service.ledger.LedgerBackup;
import idv.anlick.stock.service.ledger.LedgerCalculator;
import idv.anlick.stock.service.ledger.LedgerData;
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
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 排除交易試算 {@code POST /api/ledger/what-if}（規格 20261206-what-if AC-1～AC-9、AC-11）。
 * 全部離線：MockMvc、暫存資料夾裡的虛構範例帳本（{@link LedgerTestDatabases#sample}）、固定時鐘。
 * 每一次試算請求之後都檢查資料庫不變（位元組、內容、revision、資料夾裡的檔案、備份）。
 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerWhatIfTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-04T01:00:30Z"), ZoneOffset.UTC);
    private static final double DELTA = 1e-6;
    private static final double AVG = 1601.6 / 150;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String WHAT_IF = "/api/ledger/what-if";
    private static final String FORMAT = "內容要是 {\"exclude\": [seq, …]}，seq 是 1 以上的整數";
    /** log 不能出現的 Ticker 與金額（規格「log 檢查」）。 */
    private static final List<String> SECRETS = List.of("AAA", "BBB", "CCC", "8707.849", "9877.849", "9828.449");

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

    // ---- 請求 ----

    /** 同一個資料庫共用一個 controller（log 只記一次的狀態在 controller 裡）。 */
    private final Map<Path, MockMvc> servers = new HashMap<>();

    private MockMvc mvc(Path db) {
        return servers.computeIfAbsent(db, path -> {
            LedgerDatabase database = new LedgerDatabase(path.toString());
            return server(database, new LedgerApi(database, dir.resolve("portfolio-now.xlsx").toString(), CLOCK));
        });
    }

    private MockMvc server(LedgerDatabase database, LedgerApi api) {
        LedgerEditor editor = new LedgerEditor(database,
                new LedgerBackup(database, dir.resolve("backups").toString(), 30, CLOCK), CLOCK);
        LedgerExporter exporter = new LedgerExporter(api, dir.resolve("portfolio-now.xlsx").toString(),
                dir.resolve("reports").toString(), CLOCK);
        return MockMvcBuilders.standaloneSetup(new LedgerWebController(api, editor, exporter,
                dir.resolve("reports").toString())).addFilters(new LocalOnlyFilter()).build();
    }

    private static MockHttpServletResponse send(MockMvc mvc, String path, String body) throws Exception {
        return mvc.perform(post(path).header("Host", "localhost:8080").header("Origin", "http://localhost:8080")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
    }

    private MockHttpServletResponse whatIfResponse(Path db, String body) throws Exception {
        return send(mvc(db), WHAT_IF, body);
    }

    private String getBody(Path db) throws Exception {
        MockHttpServletResponse response = mvc(db).perform(get("/api/ledger").header("Host", "localhost:8080"))
                .andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, response.getStatus(), body);
        return body;
    }

    private JsonNode getLedger(Path db) throws Exception {
        return JSON.readTree(getBody(db));
    }

    /** 試算 200（回應是 JSON、沒有 NaN），而且資料庫不變；回傳整個回應。 */
    private JsonNode whatIfOk(Path db, String body) throws Exception {
        Fingerprint before = fingerprint(db);
        MockHttpServletResponse response = whatIfResponse(db, body);
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, response.getStatus(), text);
        assertEquals("application/json", response.getContentType());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertFalse(text.contains("NaN") || text.contains("Infinity"), text);
        before.assertUnchanged(fingerprint(db));
        return JSON.readTree(text);
    }

    /** 只要 whatIf 的部分。 */
    private JsonNode trial(Path db, String exclude) throws Exception {
        return whatIfOk(db, "{\"exclude\":" + exclude + "}").get("whatIf");
    }

    /** 錯誤的狀態碼與 error（回應只有 error 一個鍵），資料庫不變。 */
    private String fails(Path db, int status, String body) throws Exception {
        Fingerprint before = fingerprint(db);
        MockHttpServletResponse response = whatIfResponse(db, body);
        assertEquals(status, response.getStatus(), body);
        assertEquals("application/json", response.getContentType());
        JsonNode json = JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(1, json.size(), json.toString());
        before.assertUnchanged(fingerprint(db));
        return json.get("error").asText();
    }

    // ---- 資料庫不變 ----

    /** 資料庫的位元組與內容（含 meta 的 revision）、資料夾裡的檔案、備份資料夾。 */
    private record Fingerprint(byte[] bytes, Map<String, List<List<Object>>> dump, List<String> files,
                               List<String> backups) {

        void assertUnchanged(Fingerprint after) {
            assertArrayEquals(bytes, after.bytes(), "資料庫的位元組要不變");
            assertEquals(dump, after.dump(), "資料庫的內容（含 revision）要不變");
            assertEquals(files, after.files(), "資料夾裡不能多出檔案");
            assertEquals(backups, after.backups(), "不能有新的備份");
        }
    }

    private Fingerprint fingerprint(Path db) throws Exception {
        if (!Files.exists(db)) {
            return new Fingerprint(new byte[0], Map.of(), List.of(), list(dir.resolve("backups")));
        }
        return new Fingerprint(Files.readAllBytes(db), LedgerTestDatabases.dump(db), list(db.getParent()),
                list(dir.resolve("backups")));
    }

    private static List<String> list(Path folder) throws Exception {
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(folder)) {
            return files.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    // ---- 小工具 ----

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

    private static void numbers(JsonNode node, Object... fieldsAndValues) {
        for (int i = 0; i < fieldsAndValues.length; i += 2) {
            number(((Number) fieldsAndValues[i + 1]).doubleValue(), node, (String) fieldsAndValues[i]);
        }
    }

    private static void affected(JsonNode trial, String expected) {
        assertEquals(expected, trial.get("affected").toString());
    }

    private static void assertNoSecrets(CapturedOutput output) {
        for (String secret : SECRETS) {
            assertFalse(output.getAll().contains(secret), secret);
        }
    }

    private static List<String> keys(JsonNode node) {
        List<String> keys = new ArrayList<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    // ---- AC-1 ----

    @Test
    @DisplayName("AC-1：排除買入 [3] → AAA 40 股、均價 10.01；現金多了買入花的 600.6；後面賣出的已實現損益跟著變")
    void excludeBuy(CapturedOutput output) throws Exception {
        Path db = copySample();
        JsonNode response = whatIfOk(db, "{\"exclude\":[3]}");
        JsonNode trial = response.get("whatIf");
        assertEquals(List.of("excluded", "ignored", "dashboard", "holdings", "missingPrices", "oversold", "affected"),
                keys(trial));
        assertEquals("[3]", trial.get("excluded").toString());
        assertEquals("[]", trial.get("ignored").toString());
        assertEquals("[]", trial.get("oversold").toString());
        assertEquals("[]", trial.get("missingPrices").toString());
        affected(trial, "[{\"ticker\":\"AAA\",\"excluded\":1,\"oversold\":false}]");

        JsonNode dashboard = trial.get("dashboard");
        assertEquals(keys(response.get("dashboard")), keys(dashboard));
        numbers(dashboard, "marketValue", 520, "cash", 9308.449, "totalUsd", 9828.449, "netDeposits", 9500,
                "totalProfit", 328.449, "totalReturn", 328.449 / 9500, "unrealized", 119.6, "realized", 199.159,
                "dividends", 6.3, "totalTwd", 314510.368, "effectiveRate", 32);

        JsonNode holdings = trial.get("holdings");
        assertEquals(2, holdings.size());
        assertEquals(keys(response.get("holdings").get(0)), keys(holdings.get(0)));
        assertEquals(20, keys(holdings.get(0)).size());
        JsonNode aaa = holdings.get(0);
        assertEquals("AAA", aaa.get("ticker").asText());
        numbers(aaa, "shares", 40, "averageCost", 10.01, "price", 13, "costBasis", 400.4, "marketValue", 520,
                "unrealized", 119.6, "netUnrealized", 119.08, "unrealizedReturn", 119.6 / 400.4, "realized", 178.6,
                "dividends", 6.3, "totalProfit", 304.5, "allocation", 1, "allocationGap", 0.4, "marketValueTwd", 16640);
        JsonNode actualAaa = find(response.get("holdings"), "AAA");
        for (String field : List.of("exchange", "name", "strategy", "targetAllocation", "note")) {
            assertEquals(actualAaa.get(field), aaa.get(field), field);
        }
        JsonNode bbb = holdings.get(1);
        assertEquals("BBB", bbb.get("ticker").asText());
        numbers(bbb, "shares", 0, "price", 21, "marketValue", 0, "realized", 20.559, "totalProfit", 20.559,
                "allocation", 0, "allocationGap", -0.4);

        // 最上層照實際
        number(9877.849, response.get("dashboard"), "totalUsd");
        number(90, find(response.get("holdings"), "AAA"), "shares");
        assertNoSecrets(output);
    }

    // ---- AC-2 ----

    @Test
    @DisplayName("AC-2：排除賣出 [4] → AAA 留著 150 股照現價算市值、賣得的錢不進現金、那筆已實現損益不算")
    void excludeSell() throws Exception {
        Path db = copySample();
        JsonNode trial = trial(db, "[4]");
        numbers(find(trial.get("holdings"), "AAA"), "shares", 150, "averageCost", AVG, "costBasis", 1601.6,
                "marketValue", 1950, "unrealized", 348.4, "realized", 0, "dividends", 6.3, "totalProfit", 354.7);
        numbers(trial.get("dashboard"), "marketValue", 1950, "cash", 7928.649, "totalUsd", 9878.649,
                "totalProfit", 378.649, "unrealized", 348.4, "realized", 20.559);
        affected(trial, "[{\"ticker\":\"AAA\",\"excluded\":1,\"oversold\":false}]");
        assertEquals("[]", trial.get("oversold").toString());
    }

    // ---- AC-3 ----

    @Test
    @DisplayName("AC-3：排除出金 [7] → 現金、總資產、累計淨投入一起變，總損益不變；排除入金 [1] → 現金與總資產變負的")
    void excludeDepositAndWithdraw() throws Exception {
        Path db = copySample();
        JsonNode response = whatIfOk(db, "{\"exclude\":[7]}");
        JsonNode trial = response.get("whatIf");
        JsonNode actual = response.get("dashboard");
        numbers(trial.get("dashboard"), "cash", 9207.849, "totalUsd", 10377.849, "netDeposits", 10000,
                "totalProfit", 377.849, "totalReturn", 0.0377849);
        for (String field : List.of("marketValue", "unrealized", "realized", "dividends", "totalProfit")) {
            number(actual.get(field).asDouble(), trial.get("dashboard"), field);
        }
        assertEquals(response.get("holdings"), trial.get("holdings"));
        affected(trial, "[]");

        trial = trial(db, "[1]");
        numbers(trial.get("dashboard"), "cash", -1292.151, "totalUsd", -122.151, "netDeposits", -500,
                "totalProfit", 377.849, "totalReturn", -0.755698, "totalTwd", -3908.832);
        affected(trial, "[]");
    }

    // ---- AC-4 ----

    @Test
    @DisplayName("AC-4：排除股息 [5] → 現金與股息淨額少了 6.3；排除 FEE、TAX、INTEREST → 只有現金變")
    void otherTypes() throws Exception {
        Path db = copySample();
        JsonNode trial = trial(db, "[5]");
        numbers(trial.get("dashboard"), "cash", 8701.549, "totalUsd", 9871.549, "totalProfit", 371.549,
                "dividends", 0);
        numbers(find(trial.get("holdings"), "AAA"), "dividends", 0, "totalProfit", 347.6);
        affected(trial, "[{\"ticker\":\"AAA\",\"excluded\":1,\"oversold\":false}]");

        JsonNode response = whatIfOk(db, "{\"exclude\":[8, 9, 10]}");
        trial = response.get("whatIf");
        numbers(trial.get("dashboard"), "cash", 8714.349, "totalUsd", 9884.349, "totalProfit", 384.349);
        assertEquals(response.get("holdings"), trial.get("holdings"));
        affected(trial, "[]");
        assertEquals("[8,9,10]", trial.get("excluded").toString());
    }

    // ---- AC-5 ----

    @Test
    @DisplayName("AC-5：排除買入 [2] → 後面的賣出超賣照樣算（AAA −10 股、市值 −130）；oversold 列出 seq 4；實際的 check 不變")
    void oversold() throws Exception {
        Path db = copySample();
        JsonNode response = whatIfOk(db, "{\"exclude\":[2]}");
        JsonNode trial = response.get("whatIf");
        assertEquals("[4]", trial.get("oversold").toString());
        affected(trial, "[{\"ticker\":\"AAA\",\"excluded\":1,\"oversold\":true}]");
        JsonNode aaa = find(trial.get("holdings"), "AAA");
        numbers(aaa, "shares", -10, "averageCost", 0, "marketValue", -130, "realized", 58.48, "dividends", 6.3);
        numbers(trial.get("dashboard"), "cash", 9708.849, "marketValue", -130, "totalUsd", 9578.849,
                "totalProfit", 78.849);
        assertEquals(4, response.get("transactions").get(3).get("seq").asInt());
        isNull(response.get("transactions").get(3), "check");

        // CCC 不在股票清單：超賣照樣列出，但沒有受影響的股票
        response = whatIfOk(db, "{\"exclude\":[11]}");
        trial = response.get("whatIf");
        assertEquals("[12]", trial.get("oversold").toString());
        affected(trial, "[]");
        numbers(trial.get("dashboard"), "cash", 8757.899, "totalUsd", 9927.899);
        assertEquals(response.get("holdings"), trial.get("holdings"));
    }

    @Test
    @DisplayName("AC-5：實際就超賣的列（網頁寫入 allowOversell 的 seq 14）不列在 oversold")
    void alreadyOversold() throws Exception {
        Path db = copySample();
        MockHttpServletResponse saved = send(mvc(db), "/api/ledger/edit", "{\"revision\":0,\"table\":\"transactions\","
                + "\"action\":\"add\",\"row\":{\"date\":\"2026-03-06\",\"type\":\"SELL\",\"ticker\":\"BBB\","
                + "\"shares\":1,\"price\":20,\"fee\":0},\"allowOversell\":true}");
        assertEquals(200, saved.getStatus(), saved.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(14, JSON.readTree(saved.getContentAsString(StandardCharsets.UTF_8)).get("seq").asInt());
        JsonNode added = getLedger(db).get("transactions").get(13);
        assertEquals(14, added.get("seq").asInt());
        assertEquals(LedgerCalculator.OVERSOLD, added.get("check").asText());

        assertEquals("[]", trial(db, "[3]").get("oversold").toString());
        JsonNode trial = trial(db, "[6]");
        assertEquals("[13]", trial.get("oversold").toString());
        affected(trial, "[{\"ticker\":\"BBB\",\"excluded\":1,\"oversold\":true}]");
    }

    // ---- AC-6 ----

    @Test
    @DisplayName("AC-6：重複與不存在的 seq → excluded 由小到大不重複、ignored 列出不存在的；排除兩筆時 affected 是 2")
    void listHandling() throws Exception {
        Path db = copySample();
        JsonNode trial = trial(db, "[4, 3, 3, 99]");
        assertEquals("[3,4]", trial.get("excluded").toString());
        assertEquals("[99]", trial.get("ignored").toString());
        numbers(find(trial.get("holdings"), "AAA"), "shares", 100, "averageCost", 10.01, "costBasis", 1001,
                "marketValue", 1300, "unrealized", 299, "realized", 0);
        numbers(trial.get("dashboard"), "cash", 8529.249, "totalUsd", 9829.249, "realized", 20.559);
        affected(trial, "[{\"ticker\":\"AAA\",\"excluded\":2,\"oversold\":false}]");
    }

    @Test
    @DisplayName("AC-6：空清單與只有不存在的 seq → 試算等於實際；全部排除 → 全部是 0")
    void emptyAndAll() throws Exception {
        Path db = copySample();
        for (String exclude : List.of("[]", "[99]")) {
            JsonNode response = whatIfOk(db, "{\"exclude\":" + exclude + "}");
            JsonNode trial = response.get("whatIf");
            assertEquals("[]", trial.get("excluded").toString());
            assertEquals("[]".equals(exclude) ? "[]" : "[99]", trial.get("ignored").toString());
            assertEquals("[]", trial.get("oversold").toString());
            assertEquals("[]", trial.get("affected").toString());
            assertEquals("[]", trial.get("missingPrices").toString());
            assertEquals(response.get("dashboard"), trial.get("dashboard"), exclude);
            assertEquals(response.get("holdings"), trial.get("holdings"), exclude);
        }

        StringBuilder all = new StringBuilder("[1");
        for (int seq = 2; seq <= 13; seq++) {
            all.append(',').append(seq);
        }
        JsonNode trial = trial(db, all.append(']').toString());
        for (String field : List.of("marketValue", "cash", "totalUsd", "netDeposits", "totalProfit", "totalReturn",
                "unrealized", "realized", "dividends", "totalTwd")) {
            number(0, trial.get("dashboard"), field);
        }
        trial.get("holdings").forEach(holding -> number(0, holding, "shares"));
        assertEquals("[]", trial.get("oversold").toString());
        assertEquals(13, trial.get("excluded").size());
    }

    // ---- AC-7 ----

    @Test
    @DisplayName("AC-7：BBB 沒有手動價格也沒有即時價格 → 實際 0 股沒問題；排除賣出 [13] 後試算才沒有現價，市值相關數字是 null")
    void missingPriceOnlyInTrial() throws Exception {
        Path db = copySample();
        LedgerTestDatabases.execute(db, "UPDATE stocks SET manual_price = NULL WHERE ticker = 'BBB'",
                "DELETE FROM prices WHERE ticker = 'BBB'");
        JsonNode actual = getLedger(db);
        assertEquals("[]", actual.get("missingPrices").toString());
        number(9877.849, actual.get("dashboard"), "totalUsd");

        JsonNode response = whatIfOk(db, "{\"exclude\":[13]}");
        JsonNode trial = response.get("whatIf");
        assertEquals("[\"BBB\"]", trial.get("missingPrices").toString());
        JsonNode dashboard = trial.get("dashboard");
        for (String field : List.of("marketValue", "totalUsd", "totalProfit", "totalReturn", "unrealized", "totalTwd")) {
            isNull(dashboard, field);
        }
        numbers(dashboard, "cash", 8477.08, "netDeposits", 9500, "realized", 138.56, "dividends", 6.3);
        JsonNode bbb = find(trial.get("holdings"), "BBB");
        number(10.5, bbb, "shares");
        isNull(bbb, "price");
        isNull(bbb, "marketValue");
        assertEquals("[]", response.get("missingPrices").toString());
        number(9877.849, response.get("dashboard"), "totalUsd");
    }

    // ---- AC-8 ----

    @Test
    @DisplayName("AC-8：試算回應去掉 whatIf 等於 GET（鍵的順序也相同），whatIf 是最後一個鍵；GET 沒有 whatIf，試算前後的 GET 相同")
    void sameSnapshotAndNoState(CapturedOutput output) throws Exception {
        Path db = copySample();
        String first = getBody(db);
        assertFalse(JSON.readTree(first).has("whatIf"));

        JsonNode response = whatIfOk(db, "{\"exclude\":[3]}");
        List<String> keys = keys(response);
        assertEquals("whatIf", keys.get(keys.size() - 1));
        ObjectNode withoutTrial = ((ObjectNode) response).deepCopy();
        withoutTrial.remove("whatIf");
        assertEquals(JSON.writeValueAsString(JSON.readTree(first)), JSON.writeValueAsString(withoutTrial));

        String second = getBody(db);
        assertEquals(first, second);
        assertFalse(JSON.readTree(second).has("whatIf"));

        // 成功的請求不記 log
        assertFalse(output.getAll().contains("Ledger API"), output.getAll());
        assertNoSecrets(output);
    }

    @Test
    @DisplayName("AC-8：失敗之後第一次成功的試算照 LedgerProblemLog 記一次恢復（同 GET）；之後的成功不再記")
    void resumedLog(CapturedOutput output) throws Exception {
        Path db = copySample();
        LedgerTestDatabases.toVersion(db, 5);
        fails(db, 503, "{\"exclude\":[3]}");
        fails(db, 503, "{\"exclude\":[3]}");
        LedgerTestDatabases.toVersion(db, 3);
        whatIfOk(db, "{\"exclude\":[3]}");
        whatIfOk(db, "{\"exclude\":[4]}");
        List<String> lines = output.getAll().lines().filter(line -> line.contains("Ledger API")).toList();
        assertEquals(2, lines.size(), lines.toString());
        assertTrue(lines.get(0).contains("WARN") && lines.get(0).contains("Ledger API failed"), lines.get(0));
        assertTrue(lines.get(1).contains("INFO") && lines.get(1).contains("Ledger API resumed"), lines.get(1));
        assertNoSecrets(output);
    }

    // ---- AC-9 ----

    @Test
    @DisplayName("AC-9：格式錯誤 → 400，回應只有 error、不含請求內容；資料庫不變")
    void badRequests(CapturedOutput output) throws Exception {
        Path db = copySample();
        for (String body : List.of("{}", "{\"exclude\":3}", "{\"exclude\":null}", "{\"exclude\":[\"3\"]}",
                "{\"exclude\":[3.5]}", "{\"exclude\":[3.0]}", "{\"exclude\":[0]}", "{\"exclude\":[-1]}",
                "{\"exclude\":[2147483648]}", "{\"exclude\":[3],\"revision\":1}", "{\"exclude\":[3,{}]}",
                "{\"exclude\":[[3]]}", "{\"exclude\":[true]}", "{\"exclude\":{\"seq\":3}}",
                "{\"exclude\":[99999999999999999999]}")) {
            assertEquals(FORMAT, fails(db, 400, body), body);
        }
        assertEquals("內容要是 JSON 物件", fails(db, 400, "[3]"));
        for (String body : List.of("{\"exclude\":[3],\"exclude\":[4]}", "{\"exclude\":[3]} x", "not json")) {
            assertEquals("內容不是正確的 JSON", fails(db, 400, body), body);
        }
        StringBuilder big = new StringBuilder("{\"exclude\":[1");
        while (big.length() <= LedgerWebController.MAX_BODY) {
            big.append(",1");
        }
        assertEquals("內容太大", fails(db, 400, big.append("]}").toString()));
        // 格式錯誤不記 log
        assertFalse(output.getAll().contains("Ledger API"), output.getAll());
    }

    // ---- AC-11 ----

    @Test
    @DisplayName("AC-11：資料庫不存在 → 503，訊息和 GET 相同，不建立任何檔案；版本 5 → 503，檔案位元組不變")
    void databaseProblems(CapturedOutput output) throws Exception {
        Path missing = dir.resolve("nothing/data/portfolio-ledger.db");
        MockHttpServletResponse read = mvc(missing).perform(get("/api/ledger").header("Host", "localhost:8080"))
                .andReturn().getResponse();
        assertEquals(503, read.getStatus());
        String getError = JSON.readTree(read.getContentAsString(StandardCharsets.UTF_8)).get("error").asText();
        assertEquals(getError, fails(missing, 503, "{\"exclude\":[3]}"));
        assertTrue(getError.contains("請先執行 ledger-import.bat"), getError);
        assertFalse(Files.exists(dir.resolve("nothing")));
        assertFalse(output.getAll().contains("Ledger API"), output.getAll());

        Path db = copySample();
        LedgerTestDatabases.toVersion(db, 5);
        byte[] bytes = Files.readAllBytes(db);
        String error = fails(db, 503, "{\"exclude\":[3]}");
        assertTrue(error.contains("版本是 5"), error);
        assertArrayEquals(bytes, Files.readAllBytes(db));
    }

    @Test
    @DisplayName("AC-11：計算時丟出 RuntimeException → 503 UNEXPECTED；連續兩次只有一行 WARN、只有例外的類別；資料庫不變")
    void unexpected(CapturedOutput output) throws Exception {
        Path db = copySample();
        LedgerDatabase database = new LedgerDatabase(db.toString());
        LedgerApi api = new LedgerApi(database, dir.resolve("portfolio-now.xlsx").toString(), CLOCK) {
            @Override
            protected LedgerCalculator.Result calculate(LedgerData data, Map<String, Double> livePrices) {
                throw new IllegalStateException("AAA 9828.449");
            }
        };
        servers.put(db, server(database, api));
        for (int i = 0; i < 2; i++) {
            Fingerprint before = fingerprint(db);
            MockHttpServletResponse response = whatIfResponse(db, "{\"exclude\":[3]}");
            assertEquals(503, response.getStatus());
            assertEquals("{\"error\":\"" + LedgerWebController.UNEXPECTED + "\"}",
                    response.getContentAsString(StandardCharsets.UTF_8));
            before.assertUnchanged(fingerprint(db));
        }
        List<String> warnings = output.getAll().lines().filter(line -> line.contains("WARN")).toList();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("IllegalStateException"), warnings.get(0));
        assertNoSecrets(output);
    }

    @Test
    @DisplayName("試算只用計算替身那一個方法：實際與試算各算一次，試算拿到的交易少了排除的列、順序不變")
    void usesTheSameCalculation() throws Exception {
        Path db = copySample();
        List<List<String>> calls = new ArrayList<>();
        LedgerDatabase database = new LedgerDatabase(db.toString());
        LedgerApi api = new LedgerApi(database, dir.resolve("portfolio-now.xlsx").toString(), CLOCK) {
            @Override
            protected LedgerCalculator.Result calculate(LedgerData data, Map<String, Double> livePrices) {
                calls.add(data.transactions().stream().map(row -> row.date().toString()).toList());
                return super.calculate(data, livePrices);
            }
        };
        servers.put(db, server(database, api));
        whatIfOk(db, "{\"exclude\":[13, 1, 7]}");
        assertEquals(2, calls.size());
        assertEquals(13, calls.get(0).size());
        List<String> expected = new ArrayList<>(calls.get(0));
        for (int index : new int[]{12, 6, 0}) {
            expected.remove(index);
        }
        assertEquals(expected, calls.get(1));
    }
}
