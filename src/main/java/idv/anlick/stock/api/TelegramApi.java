package idv.anlick.stock.api;

import org.json.JSONObject;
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

    @Value("${telegram.token}")
    private String token;

    @Value("${telegram.chat-id}")
    private String chatId;

    @Value("${telegram.url}")
    private String url;

    /**
     * 發送純文字訊息到 yml 設定的 chat-id。
     *
     * @param text 要發送的訊息內容
     */
    @Async
    public void sendMessage(String text) {
        // url 為模板 "https://api.telegram.org/bot%s/sendMessage"，帶入 token
        String endpoint = String.format(url, token);

        // POST + JSON body：{"chat_id":..., "text":...}
        String body = new JSONObject()
                .put("chat_id", chatId)
                .put("text", text)
                .toString();

        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                System.err.println("Failed to send telegram message. Status code: "
                        + response.statusCode() + ", body: " + response.body());
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
