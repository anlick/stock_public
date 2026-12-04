package idv.anlick.stock.web;

import com.fasterxml.jackson.databind.JsonNode;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import idv.anlick.stock.web.LedgerTestServer.Response;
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
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 網頁記帳的寫入規則與讀取介面（規格 2b AC-5～AC-17）。真的 Tomcat（隨機埠），請求帶本機的 Host、Origin 與 JSON；
 * 每個情境都從範例帳本（虛構資料、版本 3、revision 0）開始，時鐘固定在 2026-12-04T01:00:30Z。
 * 每個測試最後都檢查 log（AC-16）。
 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerEditTest {

    private static final double DELTA = 1e-6;
    private static final String TX = "transactions";
    private static final String STOCKS = "stocks";
    private static final String SETTINGS = "settings";
    private static final String DAILY = "dailyAssets";
    private static final String MONTHLY = "monthlyAssets";

    @TempDir
    static Path shared;
    private static Path sample;

    @TempDir
    Path dir;
    private LedgerTestServer server;
    private CapturedOutput output;

    @BeforeAll
    static void createSample() throws Exception {
        sample = LedgerTestDatabases.sample(shared);
    }

    @BeforeEach
    void setUp(CapturedOutput output) throws Exception {
        this.output = output;
        server = new LedgerTestServer(dir, sample);
        server.reset();
    }

    /** AC-16：log 不含金額、Ticker、Order ID；每次成功寫入剛好一行 INFO，含資料表與動作。 */
    @AfterEach
    void logIsClean() {
        String log = output.getAll().replace(dir.toString(), "<dir>").replace(shared.toString(), "<shared>")
                .replace(LedgerTestServer.slash(dir), "<dir>");
        for (String secret : List.of("10.344", "158.56", "137.345875", "8757.849", "9877.849", "AAA", "CCC",
                "00123")) {
            assertFalse(log.contains(secret), "log 不應有 " + secret);
        }
        List<String> saved = log.lines().filter(line -> line.contains("Ledger edit saved")).toList();
        assertEquals(server.saved, saved.size(), saved.toString());
        for (String line : saved) {
            assertTrue(line.contains("INFO") && line.contains("table=") && line.contains("action="), line);
        }
    }

    private Map<String, List<List<Object>>> dump() throws Exception {
        return LedgerTestDatabases.dump(server.db());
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

    private static List<String> texts(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.get(field).asText()));
        return values;
    }

    /** 400 或 409、資料庫不變，回傳錯誤訊息。 */
    private String refused(int status, Response response, Map<String, List<List<Object>>> before) throws Exception {
        JsonNode json = server.fails(status, response);
        assertEquals(before, dump());
        return json.get("error").asText();
    }

    /** AC-9：持股和股票清單一一對應。 */
    private static void holdingsMatchStocks(JsonNode ledger) {
        assertEquals(texts(ledger.get("stocks"), "ticker"), texts(ledger.get("holdings"), "ticker"));
    }

    // ---- AC-5 ----

    @Test
    @DisplayName("AC-5：新增交易依日期放在同一天的最後；Ticker 存大寫、類型存大寫；後面的均價與損益跟著重算")
    void addTransaction() throws Exception {
        server.serve(port -> {
            JsonNode saved = server.ok(server.add(TX, "{\"date\":\"2026-01-12\",\"type\":\"buy\",\"ticker\":\" aaa\","
                    + "\"shares\":10,\"price\":11,\"fee\":0.011}"));
            assertEquals(1, saved.get("revision").asLong());
            assertEquals(4, saved.get("seq").asInt());
            assertEquals(0, saved.get("warnings").size());

            JsonNode ledger = server.ledger();
            JsonNode transactions = ledger.get("transactions");
            assertEquals(14, transactions.size());
            JsonNode added = transactions.get(3);
            assertEquals(4, added.get("seq").asInt());
            assertEquals("BUY", added.get("type").asText());
            assertEquals("AAA", added.get("ticker").asText());
            number(10.69756875, added, "averageAfter");
            number(0.011, added, "fee");
            JsonNode sell = transactions.get(4);
            assertEquals("SELL", sell.get("type").asText());
            number(160, sell, "sharesBefore");
            number(10.69756875, sell, "averageBefore");
            number(137.345875, sell, "realized");
            number(100, sell, "sharesAfter");
            number(100, find(ledger.get("holdings"), "AAA"), "shares");
            number(8597.838, ledger.get("dashboard"), "cash");

            JsonNode other = server.ok(server.add(TX, "{\"date\":\"2026-03-10\",\"type\":\"BUY\",\"ticker\":\"CCC\","
                    + "\"shares\":1,\"price\":5,\"fee\":0}"));
            assertEquals(15, other.get("seq").asInt());
            assertEquals(1, other.get("warnings").size());
            String warning = other.get("warnings").get(0).asText();
            assertTrue(warning.contains("CCC") && warning.contains("不在股票清單"), warning);
            assertEquals(List.of("AAA", "BBB"), texts(server.ledger().get("holdings"), "ticker"));
        });
    }

    // ---- AC-6 ----

    @Test
    @DisplayName("AC-6：修改過去的交易，後面全部重算；手續費是存好的金額；改日期會依新日期重新放")
    void updatePastTransaction() throws Exception {
        server.serve(port -> {
            JsonNode before = server.ledger().get("transactions").get(2);
            server.ok(server.update(TX, 3, "{\"price\": 11}"));
            JsonNode ledger = server.ledger();
            JsonNode row = ledger.get("transactions").get(2);
            number(11, row, "price");
            number(0.6, row, "fee");
            number(10.344, row, "averageAfter");
            for (String field : List.of("date", "account", "type", "ticker", "exchange", "shares", "amount", "tax",
                    "fxRate", "note", "orderId")) {
                assertEquals(before.get(field), row.get(field), field);
            }
            number(158.56, ledger.get("transactions").get(3), "realized");
            JsonNode aaa = find(ledger.get("holdings"), "AAA");
            number(10.344, aaa, "averageCost");
            number(930.96, aaa, "costBasis");
            number(179.119, ledger.get("dashboard"), "realized");
            number(8757.849, ledger.get("dashboard"), "cash");

            server.reset();
            JsonNode moved = server.ok(server.update(TX, 13, "{\"date\":\"2026-02-11\"}"));
            assertEquals(7, moved.get("seq").asInt());
            JsonNode transactions = server.ledger().get("transactions");
            assertEquals("BUY", transactions.get(5).get("type").asText());
            assertEquals("BBB", transactions.get(5).get("ticker").asText());
            assertEquals("SELL", transactions.get(6).get("type").asText());
            assertEquals("2026-02-11", transactions.get(6).get("date").asText());
            List<String> dates = texts(transactions, "date");
            assertEquals(dates.stream().sorted().toList(), dates);
            number(20.559, find(server.ledger().get("holdings"), "BBB"), "realized");
        });
    }

    // ---- AC-7 ----

    @Test
    @DisplayName("AC-7：造成超賣要再確認一次；確認後照存並提示；超賣列數沒有變多就不擋")
    void oversold() throws Exception {
        server.serve(port -> {
            Map<String, List<List<Object>>> before = dump();
            Response response = server.delete(TX, 2);
            assertEquals(409, response.status(), response.text());
            JsonNode refused = response.json();
            assertTrue(refused.get("error").asText().contains("超賣"), refused.toString());
            assertFalse(refused.has("conflict"));
            JsonNode rows = refused.get("oversold");
            assertEquals(1, rows.size());
            assertEquals("2026-01-20", rows.get(0).get("date").asText());
            assertEquals("AAA", rows.get(0).get("ticker").asText());
            assertTrue(rows.get(0).get("seq").isInt());
            assertEquals(before, dump());

            JsonNode saved = server.ok(server.edit(TX, "delete", 2, null, "\"allowOversell\":true"));
            assertTrue(saved.get("seq").isNull());
            assertTrue(saved.get("warnings").toString().contains("超賣"), saved.toString());
            JsonNode sell = server.ledger().get("transactions").get(2);
            assertEquals("SELL", sell.get("type").asText());
            assertEquals("⚠ 超賣", sell.get("check").asText());
            number(-10, sell, "sharesAfter");
            number(0, sell, "averageAfter");
            number(58.48, sell, "realized");

            server.ok(server.update(TX, sell.get("seq").asInt(), "{\"note\":\"賣太多\"}"));
            assertEquals("賣太多", server.ledger().get("transactions").get(2).get("note").asText());

            server.reset();
            before = dump();
            Response backwards = server.update(TX, 13, "{\"date\":\"2026-02-09\"}");
            assertEquals(409, backwards.status(), backwards.text());
            assertEquals(List.of("BBB"), texts(backwards.json().get("oversold"), "ticker"));
            assertEquals(before, dump());

            JsonNode sold = server.ok(server.delete(TX, 4));
            assertEquals(0, sold.get("warnings").size());
            assertEquals(12, server.ledger().get("transactions").size());
        });
    }

    // ---- AC-8 ----

    @Test
    @DisplayName("AC-8：交易的檢查不通過 → 400、資料庫不變、訊息指出欄位")
    void transactionChecks() throws Exception {
        server.serve(port -> {
            Map<String, List<List<Object>>> before = dump();
            String buy = "\"type\":\"BUY\",\"ticker\":\"AAA\",\"shares\":10,\"price\":11";
            Map<String, String> cases = new java.util.LinkedHashMap<>();
            cases.put("{" + buy + "}", "date");
            cases.put("{\"date\":\"2026-02-30\"," + buy + "}", "date");
            cases.put("{\"date\":\"2026/01/05\"," + buy + "}", "date");
            cases.put("{\"date\":\"2026-03-10\",\"ticker\":\"AAA\",\"shares\":10,\"price\":11}", "type");
            cases.put("{\"date\":\"2026-03-10\",\"type\":\"SPLIT\",\"ticker\":\"AAA\",\"shares\":2}", "type");
            cases.put("{\"date\":\"2026-03-10\",\"type\":\"BUY\",\"shares\":10,\"price\":11}", "ticker");
            cases.put("{\"date\":\"2026-03-10\",\"type\":\"BUY\",\"ticker\":\"AAA\",\"shares\":0,\"price\":11}", "shares");
            cases.put("{\"date\":\"2026-03-10\",\"type\":\"BUY\",\"ticker\":\"AAA\",\"shares\":-1,\"price\":11}", "shares");
            cases.put("{\"date\":\"2026-03-10\",\"type\":\"BUY\",\"ticker\":\"AAA\",\"shares\":\"10\",\"price\":11}",
                    "shares");
            cases.put("{\"date\":\"2026-03-10\",\"type\":\"BUY\",\"ticker\":\"AAA\",\"shares\":10}", "price");
            cases.put("{\"date\":\"2026-03-10\",\"type\":\"BUY\",\"ticker\":\"AAA\",\"shares\":10,\"price\":-1}", "price");
            cases.put("{\"date\":\"2026-03-10\",\"type\":\"DEPOSIT\"}", "amount");
            cases.put("{\"date\":\"2026-03-10\",\"type\":\"DIVIDEND\",\"amount\":5}", "ticker");
            cases.put("{\"date\":\"2026-03-10\"," + buy + ",\"fee\":1e400}", "fee");
            for (Map.Entry<String, String> each : cases.entrySet()) {
                String error = refused(400, server.add(TX, each.getKey()), before);
                assertTrue(error.contains(each.getValue()), each.getKey() + " → " + error);
            }
            String missing = refused(400, server.update(TX, 99, "{\"note\":\"x\"}"), before);
            assertTrue(missing.contains("seq 99"), missing);
            String split = refused(400, server.update(TX, 3, "{\"type\":\"SPLIT\"}"), before);
            assertTrue(split.contains("seq 3") && split.contains("type"), split);
        });
    }

    // ---- AC-9 ----

    @Test
    @DisplayName("AC-9：股票清單的新增、重複、刪除與改代號的規則；持股永遠和股票清單一一對應")
    void stockList() throws Exception {
        server.serve(port -> {
            JsonNode saved = server.ok(server.add(STOCKS, "{\"ticker\":\"ccc\"}"));
            assertEquals(3, saved.get("seq").asInt());
            JsonNode ledger = server.ledger();
            assertEquals(List.of("AAA", "BBB", "CCC"), texts(ledger.get("stocks"), "ticker"));
            holdingsMatchStocks(ledger);
            JsonNode ccc = find(ledger.get("holdings"), "CCC");
            number(0, ccc, "shares");
            number(9.89, ccc, "realized");
            number(169.009, ledger.get("dashboard"), "realized");
            assertEquals(0, ledger.get("missingPrices").size());

            server.reset();
            Map<String, List<List<Object>>> before = dump();
            for (String row : List.of("{\"ticker\":\" aaa\"}", "{\"ticker\":\"\"}", "{\"ticker\":123}")) {
                String error = refused(400, server.add(STOCKS, row), before);
                assertTrue(error.contains("ticker"), row + " → " + error);
            }
            for (Response response : List.of(server.delete(STOCKS, 1), server.update(STOCKS, 1, "{\"ticker\":\"AAB\"}"))) {
                String error = refused(409, response, before);
                assertTrue(error.contains("AAA") && error.contains("持股"), error);
            }

            JsonNode removed = server.ok(server.delete(STOCKS, 2));
            String warning = removed.get("warnings").toString();
            assertTrue(warning.contains("BBB") && warning.contains("已實現損益"), warning);
            ledger = server.ledger();
            assertEquals(List.of("AAA"), texts(ledger.get("holdings"), "ticker"));
            holdingsMatchStocks(ledger);
            number(138.56, ledger.get("dashboard"), "realized");

            server.ok(server.update(STOCKS, 1, "{\"targetAllocation\": 0.5}"));
            ledger = server.ledger();
            number(0.5, find(ledger.get("holdings"), "AAA"), "allocationGap");
            holdingsMatchStocks(ledger);
        });
    }

    // ---- AC-10 ----

    @Test
    @DisplayName("AC-10：四個必要設定不能刪除或改名，值有範圍；其他設定不能重複、不能用必要設定的名稱")
    void settings() throws Exception {
        server.serve(port -> {
            JsonNode settings = server.ledger().get("settings");
            assertEquals("手續費率（單邊）", settings.get(5).get("label").asText());
            int feeRate = settings.get(5).get("seq").asInt();
            int manual = settings.get(3).get("seq").asInt();
            int start = settings.get(4).get("seq").asInt();

            server.ok(server.update(SETTINGS, feeRate, "{\"value\":0.002}"));
            JsonNode ledger = server.ledger();
            number(1, ledger.get("transactions").get(1), "fee");
            number(0.6, ledger.get("transactions").get(2), "fee");
            number(206.70, find(ledger.get("holdings"), "AAA"), "netUnrealized");
            number(0.002, ledger, "feeRate");

            server.reset();
            Map<String, List<List<Object>>> before = dump();
            refused(400, server.delete(SETTINGS, feeRate), before);
            refused(400, server.update(SETTINGS, feeRate, "{\"label\":\"手續費率\"}"), before);
            refused(400, server.add(SETTINGS, "{\"label\":\"手續費率（新）\",\"value\":0.1}"), before);
            JsonNode custom = server.ok(server.add(SETTINGS, "{\"label\":\"自訂\",\"value\":\"abc\"}"));
            assertEquals(7, custom.get("seq").asInt());
            JsonNode last = server.ledger().get("settings").get(6);
            assertEquals("自訂", last.get("label").asText());
            assertEquals("abc", last.get("value").asText());
            before = dump();
            refused(400, server.add(SETTINGS, "{\"label\":\" 自訂 \",\"value\":1}"), before);

            server.reset();
            server.ok(server.update(SETTINGS, manual, "{\"value\":null}"));
            number(31, server.ledger(), "effectiveRate");
            before = dump();
            for (String value : List.of("0", "-1", "\"abc\"")) {
                refused(400, server.update(SETTINGS, manual, "{\"value\":" + value + "}"), before);
            }
            refused(400, server.update(SETTINGS, feeRate, "{\"value\":1}"), before);

            server.reset();
            server.ok(server.update(SETTINGS, start, "{\"value\":\"2026-02\"}"));
            ledger = server.ledger();
            assertEquals("2026-02-01", ledger.get("settings").get(4).get("value").asText());
            JsonNode cashFlow = ledger.get("cashFlow");
            assertEquals(24, cashFlow.size());
            assertEquals("2026-02", cashFlow.get(0).get("month").asText());
            number(-500, cashFlow.get(0), "cumulative");
            before = dump();
            refused(400, server.update(SETTINGS, start, "{\"value\":\"2026-13\"}"), before);
        });
    }

    // ---- AC-11 ----

    @Test
    @DisplayName("AC-11：每日總資產依日期放、日期不能重複；修改只改送出的欄位；刪除後增減重算")
    void dailyAssets() throws Exception {
        server.serve(port -> {
            JsonNode saved = server.ok(server.add(DAILY, "{\"date\":\"2026-02-19\",\"totalUsd\":9650}"));
            assertEquals(4, saved.get("seq").asInt());
            JsonNode daily = server.ledger().get("dailyAssets");
            assertEquals(List.of("2026-02-13", "2026-02-17", "2026-02-18", "2026-02-19"), texts(daily, "date"));
            number(50, daily.get(3), "change");
            number(0.005208333, daily.get(3), "changePercent");

            JsonNode between = server.ok(server.add(DAILY, "{\"date\":\"2026-02-14\",\"totalUsd\":9900}"));
            assertEquals(2, between.get("seq").asInt());
            assertEquals(List.of("2026-02-13", "2026-02-14", "2026-02-17", "2026-02-18", "2026-02-19"),
                    texts(server.ledger().get("dailyAssets"), "date"));

            server.reset();
            Map<String, List<List<Object>>> before = dump();
            String error = refused(400, server.add(DAILY, "{\"date\":\"2026-02-17\",\"totalUsd\":1}"), before);
            assertTrue(error.contains("date"), error);

            server.ok(server.update(DAILY, 2, "{\"note\":\"出金\"}"));
            JsonNode row = server.ledger().get("dailyAssets").get(1);
            number(9550, row, "totalUsd");
            assertTrue(row.get("note").isTextual());
            assertEquals("出金", row.get("note").asText());

            server.ok(server.delete(DAILY, 2));
            daily = server.ledger().get("dailyAssets");
            assertEquals(List.of("2026-02-13", "2026-02-18"), texts(daily, "date"));
            number(100, daily.get(1), "change");
        });
    }

    // ---- AC-12 ----

    @Test
    @DisplayName("AC-12：每月期末總資產的新增、修改、刪除，績效依月份重算；月份不能重複、金額必填")
    void monthlyAssets() throws Exception {
        server.serve(port -> {
            JsonNode monthly = server.ledger().get("monthlyAssets");
            assertEquals(List.of("2026-01", "2026-02"), texts(monthly, "month"));
            assertEquals(List.of("1", "2"), texts(monthly, "seq"));
            number(10200, monthly.get(0), "totalUsd");

            server.ok(server.add(MONTHLY, "{\"month\":\"2026-03\",\"totalUsd\":9900}"));
            JsonNode march = server.ledger().get("performance").get(2);
            number(100, march, "profit");
            number(0.010204082, march, "monthlyReturn");

            server.reset();
            server.ok(server.update(MONTHLY, 1, "{\"totalUsd\":10300}"));
            JsonNode performance = server.ledger().get("performance");
            number(300, performance.get(0), "profit");
            number(0.03, performance.get(0), "monthlyReturn");
            number(0, performance.get(1), "profit");

            server.reset();
            server.ok(server.delete(MONTHLY, 2));
            performance = server.ledger().get("performance");
            isNull(performance.get(1), "profit");
            number(0, performance.get(1), "monthlyReturn");

            server.reset();
            Map<String, List<List<Object>>> before = dump();
            assertTrue(refused(400, server.add(MONTHLY, "{\"month\":\"2026-01\",\"totalUsd\":1}"), before)
                    .contains("month"));
            assertTrue(refused(400, server.add(MONTHLY, "{\"month\":\"2026-1\",\"totalUsd\":1}"), before)
                    .contains("month"));
            assertTrue(refused(400, server.add(MONTHLY, "{\"month\":\"2026-03\",\"totalUsd\":null}"), before)
                    .contains("totalUsd"));
        });
    }

    // ---- AC-13 ----

    @Test
    @DisplayName("AC-13：只改送出的欄位，其他欄位保留原本的型別；字串與數字照 JSON 的型別存；空白字串是 null")
    void typesAndPartialUpdates() throws Exception {
        server.serve(port -> {
            server.ok(server.update(TX, 2, "{\"note\":\"x\"}"));
            JsonNode row = server.ledger().get("transactions").get(1);
            assertTrue(row.get("orderId").isTextual());
            assertEquals("00123", row.get("orderId").asText());
            assertEquals("x", row.get("note").asText());

            server.ok(server.update(DAILY, 2, "{\"totalUsd\":9560}"));
            JsonNode day = server.ledger().get("dailyAssets").get(1);
            assertTrue(day.get("note").isNumber());
            number(-500, day, "note");
            number(9560, day, "totalUsd");

            JsonNode text = server.ok(server.add(TX, "{\"date\":\"2026-03-10\",\"type\":\"DEPOSIT\",\"amount\":1,"
                    + "\"note\":\"-500\",\"account\":\"  \"}"));
            JsonNode number = server.ok(server.add(TX, "{\"date\":\"2026-03-11\",\"type\":\"DEPOSIT\",\"amount\":1,"
                    + "\"note\":-500}"));
            JsonNode transactions = server.ledger().get("transactions");
            JsonNode first = transactions.get(text.get("seq").asInt() - 1);
            assertTrue(first.get("note").isTextual());
            assertEquals("-500", first.get("note").asText());
            isNull(first, "account");
            JsonNode second = transactions.get(number.get("seq").asInt() - 1);
            assertTrue(second.get("note").isNumber());
            number(-500, second, "note");
        });
    }

    // ---- AC-14 ----

    @Test
    @DisplayName("AC-14：revision 每次寫入加 1；用舊的 revision 寫入 → 409 conflict；現價與持股快照不改 revision")
    void revision() throws Exception {
        server.serve(port -> {
            String body = "{\"revision\":0,\"table\":\"dailyAssets\",\"action\":\"add\",\"row\":{\"date\":\"2026-02-19\","
                    + "\"totalUsd\":9650}}";
            assertEquals(1, server.ok(server.post(body)).get("revision").asLong());
            assertEquals(1, server.ledger().get("revision").asLong());

            Map<String, List<List<Object>>> before = dump();
            JsonNode conflict = server.fails(409, server.post(body.replace("02-19", "02-20")));
            assertTrue(conflict.get("conflict").asBoolean());
            assertTrue(conflict.get("error").asText().contains("資料已經被改過"), conflict.toString());
            assertEquals(before, dump());

            LedgerDatabase database = new LedgerDatabase(server.db().toString());
            database.writePrices(Map.of("AAA", new LedgerDatabase.Price(14, Instant.parse("2026-12-04T01:00:00Z"))));
            List<Object> row = new ArrayList<>(java.util.Collections.nCopies(22, null));
            row.set(0, LocalDate.of(2026, 12, 3));
            row.set(1, "AAA");
            database.writeHoldingsSnapshot(LocalDate.of(2026, 12, 3), List.of(row));
            JsonNode ledger = server.ledger();
            assertEquals(1, ledger.get("revision").asLong());
            assertEquals(LedgerTestServer.NOW.toString(), ledger.get("source").get("webEditedAt").asText());
        });
    }

    // ---- AC-15 ----

    @Test
    @DisplayName("AC-15：版本 1、2 寫入時升到 4（階段 4），其他資料表不變；版本 5 與不存在的資料庫 → 503，不碰檔案")
    void versions() throws Exception {
        server.serve(port -> {
            for (int version : List.of(1, 2)) {
                server.reset();
                if (version == 1) {
                    LedgerTestDatabases.toVersion1(server.db());
                } else {
                    LedgerTestDatabases.toVersion2(server.db());
                }
                Map<String, List<List<Object>>> before = dump();
                assertEquals(0, server.ledger().get("revision").asLong());
                JsonNode saved = server.ok(server.add(DAILY, "{\"date\":\"2026-02-19\",\"totalUsd\":9650}"));
                assertEquals(1, saved.get("revision").asLong());
                assertEquals(4, ((Number) LedgerTestDatabases.query(server.db(), "PRAGMA user_version")).intValue());
                Map<String, List<List<Object>>> after = dump();
                assertEquals(List.of(), after.remove("holdings_snapshots"), "版本 " + version);
                assertEquals(List.of(), after.remove("parallel_checks"), "版本 " + version);
                if (version == 1) {
                    assertEquals(List.of(), after.remove("prices"));
                }
                assertEquals(4, after.remove("daily_assets").size());
                before.remove("daily_assets");
                List<List<Object>> meta = after.remove("meta");
                List<List<Object>> oldMeta = before.remove("meta");
                assertEquals(oldMeta.size() + 2, meta.size());
                assertEquals(oldMeta, meta.subList(0, oldMeta.size()));
                assertEquals(before, after, "版本 " + version);
            }

            server.reset();
            LedgerTestDatabases.toVersion(server.db(), 5);
            byte[] bytes = Files.readAllBytes(server.db());
            assertTrue(server.fails(503, server.post("{\"revision\":0,\"table\":\"dailyAssets\",\"action\":\"add\","
                    + "\"row\":{\"date\":\"2026-02-19\"}}")).get("error").asText().contains("版本是 5"));
            assertEquals(503, server.get("/api/ledger").status());
            assertArrayEquals(bytes, Files.readAllBytes(server.db()));
            assertFalse(Files.exists(server.backups()));

            Files.delete(server.db());
            Files.delete(server.db().getParent());
            String missing = server.fails(503, server.post("{\"revision\":0,\"table\":\"dailyAssets\",\"action\":\"add\","
                    + "\"row\":{\"date\":\"2026-02-19\"}}")).get("error").asText();
            assertTrue(missing.contains("請先執行 ledger-import.bat"), missing);
            assertFalse(Files.exists(server.db().getParent()));
            assertFalse(Files.exists(server.backups()));
        });
    }

    @Test
    @DisplayName("AC-15：另一個連線拿著寫入鎖 1 秒 → 寫入等鎖放開後成功，5 秒內完成")
    void waitsForTheWriteLock() throws Exception {
        server.serve(port -> {
            // 今天的備份先做好，這次只量寫入等鎖的時間
            server.ok(server.add(DAILY, "{\"date\":\"2026-02-19\",\"totalUsd\":9650}"));
            Path db = server.db();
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
            long start = System.nanoTime();
            JsonNode saved = server.ok(server.edit(DAILY, "add", null, "{\"date\":\"2026-02-20\",\"totalUsd\":9700}"));
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            holder.get(10, TimeUnit.SECONDS);
            assertEquals(2, saved.get("revision").asLong());
            assertTrue(elapsed < 5000, elapsed + " ms");
            assertEquals(5, server.ledger().get("dailyAssets").size());
        });
    }

    // ---- AC-17 ----

    @Test
    @DisplayName("AC-17：讀取介面多了 revision、feeRate、webEditedAt、seq、monthlyAssets；網頁記過帳就不再提醒 xlsx 比較新")
    void readApi() throws Exception {
        server.serve(port -> {
            JsonNode ledger = server.ledger();
            assertEquals(0, ledger.get("revision").asLong());
            isNull(ledger.get("source"), "webEditedAt");
            number(0.001, ledger, "feeRate");
            List<String> seqs = texts(ledger.get("transactions"), "seq");
            assertEquals(List.of("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13"), seqs);
            for (String table : List.of("stocks", "settings", "dailyAssets", "monthlyAssets")) {
                ledger.get(table).forEach(row -> assertTrue(row.get("seq").isInt(), table));
            }
            assertEquals(2, ledger.get("monthlyAssets").size());

            Instant saved = Instant.parse((String) LedgerTestDatabases.query(server.db(),
                    "SELECT value FROM meta WHERE name = 'source_modified'"));
            Files.writeString(server.workbook(), "not read");
            Files.setLastModifiedTime(server.workbook(), FileTime.from(saved.plus(Duration.ofHours(1))));
            ledger = server.ledger();
            assertTrue(ledger.get("source").get("workbookNewer").asBoolean());
            assertTrue(ledger.get("warnings").toString().contains("重新匯入"));

            server.ok(server.add(DAILY, "{\"date\":\"2026-02-19\",\"totalUsd\":9650}"));
            ledger = server.ledger();
            assertEquals("2026-12-04T01:00:30Z", ledger.get("source").get("webEditedAt").asText());
            assertFalse(ledger.get("source").get("workbookNewer").asBoolean());
            assertFalse(ledger.get("warnings").toString().contains("重新匯入"), ledger.get("warnings").toString());
        });
    }
}
