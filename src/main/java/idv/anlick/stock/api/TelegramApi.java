package idv.anlick.stock.api;

import idv.anlick.stock.service.SignalStrength;
import jakarta.annotation.PreDestroy;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 發送 Telegram 訊息。訊息先進 {@link TelegramQueue}，由一個執行緒依序送出、失敗重試；
 * 超過 4096 字的由 {@link MessageSplitter} 分段。呼叫端不會等待送出，也不會收到例外。
 */
@Component
public class TelegramApi {

    private static final Logger log = LoggerFactory.getLogger(TelegramApi.class);

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    /** 送出請求到收到回應標頭；不包含讀回應內容的時間。 */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    /** 一次嘗試的總上限，包含讀完回應內容：只有一個送出執行緒，卡住一次就會卡住全部訊息。 */
    private static final Duration ATTEMPT_TIMEOUT = Duration.ofSeconds(30);

    /** false：完全不發 Telegram（sendMessage、sendSilentMessage 都只寫一行 debug log），回測模式使用。 */
    @Value("${telegram.enabled:true}")
    private boolean enabled = true;

    @Value("${telegram.token}")
    private String token;

    @Value("${telegram.chat-id}")
    private String chatId;

    @Value("${telegram.url}")
    private String url;

    /** true：沒有買進 / 賣出訊號的訊息（簡報、漲跌警示、摘要、財報提醒）以靜音送出。 */
    @Value("${telegram.silent-non-signal:true}")
    private boolean silentNonSignal;

    private final TelegramQueue queue;

    /** 不經過 Spring 時使用系統時鐘與預設的重試設定。 */
    public TelegramApi() {
        this(Clock.systemUTC(), Duration.ofMinutes(30), Duration.ofSeconds(1));
    }

    /**
     * @param retryTimeout 每則訊息從進佇列起最多重試多久
     * @param sendInterval 兩次嘗試的最短間隔
     */
    @Autowired
    public TelegramApi(
            Clock clock,
            @Value("${telegram.retry-timeout:30m}") Duration retryTimeout,
            @Value("${telegram.send-interval:1s}") Duration sendInterval) {
        this(new TelegramQueue(clock, retryTimeout, sendInterval));
    }

    TelegramApi(TelegramQueue queue) {
        this.queue = queue;
    }

    /**
     * 發送純文字訊息到 yml 設定的 chat-id。
     * 含「🟢 買進訊號」或「🔴 賣出訊號」的訊息正常響鈴；其他訊息在 silent-non-signal 開啟時靜音
     * （手機仍會收到通知，只是沒有聲音與震動）。
     *
     * @param text 要發送的訊息內容
     */
    public void sendMessage(String text) {
        postSafely(text, isSilent(text, silentNonSignal));
    }

    /**
     * 一律靜音送出，不看 silent-non-signal（🧪 模擬交易的訊息使用）。
     *
     * @param text 要發送的訊息內容
     */
    public void sendSilentMessage(String text) {
        postSafely(text, true);
    }

    static boolean isSilent(String text, boolean silentNonSignal) {
        return silentNonSignal && !SignalStrength.containsTradeSignal(text);
    }

    /** {"chat_id":..., "text":...}，靜音時加上 "disable_notification": true。 */
    static String body(String chatId, String text, boolean silent) {
        JSONObject json = new JSONObject()
                .put("chat_id", chatId)
                .put("text", text);
        if (silent) {
            json.put("disable_notification", true);
        }
        return json.toString();
    }

    /** 呼叫端還要接著寫訊號紀錄、跑模擬交易，Telegram 的任何問題都不能影響它們。 */
    private void postSafely(String text, boolean silent) {
        try {
            post(text, silent);
        } catch (Throwable e) {
            log.error("Telegram 訊息無法進佇列，不會補送，原因：{}，全文：\n{}", TelegramQueue.reason(e, this::mask),
                    mask(String.valueOf(text)));
        }
    }

    void post(String text, boolean silent) {
        if (!enabled) {
            log.debug("telegram.enabled=false; not sending a {} message", silent ? "silent" : "normal");
            return;
        }
        queue.submit(text, segment -> send(request(segment, silent)), this::mask);
    }

    private HttpRequest request(String text, boolean silent) {
        // url 為模板 "https://api.telegram.org/bot%s/sendMessage"，帶入 token
        String endpoint = String.format(url, token);
        return HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body(chatId, text, silent)))
                .build();
    }

    private String mask(String text) {
        return TokenMask.mask(token, text);
    }

    /** 實際送出 HTTP 請求（測試可以替換來計數）。從開始送到讀完回應內容最多 {@link #ATTEMPT_TIMEOUT}。 */
    HttpResponse<String> send(HttpRequest request) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        CompletableFuture<HttpResponse<String>> response =
                client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return response.get(ATTEMPT_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        } finally {
            // 逾時或程式關閉（中斷）時放掉連線；已經完成時沒有作用
            response.cancel(true);
        }
    }

    /** 程式關閉時停止送出，沒送出的訊息寫進 WARN log。 */
    @PreDestroy
    void shutdown() {
        queue.close();
    }
}
