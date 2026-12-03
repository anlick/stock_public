package idv.anlick.stock.api;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.service.MarketHoursService;
import idv.anlick.stock.service.QuoteOutageMonitor;
import idv.anlick.stock.service.QuoteOutageMonitor.Source;
import org.json.JSONArray;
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
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * 透過 Yahoo Finance 圖表端點取得含盤前 / 盤後的 1 分鐘 K 線。
 * Finnhub 免費版的 /quote 不提供延長交易時段價格，所以盤前盤後警示改用這個來源。
 * 這是非官方端點，格式可能變動；解析失敗時只記 log，不影響其他排程。
 */
@Component
public class YahooChartApi {

    private static final Logger log = LoggerFactory.getLogger(YahooChartApi.class);

    private final String chartEndpoint;
    private final String dailyEndpoint;
    private final String historyEndpoint;
    private final Duration requestTimeout;
    private final HttpClient httpClient;
    private final MarketHoursService marketHours;
    private final QuoteOutageMonitor outageMonitor;

    public YahooChartApi(
            MarketHoursService marketHours,
            @Value("${yahoo.chart-endpoint:https://query1.finance.yahoo.com/v8/finance/chart/%s?interval=1m&range=1d&includePrePost=true}")
            String chartEndpoint,
            @Value("${yahoo.daily-endpoint:https://query1.finance.yahoo.com/v8/finance/chart/%s?interval=1d&range=1y}")
            String dailyEndpoint,
            @Value("${yahoo.history-endpoint:https://query1.finance.yahoo.com/v8/finance/chart/%s?interval=1d&period1=%d&period2=%d}")
            String historyEndpoint,
            @Value("${yahoo.connect-timeout:10s}") Duration connectTimeout,
            @Value("${yahoo.request-timeout:10s}") Duration requestTimeout,
            QuoteOutageMonitor outageMonitor) {
        this.marketHours = marketHours;
        this.outageMonitor = outageMonitor;
        this.chartEndpoint = chartEndpoint;
        this.dailyEndpoint = dailyEndpoint;
        this.historyEndpoint = historyEndpoint;
        this.requestTimeout = requestTimeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .build();
    }

    /**
     * 盤前盤後警示與持股買賣點提醒都會每分鐘查同一批代號；
     * 45 秒內重複查詢同一代號時直接沿用上一次的回應，減少對 Yahoo 的呼叫。
     */
    private static final Duration QUOTE_CACHE_TTL = Duration.ofSeconds(45);
    private final Map<String, CachedBody> quoteCache = new ConcurrentHashMap<>();

    public Optional<ExtendedHoursQuote> getQuote(String symbol, Instant now) {
        Optional<ParsedChart> chart = Optional.empty();
        boolean requested = false;
        try {
            Reply reply = quoteReply(symbol, now);
            requested = reply.requested();
            chart = reply.body().flatMap(body -> parseChart(symbol, body, now));
        } catch (Exception e) {
            log.warn("Cannot parse Yahoo chart for {}: {}", symbol, reason(e));
        }
        if (requested) {
            outageMonitor.quoteResult(Source.YAHOO, chart.isPresent());
        }
        // 順便把當日正常交易時段交給 MarketHoursService，盤中警示據此判斷是否運作
        chart.filter(parsed -> parsed.regularStart() != null)
                .ifPresent(parsed -> marketHours.recordRegularWindow(
                        parsed.regularStart(), parsed.regularEnd(), now));
        return chart.map(ParsedChart::quote);
    }

    /**
     * date（紐約時間）當天第一根有成交價的 1 分鐘 K：先找盤前，盤前完全沒有成交時就是盤中第一根。
     * 只看日期等於 date、而且不晚於 now 的 K 棒；盤後的 K 棒不算。還沒有任何成交時為 empty。
     * 與 {@link #getQuote} 共用 45 秒的回應快取。
     */
    public Optional<FirstTrade> getFirstTrade(String symbol, LocalDate date, Instant now) {
        try {
            return quoteReply(symbol, now).body().flatMap(body -> parseFirstTrade(symbol, body, date, now));
        } catch (Exception e) {
            log.warn("Cannot parse Yahoo chart for {}: {}", symbol, reason(e));
            return Optional.empty();
        }
    }

    /** 一根 1 分鐘 K 的收盤價與時間。 */
    public record FirstTrade(BigDecimal price, Instant time) {
    }

