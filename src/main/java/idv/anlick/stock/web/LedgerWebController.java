package idv.anlick.stock.web;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import idv.anlick.stock.service.ledger.LedgerApi;
import idv.anlick.stock.service.ledger.LedgerDatabaseException;
import idv.anlick.stock.service.ledger.LedgerEditException;
import idv.anlick.stock.service.ledger.LedgerEditor;
import idv.anlick.stock.service.ledger.LedgerExportException;
import idv.anlick.stock.service.ledger.LedgerExporter;
import idv.anlick.stock.service.ledger.LedgerProblemLog;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 帳本網頁（{@code http://localhost:8080/}）：
 * <ul>
 *   <li>{@code GET /}：{@code ${stock.report.dir}/portfolio-now.html} 的原始位元組，每次請求重新讀檔。</li>
 *   <li>{@code GET /api/ledger}：帳本資料（{@link LedgerApi}），資料庫有問題時回 503 與 {@code {"error": "..."}}。</li>
 *   <li>{@code POST /api/ledger/edit}：網頁記帳（{@link LedgerEditor}），新增、修改、刪除一列。
 *       成功回 {@code {"revision", "seq", "warnings"}}；失敗一律是 {@code {"error": "..."}}，資料庫不變。</li>
 *   <li>{@code POST /api/ledger/export}：匯出 xlsx（{@link LedgerExporter}），請求內容是 {@code {}}。
 *       成功回匯出檔的路徑、延伸的區域、warnings 與 differences；失敗一律是 {@code {"error": "..."}}，不產生檔案，
 *       資料庫與底稿都不變。</li>
 *   <li>{@code POST /api/ledger/what-if}：排除交易試算（{@link LedgerApi#whatIf}），請求內容是 {@code {"exclude": [seq, …]}}。
 *       只讀：成功回 {@code GET /api/ledger} 的全部欄位加上 {@code whatIf}；格式錯誤 400，資料庫的錯誤與非預期的例外
 *       和 {@code GET} 相同。不保存排除清單。</li>
 * </ul>
 * 其他網址、Host、Origin、Content-Type 的檢查在 {@link LocalOnlyFilter}。不設定 CORS。
 * 計算、組 JSON、寫入時遇到非預期的例外回 503 與固定訊息；log 只記例外的類別，同一個類別連續發生只記一次 WARN。
 */
@RestController
@ConditionalOnWebApplication
public class LedgerWebController {

    static final String PAGE = "portfolio-now.html";
    static final MediaType HTML = MediaType.parseMediaType("text/html;charset=UTF-8");
    static final String UNEXPECTED = "主程式處理帳本資料時發生非預期的錯誤，原因的類別記在主程式的 log";
    /** 寫入請求的大小上限（一列的 JSON 不到 1 KB）。 */
    static final int MAX_BODY = 64 * 1024;
    /** 試算請求的格式錯誤（不含請求內容）。 */
    static final String WHAT_IF_FORMAT = "內容要是 {\"exclude\": [seq, …]}，seq 是 1 以上的整數";
    private static final MediaType TEXT = MediaType.parseMediaType("text/plain;charset=UTF-8");
    private static final Logger log = LoggerFactory.getLogger(LedgerWebController.class);

    private final LedgerApi api;
    private final LedgerEditor editor;
    private final LedgerExporter exporter;
    private final Path page;
    private final ObjectMapper json = new ObjectMapper();
    private final ObjectMapper reader = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final LedgerProblemLog problems = new LedgerProblemLog(log, "Ledger API");

    public LedgerWebController(LedgerApi api, LedgerEditor editor, LedgerExporter exporter,
                               @Value("${stock.report.dir:./reports}") String reportDir) {
        this.api = api;
        this.editor = editor;
        this.exporter = exporter;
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
        byte[] body;
        try {
            body = json.writeValueAsBytes(api.ledger());
        } catch (LedgerDatabaseException e) {
            return unavailable(e);
        } catch (JsonProcessingException | RuntimeException e) {
            return unexpected(e);
        }
        problems.succeeded(api.databaseFile());
        return bytes(HttpStatus.OK, body);
    }

    @PostMapping("/api/ledger/edit")
    public ResponseEntity<byte[]> edit(HttpServletRequest request) throws JsonProcessingException {
        JsonNode body;
        try {
            body = body(request);
        } catch (BadRequest e) {
            return json(HttpStatus.BAD_REQUEST, Map.of("error", e.getMessage()));
        }
        LedgerEditor.Result result;
        try {
            result = editor.edit(body);
        } catch (LedgerEditException e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("error", e.getMessage());
            error.putAll(e.details());
            return json(HttpStatus.valueOf(e.status()), error);
        } catch (LedgerDatabaseException e) {
            return unavailable(e);
        } catch (RuntimeException e) {
            return unexpected(e);
        }
        problems.succeeded(api.databaseFile());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("revision", result.revision());
        response.put("seq", result.seq());
        response.put("warnings", result.warnings());
        return json(HttpStatus.OK, response);
    }

    @PostMapping("/api/ledger/export")
    public ResponseEntity<byte[]> export(HttpServletRequest request) throws JsonProcessingException {
        try {
            if (!body(request).isEmpty()) {
                return json(HttpStatus.BAD_REQUEST, Map.of("error", "內容要是空的 JSON 物件 {}"));
            }
        } catch (BadRequest e) {
            return json(HttpStatus.BAD_REQUEST, Map.of("error", e.getMessage()));
        }
        LedgerExporter.Result result;
        try {
            result = exporter.export();
        } catch (LedgerExportException e) {
            // 409 的 log 由匯出的類別記；503（底稿或報表資料夾）照 2a 的去重方式記
            if (e.status() == 503) {
                problems.failed(e.getMessage());
            }
            return json(HttpStatus.valueOf(e.status()), Map.of("error", e.getMessage()));
        } catch (LedgerDatabaseException e) {
            return unavailable(e);
        } catch (RuntimeException e) {
            return unexpected(e);
        }
        problems.succeeded(api.databaseFile());
        return json(HttpStatus.OK, result.json());
    }

    /** 排除交易試算：只讀，成功時不記 log（和 {@code GET} 相同）。 */
    @PostMapping("/api/ledger/what-if")
    public ResponseEntity<byte[]> whatIf(HttpServletRequest request) throws JsonProcessingException {
        List<Integer> exclude;
        try {
            exclude = exclude(body(request));
        } catch (BadRequest e) {
            return json(HttpStatus.BAD_REQUEST, Map.of("error", e.getMessage()));
        }
        byte[] body;
        try {
            body = json.writeValueAsBytes(api.whatIf(exclude));
        } catch (LedgerDatabaseException e) {
            return unavailable(e);
        } catch (JsonProcessingException | RuntimeException e) {
            return unexpected(e);
        }
        problems.succeeded(api.databaseFile());
        return bytes(HttpStatus.OK, body);
    }

    /** {@code {"exclude": [seq, …]}}：只有這一個鍵，每一個元素都是 1 以上、int 範圍內的 JSON 整數。 */
    private static List<Integer> exclude(JsonNode body) throws BadRequest {
        JsonNode list = body.get("exclude");
        if (body.size() != 1 || list == null || !list.isArray()) {
            throw new BadRequest(WHAT_IF_FORMAT);
        }
        List<Integer> seqs = new ArrayList<>();
        for (JsonNode item : list) {
            if (!item.isIntegralNumber() || !item.canConvertToInt() || item.intValue() < 1) {
                throw new BadRequest(WHAT_IF_FORMAT);
            }
            seqs.add(item.intValue());
        }
        return seqs;
    }

    /** POST 請求（寫入、匯出、試算）的內容：大小上限內、正確的 JSON 物件。 */
    private JsonNode body(HttpServletRequest request) throws BadRequest {
        JsonNode body;
        try (InputStream input = request.getInputStream()) {
            byte[] bytes = input.readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) {
                throw new BadRequest("內容太大");
            }
            body = reader.readTree(bytes);
        } catch (JsonProcessingException e) {
            // 不回傳解析器的訊息（可能帶有內容）
            throw new BadRequest("內容不是正確的 JSON");
        } catch (IOException e) {
            throw new BadRequest("讀不到請求的內容");
        }
        if (body == null || !body.isObject()) {
            throw new BadRequest("內容要是 JSON 物件");
        }
        return body;
    }

    /** 400 的原因（給人看的訊息，不含請求內容）。 */
    private static final class BadRequest extends Exception {
        BadRequest(String message) {
            super(message, null, false, false);
        }
    }

    private ResponseEntity<byte[]> unavailable(LedgerDatabaseException e) throws JsonProcessingException {
        // 資料庫不存在是匯入前的正常狀態，不記 log
        if (!e.isMissing()) {
            problems.failed(e.getMessage());
        }
        return json(HttpStatus.SERVICE_UNAVAILABLE, Map.of("error", e.getMessage()));
    }

    /** 非預期的例外：訊息與堆疊可能含金額，log 只記類別名稱。 */
    private ResponseEntity<byte[]> unexpected(Exception e) throws JsonProcessingException {
        problems.failed("unexpected " + e.getClass().getName());
        return json(HttpStatus.SERVICE_UNAVAILABLE, Map.of("error", UNEXPECTED));
    }

    private ResponseEntity<byte[]> json(HttpStatus status, Object body) throws JsonProcessingException {
        return bytes(status, json.writeValueAsBytes(body));
    }

    private static ResponseEntity<byte[]> bytes(HttpStatus status, byte[] body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<byte[]> text(HttpStatus status, String message) {
        return ResponseEntity.status(status).contentType(TEXT).cacheControl(CacheControl.noStore())
                .body(message.getBytes(StandardCharsets.UTF_8));
    }
}
