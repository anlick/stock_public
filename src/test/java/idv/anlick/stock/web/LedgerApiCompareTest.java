package idv.anlick.stock.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerSwitchFixture;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import idv.anlick.stock.web.LedgerTestServer.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 網頁的即時比對（規格階段 4 第 3.3 節、AC-10）：真的 Tomcat 隨機埠（同 2a），範例帳本 ＋ E1。
 * 每一次 GET 之後資料庫的位元組都不變。全部是虛構資料，建立在測試的暫存資料夾。
 */
class LedgerApiCompareTest {

    @TempDir
    static Path shared;
    private static LedgerSwitchFixture.Originals originals;

    @TempDir
    Path dir;
    private LedgerTestServer server;

    @BeforeAll
    static void createOriginals() throws Exception {
        originals = LedgerSwitchFixture.originals(shared);
    }

    @BeforeEach
    void setUp() throws Exception {
        server = new LedgerTestServer(dir, originals.sample());
        server.reset();
        Files.copy(originals.e1(), server.workbook(), StandardCopyOption.REPLACE_EXISTING);
    }

    /** GET /api/ledger（200），而且資料庫的位元組不變。 */
    private JsonNode get() throws Exception {
        byte[] before = Files.readAllBytes(server.db());
        JsonNode json = server.ledger();
        assertArrayEquals(before, Files.readAllBytes(server.db()), "GET 不能寫入資料庫");
        return json;
    }

    private static List<String> items(JsonNode live) {
        List<String> items = new ArrayList<>();
        live.get("items").forEach(item -> items.add(item.asText()));
        return items;
    }

    @Test
    @DisplayName("AC-10：xlsx 模式 → readFrom xlsx、live consistent、requiredDays 10、streak 0、lastRecorded null；網頁 add BUY 後 mismatch 3 項")
    void liveComparison() throws Exception {
        server.serve(port -> {
            JsonNode json = get();
            assertEquals("xlsx", json.get("source").get("readFrom").asText());
            JsonNode compare = json.get("compare");
            assertEquals(10, compare.get("requiredDays").asInt());
            assertEquals(0, compare.get("streak").asInt());
            assertTrue(compare.get("lastRecorded").isNull());
            JsonNode live = compare.get("live");
            assertEquals("consistent", live.get("status").asText());
            assertEquals(List.of(), items(live));
            assertTrue(live.get("reason").isNull());
            assertEquals(server.clock.instant().toString(), live.get("checkedAt").asText());
            assertEquals(Files.getLastModifiedTime(server.workbook()).toInstant().toString(),
                    live.get("workbookModified").asText());

            server.ok(server.add("transactions", LedgerSwitchFixture.BUY));
            live = get().get("compare").get("live");
            assertEquals("mismatch", live.get("status").asText());
            assertEquals(LedgerSwitchFixture.BUY_ITEMS, items(live));
            assertTrue(live.get("reason").isNull());
        });
    }

    @Test
    @DisplayName("3.3：xlsx 存檔（修改時間、大小變了）→ 下一次 GET 就是新的比對結果；GET 不存比對紀錄")
    void rereadsTheWorkbook() throws Exception {
        server.serve(port -> {
            assertEquals("consistent", get().get("compare").get("live").get("status").asText());
            Files.copy(server.workbook(), dir.resolve("e1-copy.xlsx"));
            LedgerSwitchFixture.garbled(server.workbook());
            assertEquals("unavailable", get().get("compare").get("live").get("status").asText());
            Files.copy(dir.resolve("e1-copy.xlsx"), server.workbook(), StandardCopyOption.REPLACE_EXISTING);
            Files.setLastModifiedTime(server.workbook(), FileTime.from(Instant.parse("2026-12-04T02:00:00Z")));
            assertEquals("consistent", get().get("compare").get("live").get("status").asText());
            assertEquals(3, ((Number) LedgerTestDatabases.query(server.db(), "PRAGMA user_version")).intValue());
        });
    }