    static Optional<FirstTrade> parseFirstTrade(String symbol, String body, LocalDate date, Instant now) {
        JSONObject chart = new JSONObject(body).optJSONObject("chart");
        JSONArray results = chart == null ? null : chart.optJSONArray("result");
        if (results == null || results.isEmpty()) {
            log.warn("Yahoo chart for {} has no result", symbol);
            return Optional.empty();
        }
        JSONObject result = results.getJSONObject(0);
        JSONObject meta = result.optJSONObject("meta");
        JSONObject periods = meta == null ? null : meta.optJSONObject("currentTradingPeriod");
        Window regular = periods == null ? null : Window.of(periods.optJSONObject("regular"));
        // 盤後的成交不算「當天第一根」：只有正常時段的結束時間也是 date 這天時才排除
        Instant regularEnd = regular != null
                && regular.end().atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate().equals(date)
                ? regular.end() : null;

        JSONArray timestamps = result.optJSONArray("timestamp");
        JSONArray closes = closes(result);
        if (timestamps == null || closes == null) {
            return Optional.empty();
        }
        FirstTrade first = null;
        int count = Math.min(timestamps.length(), closes.length());
        for (int i = 0; i < count; i++) {
            Instant barTime = Instant.ofEpochSecond(timestamps.optLong(i));
            if (barTime.isAfter(now)
                    || !barTime.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate().equals(date)
                    || (regularEnd != null && !barTime.isBefore(regularEnd))) {
                continue;
            }
            BigDecimal close = decimalAt(closes, i);
            if (close == null || close.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            if (first == null || barTime.isBefore(first.time())) {
                first = new FirstTrade(close, barTime);
            }
        }
        return Optional.ofNullable(first);
    }

    /**
     * 近一年的日 K 線，舊到新。今天（紐約時間）尚未收完的那根會被排除，
     * 讓盤中呼叫與收盤後呼叫得到一致的結果。
     */
    public List<DailyBar> getDailyBars(String symbol, Instant now) {
        return getDailyBars(symbol, now, false);
    }

    /**
     * @param includeToday true 時保留今天的日 K；只應在今天收盤後呼叫（收盤訊號用）
     */
    public List<DailyBar> getDailyBars(String symbol, Instant now, boolean includeToday) {
        LocalDate today = now.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
        LocalDate excludeFrom = includeToday ? today.plusDays(1) : today;
        return fetch(dailyEndpoint, symbol).body()
                .map(body -> parseDailyBars(symbol, body, excludeFrom))
                .orElse(List.of());
    }

    /**
     * 日期區間 [from, to]（紐約時間）的日 K，舊到新（回測用）。period1 = from 00:00、period2 = to 隔天 00:00（紐約）。
     * 呼叫失敗（非 200、連線錯誤）或回應沒有任何日 K 時為 empty，和「成功但區間內沒有資料」一樣當作抓不到。
     */
    public Optional<List<DailyBar>> getDailyBarsBetween(String symbol, LocalDate from, LocalDate to) {
        return fetchUrl(historyUrl(historyEndpoint, symbol, from, to), symbol).body()
                .map(body -> parseDailyBarsBetween(symbol, body, from, to))
                .filter(bars -> !bars.isEmpty());
    }

    static String historyUrl(String endpoint, String symbol, LocalDate from, LocalDate to) {
        long period1 = from.atStartOfDay(ExtendedHoursQuote.NEW_YORK).toEpochSecond();
        long period2 = to.plusDays(1).atStartOfDay(ExtendedHoursQuote.NEW_YORK).toEpochSecond();
        return String.format(endpoint, URLEncoder.encode(symbol, StandardCharsets.UTF_8), period1, period2);
    }

    /** 只留日期在 [from, to] 之間的日 K。 */
    static List<DailyBar> parseDailyBarsBetween(String symbol, String body, LocalDate from, LocalDate to) {
        return parseDailyBars(symbol, body, to.plusDays(1)).stream()
                .filter(bar -> !bar.date().isBefore(from))
                .toList();
    }

    private Reply quoteReply(String symbol, Instant now) {
        CachedBody cached = quoteCache.get(symbol);
        if (cached != null && !now.isBefore(cached.fetchedAt())
                && now.isBefore(cached.fetchedAt().plus(QUOTE_CACHE_TTL))) {
            return new Reply(Optional.of(cached.body()), false);
        }
        Reply reply = fetch(chartEndpoint, symbol);
        reply.body().ifPresent(value -> quoteCache.put(symbol, new CachedBody(now, value)));
        return reply;
    }

    private record CachedBody(Instant fetchedAt, String body) {
    }

    /**
     * @param body      回應內容；失敗時為 empty
     * @param requested 真的送出了 HTTP 而且有結果（快取命中、執行緒被中斷、網址格式錯誤都是 false）
     */
    private record Reply(Optional<String> body, boolean requested) {
    }

    private Reply fetch(String endpoint, String symbol) {
        return fetchUrl(String.format(endpoint, URLEncoder.encode(symbol, StandardCharsets.UTF_8)), symbol);
    }

    private Reply fetchUrl(String url, String symbol) {
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(requestTimeout)
                    .header("User-Agent", "Mozilla/5.0")
                    .GET()
                    .build();
        } catch (Exception e) {
            log.warn("Failed to get Yahoo chart for {}: {}", symbol, reason(e));
            return new Reply(Optional.empty(), false);
        }

        Optional<String> body = Optional.empty();
        try {
            HttpResponse<String> response = send(request);
            if (response.statusCode() == 200) {
                body = Optional.of(response.body());
            } else {
                log.warn("Failed to get Yahoo chart for {}. Status code: {}",
                        symbol, response.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while getting Yahoo chart for {}", symbol);
            return new Reply(Optional.empty(), false);
        } catch (Exception e) {
            log.warn("Failed to get Yahoo chart for {}: {}", symbol, reason(e));
        }
        outageMonitor.requestEnded(Source.YAHOO);
        return new Reply(body, true);
    }

    /** 實際送出 HTTP 請求（測試可以替換），總上限見 {@link TimedHttp}。 */
    HttpResponse<String> send(HttpRequest request) throws Exception {
        return TimedHttp.send(httpClient, request);
    }

    /** 寫進 log 的失敗原因，一定有例外類別名稱（逾時的訊息是 null）。 */
    private static String reason(Exception e) {
        return TelegramQueue.reason(e, UnaryOperator.identity());
    }

    static List<DailyBar> parseDailyBars(String symbol, String body, LocalDate excludeFrom) {
        try {
            JSONObject chart = new JSONObject(body).optJSONObject("chart");
            JSONArray results = chart == null ? null : chart.optJSONArray("result");
            if (results == null || results.isEmpty()) {
                log.warn("Yahoo daily chart for {} has no result", symbol);
                return List.of();
            }
            JSONObject result = results.getJSONObject(0);
            JSONArray timestamps = result.optJSONArray("timestamp");
            JSONObject indicators = result.optJSONObject("indicators");
            JSONArray quotes = indicators == null ? null : indicators.optJSONArray("quote");
            JSONObject quote = quotes == null || quotes.isEmpty() ? null : quotes.optJSONObject(0);
            if (timestamps == null || quote == null) {
                return List.of();
            }
            JSONArray opens = quote.optJSONArray("open");
            JSONArray highs = quote.optJSONArray("high");
            JSONArray lows = quote.optJSONArray("low");
            JSONArray closes = quote.optJSONArray("close");
            JSONArray volumes = quote.optJSONArray("volume");
            if (highs == null || lows == null || closes == null) {
                return List.of();
            }

            List<DailyBar> bars = new ArrayList<>();
            int count = Math.min(timestamps.length(),
                    Math.min(highs.length(), Math.min(lows.length(), closes.length())));
            for (int i = 0; i < count; i++) {
                LocalDate date = Instant.ofEpochSecond(timestamps.optLong(i))
                        .atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
                if (!date.isBefore(excludeFrom)) {
                    continue;
                }
                BigDecimal high = decimalAt(highs, i);
                BigDecimal low = decimalAt(lows, i);
                BigDecimal close = decimalAt(closes, i);
                if (high == null || low == null || close == null
                        || close.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                long volume = volumes == null ? 0L : Math.max(0L, volumes.optLong(i, 0L));
                BigDecimal open = opens == null || i >= opens.length() ? null : decimalAt(opens, i);
                bars.add(new DailyBar(date, open, high, low, close, volume));
            }
            return bars;
        } catch (Exception e) {
            log.warn("Cannot parse Yahoo daily chart for {}: {}", symbol, reason(e));
            return List.of();
        }
    }

    /**
     * 解析圖表回應。時段由 meta.currentTradingPeriod 判斷，因此提早收盤、休市日都會正確處理。
     */
    static Optional<ExtendedHoursQuote> parse(String symbol, String body, Instant now) {
        return parseChart(symbol, body, now).map(ParsedChart::quote);
    }

    static Optional<ParsedChart> parseChart(String symbol, String body, Instant now) {
        JSONObject chart = new JSONObject(body).optJSONObject("chart");
        JSONArray results = chart == null ? null : chart.optJSONArray("result");
        if (results == null || results.isEmpty()) {
            log.warn("Yahoo chart for {} has no result", symbol);
            return Optional.empty();
        }
        JSONObject result = results.getJSONObject(0);
        JSONObject meta = result.optJSONObject("meta");
        JSONObject periods = meta == null ? null : meta.optJSONObject("currentTradingPeriod");
        if (periods == null) {
            log.warn("Yahoo chart for {} has no trading period", symbol);
            return Optional.empty();
        }

        Window pre = Window.of(periods.optJSONObject("pre"));
        Window regular = Window.of(periods.optJSONObject("regular"));
        Window post = Window.of(periods.optJSONObject("post"));
        Instant regularStart = regular == null ? null : regular.start();
        Instant regularEnd = regular == null ? null : regular.end();

        MarketSession session;
        Window window;
        if (pre != null && pre.contains(now)) {
            session = MarketSession.PRE;
            window = pre;
        } else if (regular != null && regular.contains(now)) {
            session = MarketSession.REGULAR;
            window = regular;
        } else if (post != null && post.contains(now)) {
            session = MarketSession.POST;
            window = post;
        } else {
            return Optional.of(new ParsedChart(new ExtendedHoursQuote(
                    symbol, MarketSession.CLOSED, null, null, null, null, null),
                    regularStart, regularEnd));
        }

        BigDecimal regularMarketPrice = decimal(meta, "regularMarketPrice");
        BigDecimal previousClose = decimal(meta, "chartPreviousClose");
        if (previousClose == null) {
            previousClose = decimal(meta, "previousClose");
        }
        BigDecimal reference = switch (session) {
            // 盤前時 regularMarketPrice 是前一交易日收盤價；
            // 若它的時間落在本日盤前之後（資料異常），改用 previousClose
            case PRE -> meta.optLong("regularMarketTime", 0L) <= pre.start().getEpochSecond()
                    ? regularMarketPrice : previousClose;
            case REGULAR -> previousClose;
            // 盤後時 regularMarketPrice 就是當日正常時段收盤價
            default -> regularMarketPrice;
        };

        BigDecimal lastPrice = null;
        Instant lastTradeTime = null;
        JSONArray timestamps = result.optJSONArray("timestamp");
        JSONArray closes = closes(result);
        if (timestamps != null && closes != null) {
            int count = Math.min(timestamps.length(), closes.length());
            for (int i = count - 1; i >= 0; i--) {
                Instant barTime = Instant.ofEpochSecond(timestamps.optLong(i));
                if (!window.contains(barTime) || barTime.isAfter(now)) {
                    continue;
                }
                BigDecimal close = decimalAt(closes, i);
                if (close != null && close.compareTo(BigDecimal.ZERO) > 0) {
                    lastPrice = close;
                    lastTradeTime = barTime;
                    break;
                }
            }
        }
        if (session == MarketSession.REGULAR && lastPrice == null) {
            lastPrice = regularMarketPrice;
        }

        return Optional.of(new ParsedChart(new ExtendedHoursQuote(
                symbol, session, window.start(), window.end(),
                reference, lastPrice, lastTradeTime),
                regularStart, regularEnd));
    }

    /** 解析結果：本時段報價，加上當日正常交易時段（Yahoo 未提供時為 null）。 */
    record ParsedChart(ExtendedHoursQuote quote, Instant regularStart, Instant regularEnd) {
    }

    private static JSONArray closes(JSONObject result) {
        JSONObject indicators = result.optJSONObject("indicators");
        JSONArray quotes = indicators == null ? null : indicators.optJSONArray("quote");
        if (quotes == null || quotes.isEmpty()) {
            return null;
        }
        JSONObject quote = quotes.optJSONObject(0);
        return quote == null ? null : quote.optJSONArray("close");
    }

    private static BigDecimal decimal(JSONObject json, String key) {
        Object value = json.opt(key);
        if (value == null || JSONObject.NULL.equals(value)) {
            return null;
        }
        try {
            return new BigDecimal(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static BigDecimal decimalAt(JSONArray array, int index) {
        Object value = array.opt(index);
        if (value == null || JSONObject.NULL.equals(value)) {
            return null;
        }
        try {
            return new BigDecimal(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record Window(Instant start, Instant end) {

        static Window of(JSONObject json) {
            if (json == null || !json.has("start") || !json.has("end")) {
                return null;
            }
            return new Window(Instant.ofEpochSecond(json.getLong("start")),
                    Instant.ofEpochSecond(json.getLong("end")));
        }

        boolean contains(Instant time) {
            return !time.isBefore(start) && time.isBefore(end);
        }
    }
}
