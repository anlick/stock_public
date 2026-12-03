package idv.anlick.stock.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import idv.anlick.stock.service.ledger.LedgerApi;
import idv.anlick.stock.service.ledger.LedgerDatabaseException;
import idv.anlick.stock.service.ledger.LedgerProblemLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Map;

/**
 * 帳本網頁（{@code http://localhost:8080/}）。只有兩個網址、只接受 GET（與 HEAD）：
 * <ul>
 *   <li>{@code GET /}：{@code ${stock.report.dir}/portfolio-now.html} 的原始位元組，每次請求重新讀檔。</li>
 *   <li>{@code GET /api/ledger}：帳本資料（{@link LedgerApi}），資料庫有問題時回 503 與 {@code {"error": "..."}}。</li>
 * </ul>
 * 其他網址與 Host 檢查在 {@link LocalOnlyFilter}。不設定 CORS。
 */
@RestController
@ConditionalOnWebApplication
public class LedgerWebController {

    static final String PAGE = "portfolio-now.html";
    static final MediaType HTML = MediaType.parseMediaType("text/html;charset=UTF-8");
    private static final MediaType TEXT = MediaType.parseMediaType("text/plain;charset=UTF-8");
    private static final Logger log = LoggerFactory.getLogger(LedgerWebController.class);

    private final LedgerApi api;
    private final Path page;
    private final ObjectMapper json = new ObjectMapper();
    private final LedgerProblemLog problems = new LedgerProblemLog(log, "Ledger API");

    public LedgerWebController(LedgerApi api, @Value("${stock.report.dir:./reports}") String reportDir) {
        this.api = api;
        this.page = Path.of(reportDir.strip()).toAbsolutePath().normalize().resolve(PAGE);
    }

    @GetMapping("/")
    public ResponseEntity<byte[]> page() {
        try {
            return ResponseEntity.ok().contentType(HTML).cacheControl(CacheControl.noStore())
                    .body(Files.readAllBytes(page));
        } catch (NoSuchFileException e) {
            return text(HttpStatus.NOT_FOUND, "找不到網頁檔：" + page);
        } catch (IOException e) {
            return text(HttpStatus.INTERNAL_SERVER_ERROR, "讀不到網頁檔：" + page + "（" + e.getMessage() + "）");
        }
    }

    @GetMapping("/api/ledger")
    public ResponseEntity<byte[]> ledger() throws JsonProcessingException {
        Map<String, Object> body;
        try {
            body = api.ledger();
        } catch (LedgerDatabaseException e) {
            // 資料庫不存在是匯入前的正常狀態，不記 log
            if (!e.isMissing()) {
                problems.failed(e.getMessage());
            }
            return json(HttpStatus.SERVICE_UNAVAILABLE, Map.of("error", e.getMessage()));
        }
        problems.succeeded(api.databaseFile());
        return json(HttpStatus.OK, body);
    }

    private ResponseEntity<byte[]> json(HttpStatus status, Object body) throws JsonProcessingException {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore()).body(json.writeValueAsBytes(body));
    }

    private static ResponseEntity<byte[]> text(HttpStatus status, String message) {
        return ResponseEntity.status(status).contentType(TEXT).cacheControl(CacheControl.noStore())
                .body(message.getBytes(StandardCharsets.UTF_8));
    }
}
