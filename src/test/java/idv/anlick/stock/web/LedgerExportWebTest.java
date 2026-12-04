package idv.anlick.stock.web;

import com.fasterxml.jackson.databind.JsonNode;
import idv.anlick.stock.service.ledger.LedgerApi;
import idv.anlick.stock.service.ledger.LedgerExporter;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import idv.anlick.stock.web.LedgerTestServer.Response;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 匯出介面（規格階段 3 AC-1、AC-2、AC-14）：真的 Tomcat（隨機埠、原始 HTTP），底稿是範本複製到暫存資料夾的副本，
 * 資料是虛構的範例帳本。
 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerExportWebTest {

    static final String EXPORT = "/api/ledger/export";
    static final String NAME = "portfolio-now-export-20261204-090030.xlsx";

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
        Files.copy(Path.of("portfolio-now-template.xlsx"), server.workbook());
    }

    /** 測試替身（AC-2）：寫完資料、存檔之前丟出含金額的例外。 */
    static class ThrowingExporter extends LedgerExporter {
        public ThrowingExporter(LedgerApi api,
                                @Value("${stock.ledger.export.base-file:${stock.portfolio-now.file-path}}") String base,
                                @Value("${stock.report.dir}") String reportDir, Clock clock) {
            super(api, base, reportDir, clock);
        }

        @Override
        protected void exporting(XSSFWorkbook workbook) {
            throw new IllegalStateException("AAA 123.45");
        }
    }

    Response export(int port, String body, String... headers) throws Exception {
        return LedgerTestServer.send(port, "POST", EXPORT, "localhost:" + port, body, headers);
    }

    Response exportOk(int port) throws Exception {
        return export(port, "{}", "Origin: http://localhost:" + port, "Content-Type: application/json");
    }

    /** 資料庫、底稿、報表與備份資料夾。 */
    record Snapshot(Map<String, List<List<Object>>> tables, byte[] base, FileTime modified, List<String> reports,
                    boolean backups) {
    }

    Snapshot snapshot() throws Exception {
        return new Snapshot(LedgerTestDatabases.dump(server.db()), Files.readAllBytes(server.workbook()),
                Files.getLastModifiedTime(server.workbook()), list(server.reports()), Files.exists(server.backups()));
    }

    static void assertUnchanged(Snapshot before, Snapshot after) {
        assertEquals(before.tables(), after.tables(), "資料庫要不變");
        assertArrayEquals(before.base(), after.base(), "底稿的位元組要不變");
        assertEquals(before.modified(), after.modified(), "底稿的修改時間要不變");
        assertEquals(before.reports(), after.reports(), "報表資料夾不能多出檔案");
        assertEquals(before.backups(), after.backups(), "不能有備份");
    }

    static List<String> list(Path folder) throws Exception {
        try (Stream<Path> files = Files.list(folder)) {
            return files.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    static void assertNoFraming(Response response, String what) {
        assertEquals("DENY", response.header("X-Frame-Options"), what);
        String policy = response.header("Content-Security-Policy");
        assertNotNull(policy, what);
        assertTrue(policy.contains("frame-ancestors 'none'"), what + "：" + policy);
    }

    // ---- AC-1 ----

    @Test
    @DisplayName("AC-1：只接受本機網頁送出的 POST {}；其他方法 405、網址 404、Origin 403、Content-Type 415、內容 400，都不產生檔案")
    void urlMethodAndSecurity() throws Exception {
        server.serve(port -> {
            String host = "localhost:" + port;
            String origin = "Origin: http://" + host;
            String json = "Content-Type: application/json";
            Snapshot before = snapshot();
            assertEquals(List.of("portfolio-now.html"), before.reports());

            for (String method : List.of("GET", "PUT", "PATCH", "DELETE", "OPTIONS")) {
                Response response = LedgerTestServer.send(port, method, EXPORT, host, "{}", origin, json);
                assertEquals(405, response.status(), method);
                assertNoFraming(response, method);
            }
            for (String path : List.of(EXPORT + "/", EXPORT + "%2f..", "/api/ledger/exports")) {
                assertEquals(404, LedgerTestServer.send(port, "POST", path, host, "{}", origin, json).status(), path);
            }
            Response none = export(port, "{}", json);
            assertEquals(403, none.status());
            assertNoFraming(none, "403");
            for (String other : List.of("Origin: null", "Origin: https://evil.example",
                    "Origin: http://localhost:" + (port + 1), "Origin: https://localhost:" + port,
                    "Origin: http://127.0.0.1:" + port)) {
                Response response = export(port, "{}", other, json);
                assertEquals(403, response.status(), other);
                assertTrue(response.json().get("error").isTextual());
            }
            for (String type : List.of("Content-Type: text/plain")) {
                assertEquals(415, export(port, "{}", origin, type).status(), type);
            }
            assertEquals(415, export(port, "{}", origin).status());
            for (String body : List.of("abc", "[]", "{\"x\":1}")) {
                Response response = export(port, body, origin, json);
                assertEquals(400, response.status(), body);
                assertTrue(response.json().get("error").isTextual());
            }
            Response preflight = LedgerTestServer.send(port, "OPTIONS", EXPORT, host, null,
                    "Origin: https://evil.example", "Access-Control-Request-Method: POST",
                    "Access-Control-Request-Headers: content-type");
            assertTrue(preflight.headers().keySet().stream().noneMatch(name -> name.startsWith("access-control-allow")),
                    preflight.headers().toString());
            assertUnchanged(before, snapshot());

            Response ok = exportOk(port);
            assertEquals(200, ok.status(), ok.text());
            assertNoFraming(ok, "200");
            assertTrue(ok.headers().keySet().stream().noneMatch(name -> name.startsWith("access-control-allow")));
            JsonNode body = ok.json();
            assertEquals(NAME, body.get("name").asText());
            assertEquals(server.reports().resolve(NAME).toAbsolutePath().toString(), body.get("file").asText());
            assertEquals(server.workbook().toAbsolutePath().toString(), body.get("base").asText());
            assertEquals(0, body.get("revision").asLong());
            assertEquals(0, body.get("extended").size());
            assertEquals(0, body.get("differences").get("count").asInt());
            assertEquals(List.of(NAME, "portfolio-now.html"), list(server.reports()));
            Snapshot after = snapshot();
            assertEquals(before.tables(), after.tables());
            assertArrayEquals(before.base(), after.base());
            assertEquals(before.modified(), after.modified());
            assertFalse(after.backups());

            // 2a、2b 的介面照樣可以用
            assertEquals(200, server.get("/api/ledger").status());
            assertEquals(200, server.add("dailyAssets", "{\"date\":\"2026-02-19\",\"totalUsd\":9650}").status());
        });
    }

    // ---- AC-2 ----

    @Test
    @DisplayName("AC-2：匯出時非預期的例外 → 503 固定訊息，不含內容；不留下檔案；連續兩次只有一行 WARN、只有類別")
    void unexpected(CapturedOutput output) throws Exception {
        server.exporter = ThrowingExporter.class;
        server.serve(port -> {
            Snapshot before = snapshot();
            for (int i = 0; i < 2; i++) {
                Response response = exportOk(port);
                assertEquals(503, response.status());
                assertEquals("{\"error\":\"" + LedgerWebController.UNEXPECTED + "\"}", response.text());
            }
            assertUnchanged(before, snapshot());
        });
        List<String> warnings = output.getAll().lines().filter(line -> line.contains("WARN")).toList();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("IllegalStateException"), warnings.get(0));
        assertFalse(output.getAll().contains("123.45"));
    }

    // ---- AC-14 ----

    @Test
    @DisplayName("AC-14：底稿不存在、不是 xlsx → 503，訊息含底稿路徑；報表資料夾是檔案 → 503，訊息含路徑")
    void unavailableFiles() throws Exception {
        Path report = dir.resolve("report-file");
        Files.writeString(report, "not a folder");
        server.serve(port -> {
            String path = server.workbook().toAbsolutePath().toString();
            Files.delete(server.workbook());
            JsonNode missing = server.fails(503, exportOk(port));
            assertTrue(missing.get("error").asText().contains(path), missing.toString());

            byte[] random = new byte[4096];
            new Random(1).nextBytes(random);
            Files.write(server.workbook(), random);
            JsonNode garbage = server.fails(503, exportOk(port));
            assertTrue(garbage.get("error").asText().contains(path), garbage.toString());
            assertEquals(List.of("portfolio-now.html"), list(server.reports()));
        });

        Files.copy(Path.of("portfolio-now-template.xlsx"), server.workbook(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        server.serve(port -> {
            JsonNode error = server.fails(503, exportOk(port));
            assertTrue(error.get("error").asText().contains(report.toAbsolutePath().toString()), error.toString());
            assertEquals("not a folder", Files.readString(report));
        }, "stock.ledger.export.base-file=" + LedgerTestServer.slash(server.workbook()),
                "stock.report.dir=" + LedgerTestServer.slash(report));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("AC-14：底稿被另一個程式鎖住 → 503，訊息含底稿路徑")
    void lockedBase() throws Exception {
        server.serve(port -> {
            try (RandomAccessFile file = new RandomAccessFile(server.workbook().toFile(), "rw");
                 FileChannel channel = file.getChannel(); FileLock lock = channel.lock()) {
                assertTrue(lock.isValid());
                JsonNode error = server.fails(503, exportOk(port));
                assertTrue(error.get("error").asText().contains(server.workbook().toAbsolutePath().toString()),
                        error.toString());
            }
            assertEquals(List.of("portfolio-now.html"), list(server.reports()));
        });
    }

    @Test
    @DisplayName("AC-14：資料庫不存在、版本 5（階段 4 起 4 是認得的版本）→ 503；版本 1、2 → 200，版本不變、revision 0")
    void databaseVersions() throws Exception {
        server.serve(port -> {
            for (int version : List.of(1, 2)) {
                server.reset();
                if (version == 1) {
                    LedgerTestDatabases.toVersion1(server.db());
                } else {
                    LedgerTestDatabases.toVersion2(server.db());
                }
                Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(server.db());
                Response response = exportOk(port);
                assertEquals(200, response.status(), response.text());
                assertEquals(0, response.json().get("revision").asLong());
                assertEquals(version, ((Number) LedgerTestDatabases.query(server.db(), "PRAGMA user_version")).intValue());
                assertEquals(before, LedgerTestDatabases.dump(server.db()));
                Files.delete(server.reports().resolve(response.json().get("name").asText()));
            }

            server.reset();
            LedgerTestDatabases.toVersion(server.db(), 5);
            byte[] bytes = Files.readAllBytes(server.db());
            assertTrue(server.fails(503, exportOk(port)).get("error").asText().contains("版本是 5"));
            assertArrayEquals(bytes, Files.readAllBytes(server.db()));

            Files.delete(server.db());
            Files.delete(server.db().getParent());
            String missing = server.fails(503, exportOk(port)).get("error").asText();
            assertTrue(missing.contains("請先執行 ledger-import.bat"), missing);
            assertFalse(Files.exists(server.db().getParent()));
            assertEquals(List.of("portfolio-now.html"), list(server.reports()));
            assertFalse(Files.exists(server.backups()));
        });
    }
}
