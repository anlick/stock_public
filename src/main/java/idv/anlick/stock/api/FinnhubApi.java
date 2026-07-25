package idv.anlick.stock.api;

import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

@Component
public class FinnhubApi {

    private static final Logger log = LoggerFactory.getLogger(FinnhubApi.class);

    private final String apiKey;
    private final String quoteEndpoint;
    private final Duration requestTimeout;
    private final HttpClient httpClient;

    public FinnhubApi(
            @Value("${finnhub.api-key}") String apiKey,
            @Value("${finnhub.quote-endpoint}") String quoteEndpoint,
            @Value("${finnhub.connect-timeout:10s}") Duration connectTimeout,
            @Value("${finnhub.request-timeout:10s}") Duration requestTimeout) {
        this.apiKey = apiKey;
        this.quoteEndpoint = quoteEndpoint;
        this.requestTimeout = requestTimeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .build();
    }

    public Optional<FinnhubQuote> getQuote(String symbol) {
        String encodedSymbol = URLEncoder.encode(symbol, StandardCharsets.UTF_8);
        String encodedApiKey = URLEncoder.encode(apiKey, StandardCharsets.UTF_8);
        String url = String.format(quoteEndpoint, encodedSymbol, encodedApiKey);

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(requestTimeout)
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                log.warn("Failed to get quote for {}. Status code: {}",
                        symbol, response.statusCode());
                return Optional.empty();
            }

            JSONObject json = new JSONObject(response.body());
            BigDecimal currentPrice = parseDecimal(json, "c");
            if (currentPrice == null) {
                log.warn("Finnhub quote for {} does not contain a valid current price", symbol);
                return Optional.empty();
            }
            return Optional.of(new FinnhubQuote(currentPrice, json.optLong("t", 0L)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while getting quote for {}", symbol);
        } catch (Exception e) {
            log.warn("Failed to get quote for {}: {}", symbol, e.getMessage());
        }
        return Optional.empty();
    }

    private BigDecimal parseDecimal(JSONObject json, String key) {
        Object value = json.opt(key);
        if (value == null || JSONObject.NULL.equals(value)) {
            return null;
        }
        try {
            return new BigDecimal(value.toString());
        } catch (NumberFormatException | JSONException e) {
            return null;
        }
    }
}
