package idv.anlick.stock.web;

import idv.anlick.stock.service.ledger.LedgerApi;
import idv.anlick.stock.service.ledger.LedgerBackup;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerEditor;
import idv.anlick.stock.service.ledger.LedgerExporter;
import idv.anlick.stock.service.ledger.LedgerReadSettings;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import idv.anlick.stock.task.PortfolioWorkbookSide;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.yaml.snakeyaml.Yaml;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 網頁伺服器與安全（規格 2a AC-1～AC-4）。在 127.0.0.1 的隨機埠啟動內嵌 Tomcat，只放網頁相關的 bean，
 * 不讀 application.yml、不寫 log 檔；用原始的 HTTP 請求，才能任意指定 Host 與路徑。資料都是虛構的。
 */
class LedgerWebServerTest {

    private static final String PAGE = "<!DOCTYPE html><title>TEST-PAGE</title>";

    @TempDir
    Path dir;

    @Configuration
    static class FixedClock {
        @Bean
        Clock clock() {
            return Clock.fixed(Instant.parse("2026-12-04T01:00:30Z"), ZoneOffset.UTC);
        }
    }

    interface PortTest {
        void run(int port) throws Exception;
    }

    private Path reports() {
        return dir.resolve("reports");
    }

    private Path db() {
        return dir.resolve("data/portfolio-ledger.db");
    }

    private static String slash(Path path) {
        return path.toAbsolutePath().toString().replace('\\', '/');
    }

    private void serve(PortTest test) {
        new WebApplicationContextRunner(AnnotationConfigServletWebServerApplicationContext::new)
                .withConfiguration(AutoConfigurations.of(PropertyPlaceholderAutoConfiguration.class,
                        ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
                        WebMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class,
                        JacksonAutoConfiguration.class, ErrorMvcAutoConfiguration.class))
                .withUserConfiguration(FixedClock.class, LedgerDatabase.class, LedgerReadSettings.class,
                        PortfolioWorkbookSide.class, LedgerApi.class, LedgerBackup.class, LedgerEditor.class,
                        LedgerExporter.class, LedgerWebController.class, LocalOnlyFilter.class)
                .withPropertyValues("server.port=0", "server.address=127.0.0.1",
                        "stock.report.dir=" + slash(reports()), "stock.ledger.db-file=" + slash(db()),
                        "stock.ledger.backup-dir=" + slash(dir.resolve("backups")),
                        "stock.portfolio-now.file-path=" + slash(dir.resolve("portfolio-now.xlsx")))
                .run(context -> {
                    ServletWebServerApplicationContext server =
                            (ServletWebServerApplicationContext) context.getSourceApplicationContext();
                    test.run(server.getWebServer().getPort());
                });
    }

    private void prepare() throws Exception {
        Files.createDirectories(reports());
        Files.writeString(reports().resolve("portfolio-now.html"), PAGE);
        Files.write(reports().resolve("daily-briefing.xlsx"), "SECRET-CONTENT xlsx".getBytes(StandardCharsets.UTF_8));
        Files.writeString(reports().resolve("secret.txt"), "SECRET-CONTENT");
        LedgerTestDatabases.copy(LedgerTestDatabases.sample(dir.resolve("sample")), db());
    }

    // ---- 原始 HTTP ----

