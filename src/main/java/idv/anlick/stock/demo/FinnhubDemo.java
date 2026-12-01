package idv.anlick.stock.demo;

import org.json.JSONObject;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

public class FinnhubDemo {

    public static void main(String[] args) {
        // 金鑰一律從環境變數讀取（.env.local 的 FINNHUB_API_KEY），不要寫死在程式碼裡
        String apiKey = System.getenv("FINNHUB_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            System.err.println("請先設定環境變數 FINNHUB_API_KEY（見 README.md 第 3 節）");
            return;
        }
        String quoteEndpoint = "https://finnhub.io/api/v1/quote?token=" + apiKey + "&symbol=";

        // request finnhub quoteEndpoint retrieve current price
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(java.net.URI.create(quoteEndpoint + "AAPL"))
                .GET()
                .build();
        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
            System.out.println("Response status code: " + response.statusCode());
            System.out.println("Response body: " + response.body());
            // 現有library 可parse json
            JSONObject jsonObject = new JSONObject(response.body());
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