    @Test
    @DisplayName("AC-10：先放 3 列一致的紀錄 → streak 3，lastRecorded 是 {date: 2026-12-04, differences: 0}")
    void recorded() throws Exception {
        LedgerDatabase database = new LedgerDatabase(server.db().toString());
        for (String date : List.of("2026-12-02", "2026-12-03", "2026-12-04")) {
            database.writeCheck(LocalDate.parse(date), Instant.parse(date + "T08:40:00Z"), null, List.of());
        }
        server.serve(port -> {
            JsonNode compare = get().get("compare");
            assertEquals(3, compare.get("streak").asInt());
            assertEquals("{\"date\":\"2026-12-04\",\"differences\":0}", compare.get("lastRecorded").toString());
            assertEquals("consistent", compare.get("live").get("status").asText());
        });
    }

    @Test
    @DisplayName("AC-10：亂碼 xlsx → 仍是 200，live unavailable、reason 含 portfolio-now.xlsx，其他欄位照常")
    void unavailable() throws Exception {
        LedgerSwitchFixture.garbled(server.workbook());
        server.serve(port -> {
            JsonNode json = get();
            JsonNode live = json.get("compare").get("live");
            assertEquals("unavailable", live.get("status").asText());
            assertTrue(live.get("reason").asText().contains("portfolio-now.xlsx"), live.toString());
            assertEquals(List.of(), items(live));
            assertEquals(10, json.get("compare").get("requiredDays").asInt());
            assertEquals(9877.849, json.get("dashboard").get("totalUsd").asDouble(), 1e-9);
            assertEquals(2, json.get("holdings").size());
        });
    }

    @Test
    @DisplayName("試算 AC-8：xlsx 模式、比對開著 → 試算回應的 compare 和 GET 的相同，去掉 whatIf 後整個回應也相同；資料庫不變")
    void whatIfCompare() throws Exception {
        server.serve(port -> {
            JsonNode before = get();
            byte[] bytes = Files.readAllBytes(server.db());
            Response response = LedgerTestServer.send(port, "POST", "/api/ledger/what-if", server.localhost(),
                    "{\"exclude\":[3]}", "Origin: http://" + server.localhost(), "Content-Type: application/json");
            assertEquals(200, response.status(), response.text());
            assertArrayEquals(bytes, Files.readAllBytes(server.db()), "試算不能寫入資料庫");
            JsonNode trial = response.json();
            assertEquals("consistent", trial.get("compare").get("live").get("status").asText());
            assertEquals(before.get("compare"), trial.get("compare"));
            ObjectNode withoutTrial = ((ObjectNode) trial).deepCopy();
            withoutTrial.remove("whatIf");
            assertEquals(before, withoutTrial);
            assertEquals(get(), withoutTrial);
        });
    }

    @Test
    @DisplayName("AC-10：compare.enabled=false → compare 是 null")
    void disabled() throws Exception {
        server.serve(port -> {
            JsonNode json = get();
            assertTrue(json.get("compare").isNull());
            assertEquals("xlsx", json.get("source").get("readFrom").asText());
        }, "stock.ledger.compare.enabled=false");
    }

    @Test
    @DisplayName("AC-10：sqlite 模式 → readFrom sqlite、compare null、workbookModified null、workbookNewer false，沒有「重新匯入」的提醒")
    void sqliteMode() throws Exception {
        // 「比資料庫匯入的版本新」看的是匯入時來源檔的存檔時間（meta 的 source_modified）
        Instant imported = Instant.parse((String) LedgerTestDatabases.query(server.db(),
                "SELECT value FROM meta WHERE name = 'source_modified'"));
        Files.setLastModifiedTime(server.workbook(), FileTime.from(imported.plus(Duration.ofHours(1))));
        server.serve(port -> {
            JsonNode json = get();
            JsonNode source = json.get("source");
            assertEquals("sqlite", source.get("readFrom").asText());
            assertTrue(json.get("compare").isNull());
            assertTrue(source.get("workbookModified").isNull());
            assertFalse(source.get("workbookNewer").asBoolean());
            assertTrue(source.get("webEditedAt").isNull());
            json.get("warnings").forEach(warning -> assertFalse(warning.asText().contains("重新匯入"), warning.asText()));
        }, "stock.ledger.read-from=sqlite");

        // 對照：xlsx 模式同樣的檔案有「重新匯入」的提醒
        server.serve(port -> {
            List<String> warnings = new ArrayList<>();
            get().get("warnings").forEach(warning -> warnings.add(warning.asText()));
            assertTrue(warnings.stream().anyMatch(warning -> warning.contains("重新匯入")), warnings.toString());
        });
    }
}
