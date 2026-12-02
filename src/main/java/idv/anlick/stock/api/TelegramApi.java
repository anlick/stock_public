package idv.anlick.stock.api;

import idv.anlick.stock.service.SignalStrength;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

@Component
public class TelegramApi {

    private static final Logger log = LoggerFactory.getLogger(TelegramApi.class);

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

    /**
     * 發送純文字訊息到 yml 設定的 chat-id。
     * 含「🟢 買進訊號」或「🔴 賣出訊號」的訊息正常響鈴；其他訊息在 silent-non-signal 開啟時靜音
     * （手機仍會收到通知，只是沒有聲音與震動）。
     *
     * @param text 要發送的訊息內容
     */
    @Async
    public void sendMessage(String text) {
        post(text, isSilent(text, silentNonSignal));
    }

    /**
     * 一律靜音送出，不看 silent-non-signal（🧪 模擬交易的訊息使用）。
     *
     * @param text 要發送的訊息內容
     */
    @Async
    public void sendSilentMessage(String text) {
        post(text, true);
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

    void post(String text, boolean silent) {
        if (!enabled) {
            log.debug("telegram.enabled=false; not sending a {} message", silent ? "silent" : "normal");
            return;
        }
        // url 為模板 "https://api.telegram.org/bot%s/sendMessage"，帶入 token
        String endpoint = String.format(url, token);

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body(chatId, text, silent)))
                    .build();
            HttpResponse<String> response = send(request);
            if (response.statusCode() != 200) {
                System.err.println("Failed to send telegram message. Status code: "
                        + response.statusCode() + ", body: " + response.body());
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /** 實際送出 HTTP 請求（測試可以替換來計數）。 */
    HttpResponse<String> send(HttpRequest request) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
