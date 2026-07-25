package idv.anlick.stock.demo;

import org.json.JSONObject;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

public class FinnhubDemo {

    public static void main(String[] args) {
        String apiKey = "REMOVED_API_KEY";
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
