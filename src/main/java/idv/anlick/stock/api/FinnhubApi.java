package idv.anlick.stock.api;

import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.service.QuoteOutageMonitor;
import idv.anlick.stock.service.QuoteOutageMonitor.Source;
import org.json.JSONArray;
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
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Component
public class FinnhubApi {

    private static final Logger log = LoggerFactory.getLogger(FinnhubApi.class);

    private final String apiKey;
    private final String quoteEndpoint;
    private final String earningsEndpoint;
    private final Duration requestTimeout;
    private final HttpClient httpClient;
    private final QuoteOutageMonitor outageMonitor;

    public FinnhubApi(
            @Value("${finnhub.api-key}") String apiKey,
            @Value("${finnhub.quote-endpoint}") String quoteEndpoint,
            @Value("${finnhub.earnings-endpoint:https://finnhub.io/api/v1/calendar/earnings?from=%s&to=%s&symbol=%s&token=%s}")
            String earningsEndpoint,
            @Value("${finnhub.connect-timeout:10s}") Duration connectTimeout,
            @Value("${finnhub.request-timeout:10s}") Duration requestTimeout,
            QuoteOutageMonitor outageMonitor) {
        this.apiKey = apiKey;
        this.quoteEndpoint = quoteEndpoint;
        this.earningsEndpoint = earningsEndpoint;
        this.requestTimeout = requestTimeout;
        this.outageMonitor = outageMonitor;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .build();
    }

    public Optional<FinnhubQuote> getQuote(String symbol) {
        HttpRequest request;
        try {
            request = request(String.format(quoteEndpoint,
                    URLEncoder.encode(symbol, StandardCharsets.UTF_8),
                    URLEncoder.encode(apiKey, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            // 沒有送出請求，不算報價結果
            log.warn("Failed to get quote for {}: {}", symbol, reason(e));
            return Optional.empty();
        }

        Optional<FinnhubQuote> quote = Optional.empty();
        try {
            HttpResponse<String> response = send(request);
            if (response.statusCode() == 200) {
                quote = parseQuote(symbol, response.body());
            } else {
                log.warn("Failed to get quote for {}. Status code: {}",
                        symbol, response.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while getting quote for {}", symbol);
            return Optional.empty();
        } catch (Exception e) {
            log.warn("Failed to get quote for {}: {}", symbol, reason(e));
        }
        outageMonitor.quoteResult(Source.FINNHUB, quote.isPresent());
        return quote;
    }

    private static Optional<FinnhubQuote> parseQuote(String symbol, String body) {
        JSONObject json = new JSONObject(body);
        BigDecimal currentPrice = parseDecimal(json, "c");
        if (currentPrice == null) {
            log.warn("Finnhub quote for {} does not contain a valid current price", symbol);
            return Optional.empty();
        }
        return Optional.of(new FinnhubQuote(currentPrice, json.optLong("t", 0L)));
    }

    private HttpRequest request(String url) {
        return HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(requestTimeout)
                .GET()
                .build();
    }

    /** 實際送出 HTTP 請求（測試可以替換），總上限見 {@link TimedHttp}。 */
    HttpResponse<String> send(HttpRequest request) throws Exception {
        return TimedHttp.send(httpClient, request);
    }

    /** 寫進 log 的失敗原因：網址裡有金鑰，所以先遮蔽，也不把例外物件交給 logger。 */
    private String reason(Exception e) {
        return TelegramQueue.reason(e, text -> TokenMask.mask(apiKey, text));
    }

    /**
     * 查詢某檔股票在 [from, to] 之間的財報日；失敗時回傳 empty（與「查無財報」的空清單區分）。
     */
    public Optional<List<EarningsEvent>> getEarnings(String symbol, LocalDate from, LocalDate to) {
        HttpRequest request;
        try {
            request = request(String.format(earningsEndpoint,
                    from, to,
                    URLEncoder.encode(symbol, StandardCharsets.UTF_8),
                    URLEncoder.encode(apiKey, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            log.warn("Failed to get earnings for {}: {}", symbol, reason(e));
            return Optional.empty();
        }

        Optional<List<EarningsEvent>> earnings = Optional.empty();
        try {
            HttpResponse<String> response = send(request);
            if (response.statusCode() != 200) {
                log.warn("Failed to get earnings for {}. Status code: {}",
                        symbol, response.statusCode());
            } else {
                earnings = Optional.of(parseEarnings(symbol, response.body()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while getting earnings for {}", symbol);
            return Optional.empty();
        } catch (Exception e) {
            log.warn("Failed to get earnings for {}: {}", symbol, reason(e));
        }
        outageMonitor.requestEnded(Source.FINNHUB);
        return earnings;
    }

    static List<EarningsEvent> parseEarnings(String symbol, String body) {
        JSONArray calendar = new JSONObject(body).optJSONArray("earningsCalendar");
        if (calendar == null) {
            return List.of();
        }
        List<EarningsEvent> events = new ArrayList<>();
        for (int i = 0; i < calendar.length(); i++) {
            JSONObject item = calendar.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String eventSymbol = item.optString("symbol", symbol);
            if (!symbol.equalsIgnoreCase(eventSymbol)) {
                continue;
            }
            try {
                LocalDate date = LocalDate.parse(item.getString("date"));
                Object eps = item.opt("epsEstimate");
                BigDecimal epsEstimate = eps == null || JSONObject.NULL.equals(eps)
                        ? null : new BigDecimal(eps.toString());
                events.add(new EarningsEvent(symbol.toUpperCase(Locale.ROOT), date,
                        item.optString("hour", ""), epsEstimate));
            } catch (DateTimeParseException | JSONException | NumberFormatException e) {
                log.debug("Skipping malformed earnings row for {}: {}", symbol, item);
            }
        }
        events.sort(Comparator.comparing(EarningsEvent::date));
        return events;
    }

    private static BigDecimal parseDecimal(JSONObject json, String key) {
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