    record Response(int status, Map<String, String> headers, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    private static Response send(int port, String method, String path, String host, String... headers)
            throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            StringBuilder request = new StringBuilder(method + " " + path + " HTTP/1.1\r\n");
            if (host != null) {
                request.append("Host: ").append(host).append("\r\n");
            }
            for (String header : headers) {
                request.append(header).append("\r\n");
            }
            request.append("Content-Length: 0\r\nConnection: close\r\n\r\n");
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return parse(socket.getInputStream().readAllBytes());
        }
    }

    private static Response parse(byte[] raw) {
        int end = indexOf(raw, "\r\n\r\n", 0);
        String[] lines = new String(raw, 0, end, StandardCharsets.ISO_8859_1).split("\r\n");
        int status = Integer.parseInt(lines[0].split(" ")[1]);
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            headers.put(lines[i].substring(0, colon).strip().toLowerCase(Locale.ROOT),
                    lines[i].substring(colon + 1).strip());
        }
        byte[] body = java.util.Arrays.copyOfRange(raw, end + 4, raw.length);
        if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
            body = dechunk(body);
        }
        return new Response(status, headers, body);
    }

    private static byte[] dechunk(byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int position = 0;
        while (true) {
            int lineEnd = indexOf(body, "\r\n", position);
            int size = Integer.parseInt(new String(body, position, lineEnd - position, StandardCharsets.US_ASCII)
                    .split(";")[0].strip(), 16);
            position = lineEnd + 2;
            if (size == 0) {
                return out.toByteArray();
            }
            out.write(body, position, size);
            position += size + 2;
        }
    }

    private static int indexOf(byte[] data, String text, int from) {
        byte[] target = text.getBytes(StandardCharsets.US_ASCII);
        outer:
        for (int i = from; i <= data.length - target.length; i++) {
            for (int j = 0; j < target.length; j++) {
                if (data[i + j] != target[j]) {
                    continue outer;
                }
            }
            return i;
        }
        throw new IllegalStateException("找不到 " + text.replace("\r\n", "CRLF"));
    }

    // ---- AC-1 ----

    @SuppressWarnings("unchecked")
    private static Object yml(String resource, String path) throws Exception {
        try (InputStream input = LedgerWebServerTest.class.getResourceAsStream("/" + resource)) {
            Object node = new Yaml().load(input);
            for (String key : path.split("\\.")) {
                node = ((Map<String, Object>) node).get(key);
            }
            return node;
        }
    }

    @Test
    @DisplayName("AC-1：只綁 127.0.0.1、資料庫路徑；一次性 profile 仍然沒有網頁伺服器")
    void settings() throws Exception {
        assertEquals("127.0.0.1", yml("application.yml", "server.address"));
        assertNull(yml("application.yml", "server.port"));
        assertEquals("${LEDGER_DB_FILE:G:/ws_2026/stock/data/portfolio-ledger.db}",
                yml("application.yml", "stock.ledger.db-file"));
        for (String profile : List.of("backtest", "briefing-export", "ledger-import")) {
            assertEquals("none", yml("application-" + profile + ".yml", "spring.main.web-application-type"), profile);
        }
    }

    // ---- AC-2 ----

    @Test
    @DisplayName("AC-2：Host 只接受 localhost 與 127.0.0.1（埠不限、不分大小寫），其他回 403 且不含網頁與帳本資料")
    void hostCheck() throws Exception {
        prepare();
        serve(port -> {
            for (String path : List.of("/", "/api/ledger")) {
                for (String host : List.of("localhost:8080", "127.0.0.1:8080", "LOCALHOST:8001", "localhost")) {
                    Response response = send(port, "GET", path, host);
                    assertEquals(200, response.status(), path + " " + host);
                    assertTrue(response.text().contains(path.equals("/") ? "TEST-PAGE" : "AAA"), path + " " + host);
                }
                for (String host : List.of("evil.example", "evil.example:8080", "localhost.evil.example:8080",
                        "127.0.0.1.nip.io:8080", "[::1]:8080")) {
                    Response response = send(port, "GET", path, host);
                    assertEquals(403, response.status(), path + " " + host);
                    for (String secret : List.of("TEST-PAGE", "美股帳本", "AAA", "9877")) {
                        assertFalse(response.text().contains(secret), path + " " + host + " " + secret);
                    }
                }
            }
        });
    }

    // ---- AC-3 ----

    @Test
    @DisplayName("AC-3：只開放網頁這一個檔案，每次重新讀檔；其他檔案與路徑都拿不到")
    void onlyThePage() throws Exception {
        prepare();
        serve(port -> {
            Response page = send(port, "GET", "/", "localhost:8080");
            assertEquals(200, page.status());
            assertEquals("text/html;charset=UTF-8", page.header("Content-Type"));
            assertEquals("no-store", page.header("Cache-Control"));
            assertArrayEquals(Files.readAllBytes(reports().resolve("portfolio-now.html")), page.body());

            Files.writeString(reports().resolve("portfolio-now.html"), PAGE + "<p>CHANGED</p>");
            assertEquals(PAGE + "<p>CHANGED</p>", send(port, "GET", "/", "localhost:8080").text());
            assertEquals(200, send(port, "HEAD", "/", "localhost:8080").status());

            for (String path : List.of("/portfolio-now.html", "/daily-briefing.xlsx", "/secret.txt",
                    "/reports/secret.txt", "/%2e%2e/secret.txt", "/..%2fsecret.txt", "/reports/portfolio-now.html",
                    "/api/ledger/", "/error")) {
                Response response = send(port, "GET", path, "localhost:8080");
                assertTrue(response.status() == 404 || response.status() == 400, path + " " + response.status());
                assertFalse(response.text().contains("SECRET-CONTENT"), path);
                assertFalse(response.text().contains("TEST-PAGE"), path);
            }

            Files.delete(reports().resolve("portfolio-now.html"));
            Response missing = send(port, "GET", "/", "localhost:8080");
            assertEquals(404, missing.status());
            assertTrue(missing.text().contains(reports().resolve("portfolio-now.html").toAbsolutePath().toString()),
                    missing.text());
        });
    }

    // ---- AC-4 ----

    @Test
    @DisplayName("AC-4：只接受 GET；寫入方法回 405，資料庫不變；沒有 CORS 標頭")
    void readOnly() throws Exception {
        prepare();
        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db());
        serve(port -> {
            for (String path : List.of("/", "/api/ledger")) {
                for (String method : List.of("POST", "PUT", "PATCH", "DELETE")) {
                    Response response = send(port, method, path, "localhost:8080",
                            "Content-Type: application/json");
                    assertEquals(405, response.status(), method + " " + path);
                    assertFalse(response.text().contains("AAA"), method + " " + path);
                }
                Response cross = send(port, "GET", path, "localhost:8080", "Origin: https://evil.example");
                assertEquals(200, cross.status());
                assertNull(cross.header("Access-Control-Allow-Origin"), path);
                assertEquals("no-store", cross.header("Cache-Control"), path);
            }
        });
        assertEquals(before, LedgerTestDatabases.dump(db()));
    }
}
