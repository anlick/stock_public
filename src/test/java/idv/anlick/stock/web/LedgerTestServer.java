package idv.anlick.stock.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import idv.anlick.stock.service.ledger.LedgerApi;
import idv.anlick.stock.service.ledger.LedgerBackup;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerEditor;
import idv.anlick.stock.service.ledger.LedgerExporter;
import idv.anlick.stock.service.ledger.LedgerReadSettings;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import idv.anlick.stock.task.PortfolioWorkbookSide;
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 寫入介面的測試伺服器（規格 2b「共同測試資料」）：在 127.0.0.1 的隨機埠啟動內嵌 Tomcat，只放網頁與帳本相關的 bean，
 * 不讀 application.yml、不寫 log 檔。時鐘可以在測試中途改（{@link MutableClock}）。
 * 請求用原始的 HTTP，預設 {@code Host: localhost:<埠>}、{@code Origin: http://localhost:<埠>}、
 * {@code Content-Type: application/json}。資料都是虛構的範例帳本。
 */
final class LedgerTestServer {

    static final ObjectMapper JSON = new ObjectMapper();
    static final Instant NOW = Instant.parse("2026-12-04T01:00:30Z");

    /** 測試裡可以改時間的時鐘。 */
    static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void set(Instant instant) {
            now = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    interface PortTest {
        void run(int port) throws Exception;
    }

    record Response(int status, Map<String, String> headers, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        JsonNode json() throws IOException {
            return JSON.readTree(body);
        }
    }

    final Path dir;
    final MutableClock clock = new MutableClock(NOW);
    private final Path sample;
    private int port;
    /** 成功（200）的寫入次數，用來核對 log 的行數。 */
    int saved;
    /** 匯出用的類別（測試替身可以換成子類別，規格階段 3 AC-2）。 */
    Class<? extends LedgerExporter> exporter = LedgerExporter.class;

    /** @param sample 範例帳本（{@link LedgerTestDatabases#sample}），每次 {@link #reset()} 都從它複製 */
    LedgerTestServer(Path dir, Path sample) {
        this.dir = dir;
        this.sample = sample;
    }

    Path db() {
        return dir.resolve("data/portfolio-ledger.db");
    }

    Path backups() {
        return dir.resolve("backups");
    }

    Path reports() {
        return dir.resolve("reports");
    }

    Path workbook() {
        return dir.resolve("portfolio-now.xlsx");
    }

    static String slash(Path path) {
        return path.toAbsolutePath().toString().replace('\\', '/');
    }

    /** 資料庫換回範例帳本，刪掉備份資料夾，時鐘回到 {@link #NOW}。 */
    void reset() throws Exception {
        LedgerTestDatabases.copy(sample, db());
        for (String suffix : List.of("-wal", "-shm", "-journal")) {
            Files.deleteIfExists(Path.of(db() + suffix));
        }
        if (Files.isDirectory(backups())) {
            try (var files = Files.walk(backups())) {
                files.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
        clock.set(NOW);
    }

    /** 啟動伺服器跑 test；properties 可以蓋掉預設的設定（例如 stock.ledger.backup-dir）。 */
    void serve(PortTest test, String... properties) throws Exception {
        Files.createDirectories(reports());
        Files.writeString(reports().resolve("portfolio-now.html"), "<!DOCTYPE html><title>TEST-PAGE</title>");
        List<String> values = new ArrayList<>(List.of("server.port=0", "server.address=127.0.0.1",
                "stock.report.dir=" + slash(reports()), "stock.ledger.db-file=" + slash(db()),
                "stock.ledger.backup-dir=" + slash(backups()),
                "stock.portfolio-now.file-path=" + slash(workbook())));
        values.addAll(Arrays.asList(properties));
        new WebApplicationContextRunner(AnnotationConfigServletWebServerApplicationContext::new)
                .withConfiguration(AutoConfigurations.of(PropertyPlaceholderAutoConfiguration.class,
                        ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
                        WebMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class,
                        JacksonAutoConfiguration.class, ErrorMvcAutoConfiguration.class))
                .withBean(Clock.class, () -> clock)
                .withUserConfiguration(LedgerDatabase.class, LedgerReadSettings.class, PortfolioWorkbookSide.class,
                        LedgerApi.class, LedgerBackup.class, LedgerEditor.class, exporter, LedgerWebController.class,
                        LocalOnlyFilter.class, EncodedSlashCustomizer.class)
                .withPropertyValues(values.toArray(String[]::new))
                .run(context -> {
                    if (context.getStartupFailure() != null) {
                        throw context.getStartupFailure();
                    }
                    port = ((ServletWebServerApplicationContext) context.getSourceApplicationContext())
                            .getWebServer().getPort();
                    test.run(port);
                });
    }

    // ---- 請求 ----

    String localhost() {
        return "localhost:" + port;
    }

    /** 預設的寫入請求。 */
    Response post(String body) throws IOException {
        Response response = send(port, "POST", "/api/ledger/edit", localhost(), body,
                "Origin: http://" + localhost(), "Content-Type: application/json");
        if (response.status() == 200) {
            saved++;
        }
        return response;
    }

    /** 帶目前 revision 的寫入請求；row 是 JSON 物件的原文，null 表示不放。 */
    Response edit(String table, String action, Integer seq, String row, String... extra) throws IOException {
        StringBuilder body = new StringBuilder("{\"revision\":" + revision() + ",\"table\":\"" + table
                + "\",\"action\":\"" + action + "\"");
        if (seq != null) {
            body.append(",\"seq\":").append(seq);
        }
        if (row != null) {
            body.append(",\"row\":").append(row);
        }
        for (String each : extra) {
            body.append(',').append(each);
        }
        return post(body.append('}').toString());
    }

    Response add(String table, String row) throws IOException {
        return edit(table, "add", null, row);
    }

    Response update(String table, int seq, String row) throws IOException {
        return edit(table, "update", seq, row);
    }

    Response delete(String table, int seq) throws IOException {
        return edit(table, "delete", seq, null);
    }

    /** 200，回傳回應的 JSON。 */
    JsonNode ok(Response response) throws IOException {
        assertEquals(200, response.status(), response.text());
        return response.json();
    }

    /** 失敗的狀態碼與 JSON（只有 error 與額外的欄位）。 */
    JsonNode fails(int status, Response response) throws IOException {
        assertEquals(status, response.status(), response.text());
        assertEquals("application/json", response.header("Content-Type"), response.text());
        JsonNode json = response.json();
        assertEquals(true, json.get("error").isTextual(), response.text());
        return json;
    }

    Response get(String path) throws IOException {
        return send(port, "GET", path, localhost(), null);
    }

    /** GET /api/ledger（200）。 */
    JsonNode ledger() throws IOException {
        Response response = get("/api/ledger");
        assertEquals(200, response.status(), response.text());
        return response.json();
    }

    long revision() throws IOException {
        Response response = get("/api/ledger");
        return response.status() == 200 ? response.json().get("revision").asLong() : 0;
    }

    static Response send(int port, String method, String path, String host, String body, String... headers)
            throws IOException {
        byte[] content = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(15_000);
            StringBuilder request = new StringBuilder(method + " " + path + " HTTP/1.1\r\n");
            if (host != null) {
                request.append("Host: ").append(host).append("\r\n");
            }
            for (String header : headers) {
                request.append(header).append("\r\n");
            }
            request.append("Content-Length: ").append(content.length).append("\r\nConnection: close\r\n\r\n");
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(content);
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
            String name = lines[i].substring(0, colon).strip().toLowerCase(Locale.ROOT);
            String value = lines[i].substring(colon + 1).strip();
            headers.merge(name, value, (a, b) -> a + ", " + b);
        }
        byte[] body = Arrays.copyOfRange(raw, end + 4, raw.length);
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
}
