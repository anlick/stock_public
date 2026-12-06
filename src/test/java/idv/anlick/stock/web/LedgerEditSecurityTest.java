package idv.anlick.stock.web;

import com.fasterxml.jackson.databind.JsonNode;
import idv.anlick.stock.service.ledger.LedgerApi;
import idv.anlick.stock.service.ledger.LedgerBackup;
import idv.anlick.stock.service.ledger.LedgerCalculator;
import idv.anlick.stock.service.ledger.LedgerData;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerEditor;
import idv.anlick.stock.service.ledger.LedgerExporter;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import idv.anlick.stock.web.LedgerTestServer.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 寫入介面的安全（規格 2b AC-1～AC-4）：Origin、只收 JSON、網址與方法、CORS、防內嵌、非預期的例外。
 * 真的 Tomcat（隨機埠、原始 HTTP）；AC-4 用 MockMvc 換掉計算。全部是虛構的範例帳本。
 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerEditSecurityTest {

    /** 一筆合法的新增（每日總資產）。 */
    private static final String VALID = "{\"revision\":0,\"table\":\"dailyAssets\",\"action\":\"add\","
            + "\"row\":{\"date\":\"2026-02-19\",\"totalUsd\":9650}}";

    @TempDir
    static Path shared;
    private static Path sample;

    @TempDir
    Path dir;
    private LedgerTestServer server;

    @BeforeAll
    static void createSample() throws Exception {
        sample = LedgerTestDatabases.sample(shared);
    }

    @BeforeEach
    void setUp() throws Exception {
        server = new LedgerTestServer(dir, sample);
        server.reset();
    }

    private Map<String, List<List<Object>>> dump() throws Exception {
        return LedgerTestDatabases.dump(server.db());
    }

    private static void noLedgerData(Response response) {
        for (String secret : List.of("TEST-PAGE", "美股帳本", "AAA", "9877")) {
            assertFalse(response.text().contains(secret), secret + "：" + response.text());
        }
    }

    // ---- AC-1 ----

    @Test
    @DisplayName("AC-1：沒有 Origin、null、其他網站、其他埠、https、localhost 與 127.0.0.1 對不上 → 403、資料庫不變")
    void origin() throws Exception {
        server.serve(port -> {
            String host = "localhost:" + port;
            Map<String, List<List<Object>>> before = dump();
            List<String> origins = List.of("Origin: null", "Origin: https://evil.example",
                    "Origin: http://localhost:" + port + ".evil.example", "Origin: http://localhost:" + (port + 1),
                    "Origin: https://localhost:" + port, "Origin: http://127.0.0.1:" + port);
            Response none = LedgerTestServer.send(port, "POST", "/api/ledger/edit", host, VALID,
                    "Content-Type: application/json");
            assertEquals(403, none.status());
            assertTrue(none.json().get("error").isTextual());
            noLedgerData(none);
            for (String origin : origins) {
                Response response = LedgerTestServer.send(port, "POST", "/api/ledger/edit", host, VALID, origin,
                        "Content-Type: application/json");
                assertEquals(403, response.status(), origin);
                noLedgerData(response);
            }
            Response evil = LedgerTestServer.send(port, "POST", "/api/ledger/edit", "evil.example", VALID,
                    "Origin: http://evil.example", "Content-Type: application/json");
            assertEquals(403, evil.status());
            noLedgerData(evil);
            assertEquals(before, dump());

            Response loopback = LedgerTestServer.send(port, "POST", "/api/ledger/edit", "127.0.0.1:" + port, VALID,
                    "Origin: http://127.0.0.1:" + port, "Content-Type: application/json");
            assertEquals(200, loopback.status(), loopback.text());
            assertEquals(1, loopback.json().get("revision").asInt());
        });
    }

    // ---- AC-2 ----

    @Test
    @DisplayName("AC-2：Content-Type 不是 application/json → 415；內容不是正確的請求 → 400；資料庫都不變")
    void jsonOnly() throws Exception {
        server.serve(port -> {
            String host = "localhost:" + port;
            String origin = "Origin: http://" + host;
            Map<String, List<List<Object>>> before = dump();
            for (String type : List.of("Content-Type: text/plain", "Content-Type: application/x-www-form-urlencoded",
                    "Content-Type: multipart/form-data; boundary=x")) {
                Response response = LedgerTestServer.send(port, "POST", "/api/ledger/edit", host, VALID, origin, type);
                assertEquals(415, response.status(), type);
                assertTrue(response.json().get("error").isTextual());
            }
            assertEquals(415, LedgerTestServer.send(port, "POST", "/api/ledger/edit", host, VALID, origin).status());

            for (String body : List.of("abc", "[]",
                    "{\"table\":\"dailyAssets\",\"action\":\"add\",\"row\":{\"date\":\"2026-02-19\"}}",
                    "{\"revision\":0,\"table\":\"dailyAssets\",\"action\":\"add\",\"row\":{\"date\":\"2026-02-19\"},"
                            + "\"foo\":1}",
                    "{\"revision\":0,\"table\":\"transactions\",\"action\":\"update\",\"seq\":4,"
                            + "\"row\":{\"realized\":1}}",
                    "{\"revision\":0,\"table\":\"transactions\",\"action\":\"update\",\"seq\":4,"
                            + "\"row\":{\"seq\":5}}")) {
                JsonNode error = server.fails(400, server.post(body));
                assertEquals(1, error.size(), body);
            }
            assertEquals(before, dump());

            Response utf8 = LedgerTestServer.send(port, "POST", "/api/ledger/edit", host, VALID, origin,
                    "Content-Type: application/json;charset=UTF-8");
            assertEquals(200, utf8.status(), utf8.text());
        });
    }

    // ---- AC-3 ----

    @Test
    @DisplayName("AC-3：寫入網址只接受 POST；其他網址 404；沒有 CORS 標頭；所有回應都不能被內嵌")
    void urlsMethodsAndFraming() throws Exception {
        server.serve(port -> {
            String host = "localhost:" + port;
            String origin = "Origin: http://" + host;
            Map<String, List<List<Object>>> before = dump();
            for (String method : List.of("GET", "PUT", "PATCH", "DELETE")) {
                Response response = LedgerTestServer.send(port, method, "/api/ledger/edit", host, VALID, origin,
                        "Content-Type: application/json");
                assertEquals(405, response.status(), method);
                assertNoFraming(response, method);
                noLedgerData(response);
            }
            for (String path : List.of("/", "/api/ledger")) {
                Response response = LedgerTestServer.send(port, "POST", path, host, VALID, origin,
                        "Content-Type: application/json");
                assertEquals(405, response.status(), path);
                noLedgerData(response);
            }
            for (String path : List.of("/api/ledger/edit/", "/api/ledger/edit%2f..", "/api/ledger/x")) {
                Response response = LedgerTestServer.send(port, "POST", path, host, VALID, origin,
                        "Content-Type: application/json");
                assertEquals(404, response.status(), path);
                assertNoFraming(response, path);
            }
            assertEquals(before, dump());

            Response preflight = LedgerTestServer.send(port, "OPTIONS", "/api/ledger/edit", host, null,
                    "Origin: https://evil.example", "Access-Control-Request-Method: POST",
                    "Access-Control-Request-Headers: content-type");
            assertTrue(preflight.headers().keySet().stream().noneMatch(name -> name.startsWith("access-control-allow")),
                    preflight.headers().toString());
            assertNoFraming(preflight, "OPTIONS");

            assertNoFraming(server.get("/"), "GET /");
            assertNoFraming(server.get("/api/ledger"), "GET /api/ledger");
            Response forbidden = LedgerTestServer.send(port, "POST", "/api/ledger/edit", host, VALID,
                    "Content-Type: application/json");
            assertEquals(403, forbidden.status());
            assertNoFraming(forbidden, "403");
            Response saved = server.post(VALID);
            assertEquals(200, saved.status(), saved.text());
            assertNoFraming(saved, "200");
            assertTrue(saved.headers().keySet().stream().noneMatch(name -> name.startsWith("access-control-allow")));
        });
    }

    // ---- 排除交易試算（規格 20261206-what-if AC-10）----

    @Test
    @DisplayName("試算 AC-10：/api/ledger/what-if 只接受 POST、同源 Origin、application/json；錯誤是 JSON、不含帳本資料；資料庫不變")
    void whatIfSecurity() throws Exception {
        server.serve(port -> {
            // Host 標頭照規格用 localhost:8080（過濾器只比對字串，不管連線的埠）
            String host = "localhost:8080";
            String origin = "Origin: http://localhost:8080";
            String json = "Content-Type: application/json";
            String path = "/api/ledger/what-if";
            String body = "{\"exclude\":[3]}";
            byte[] bytes = Files.readAllBytes(server.db());
            Map<String, List<List<Object>>> before = dump();

            for (String method : List.of("GET", "PUT")) {
                Response response = LedgerTestServer.send(port, method, path, host, body, origin, json);
                assertEquals(405, response.status(), method);
                assertEquals("POST", response.header("Allow"), method);
                assertEquals("application/json", response.header("Content-Type"), method);
                assertTrue(response.json().get("error").isTextual(), method);
                assertNoFraming(response, method);
                noLedgerData(response);
            }

            Response none = LedgerTestServer.send(port, "POST", path, host, body, json);
            assertEquals(403, none.status());
            assertTrue(none.json().get("error").isTextual());
            assertNoFraming(none, "沒有 Origin");
            noLedgerData(none);
            for (String other : List.of("Origin: null", "Origin: http://evil.example", "Origin: https://localhost:8080",
                    "Origin: http://localhost:9999", "Origin: http://127.0.0.1:8080")) {
                Response response = LedgerTestServer.send(port, "POST", path, host, body, other, json);
                assertEquals(403, response.status(), other);
                assertEquals("application/json", response.header("Content-Type"), other);
                assertTrue(response.json().get("error").isTextual(), other);
                assertNoFraming(response, other);
                noLedgerData(response);
            }

            Response text = LedgerTestServer.send(port, "POST", path, host, body, origin, "Content-Type: text/plain");
            Response missing = LedgerTestServer.send(port, "POST", path, host, body, origin);
            for (Response response : List.of(text, missing)) {
                assertEquals(415, response.status(), response.text());
                assertTrue(response.json().get("error").isTextual());
                assertNoFraming(response, "415");
                noLedgerData(response);
            }

            Response evil = LedgerTestServer.send(port, "POST", path, "evil.example", body,
                    "Origin: http://evil.example", json);
            assertEquals(403, evil.status());
            assertTrue(evil.json().get("error").isTextual());
            assertNoFraming(evil, "Host evil.example");
            noLedgerData(evil);

            Response other = LedgerTestServer.send(port, "POST", "/api/ledger/x", host, body, origin, json);
            for (String wrong : List.of(path + "/", "/api/ledger/WHAT-IF")) {
                Response response = LedgerTestServer.send(port, "POST", wrong, host, body, origin, json);
                assertEquals(404, response.status(), wrong);
                assertEquals(other.text(), response.text(), wrong);
                assertEquals(other.header("Content-Type"), response.header("Content-Type"), wrong);
                assertNoFraming(response, wrong);
            }

            assertEquals(before, dump());
            assertArrayEquals(bytes, Files.readAllBytes(server.db()));
            assertFalse(Files.exists(server.backups()));

            // 本機網頁送出的請求照常
            Response ok = LedgerTestServer.send(port, "POST", path, host, body, origin, json);
            assertEquals(200, ok.status(), ok.text());
            assertEquals("[3]", ok.json().get("whatIf").get("excluded").toString());
            assertNoFraming(ok, "200");
            assertTrue(ok.headers().keySet().stream().noneMatch(name -> name.startsWith("access-control-allow")));
            assertEquals(before, dump());
        });
    }

    private static void assertNoFraming(Response response, String what) {
        assertEquals("DENY", response.header("X-Frame-Options"), what);
        String policy = response.header("Content-Security-Policy");
        assertNotNull(policy, what);
        assertTrue(policy.contains("frame-ancestors 'none'"), what + "：" + policy);
    }

    // ---- AC-4 ----

    @Test
    @DisplayName("AC-4：計算丟出非預期的例外 → 讀取與寫入都回 503 固定訊息，不含內容；資料庫不變；log 只有一行 WARN、只有類別")
    void unexpectedExceptions(CapturedOutput output) throws Exception {
        Path db = server.db();
        LedgerDatabase database = new LedgerDatabase(db.toString());
        LedgerApi api = new LedgerApi(database, dir.resolve("portfolio-now.xlsx").toString(), server.clock) {
            @Override
            protected LedgerCalculator.Result calculate(LedgerData data, Map<String, Double> livePrices) {
                throw new IllegalStateException("AAA 123.45");
            }
        };
        LedgerEditor editor = new LedgerEditor(database,
                new LedgerBackup(database, server.backups().toString(), 30, server.clock), server.clock) {
            @Override
            protected LedgerCalculator.Result calculate(LedgerData data, Map<String, Double> livePrices) {
                throw new IllegalStateException("AAA 123.45");
            }
        };
        LedgerExporter exporter = new LedgerExporter(api, server.workbook().toString(), server.reports().toString(),
                server.clock);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new LedgerWebController(api, editor, exporter,
                server.reports().toString())).addFilters(new LocalOnlyFilter()).build();
        Map<String, List<List<Object>>> before = dump();

        MockHttpServletResponse read = mvc.perform(get("/api/ledger").header("Host", "localhost:8080"))
                .andReturn().getResponse();
        MockHttpServletResponse write = mvc.perform(post("/api/ledger/edit").header("Host", "localhost:8080")
                        .header("Origin", "http://localhost:8080").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"revision\":0,\"table\":\"transactions\",\"action\":\"add\",\"row\":"
                                + "{\"date\":\"2026-03-10\",\"type\":\"BUY\",\"ticker\":\"AAA\",\"shares\":1,"
                                + "\"price\":5}}"))
                .andReturn().getResponse();
        for (MockHttpServletResponse response : List.of(read, write)) {
            assertEquals(503, response.getStatus());
            String body = response.getContentAsString(StandardCharsets.UTF_8);
            assertEquals("{\"error\":\"" + LedgerWebController.UNEXPECTED + "\"}", body);
            assertFalse(body.contains("AAA") || body.contains("123.45"), body);
        }
        assertEquals(before, dump());
        List<String> warnings = output.getAll().lines().filter(line -> line.contains("WARN")).toList();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("IllegalStateException"), warnings.get(0));
        assertFalse(output.getAll().contains("123.45"));
    }
}
