package idv.anlick.stock.api;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 有總上限的 HTTP 請求：{@link HttpRequest#timeout} 只算到收到回應標頭，內容卡住時會一直等。 */
final class TimedHttp {

    /** 一次請求從送出到讀完回應內容的總上限。 */
    static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(30);

    private TimedHttp() {
    }

    /** 超過 {@link #TOTAL_TIMEOUT} 就取消連線，丟出 {@link TimeoutException}（訊息是 null）。 */
    static HttpResponse<String> send(HttpClient client, HttpRequest request) throws Exception {
        CompletableFuture<HttpResponse<String>> response =
                client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return response.get(TOTAL_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        } finally {
            // 逾時或程式關閉（中斷）時放掉連線；已經完成時沒有作用
            response.cancel(true);
        }
    }
}
