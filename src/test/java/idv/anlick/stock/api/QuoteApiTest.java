package idv.anlick.stock.api;

import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.service.MarketHoursService;
import idv.anlick.stock.service.QuoteOutageMonitor;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static idv.anlick.stock.api.TelegramFixture.response;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Yahoo 與 Finnhub 的 HTTP 結果怎麼回報給 {@link QuoteOutageMonitor}、呼叫次數、靜音與金鑰遮蔽
 * （規格 AC-7～AC-10、AC-16）。HTTP 是假的；時鐘與 log 擷取借用 {@link TelegramFixture}。
 */
@Timeout(20)
@ExtendWith(OutputCaptureExtension.class)
class QuoteApiTest {

    private static final String KEY = "TEST key/123";
    private static final String QUOTE_URL = "https://example.invalid/quote?symbol=%s&token=%s";
    private static final String EARNINGS_URL = "https://example.invalid/earnings?from=%s&to=%s&symbol=%s&token=%s";
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    /** {@link TelegramFixture} 的 t = 0 是 2026-12-01（二）美東 09:30；這是到 12-03（四）10:00 的秒數。 */
    private static final long DEC_3_10_00 = Duration.ofHours(48).plusMinutes(30).toSeconds();

    private static final String CLOSED = chart("{\"currentTradingPeriod\":{}}");

    /** 假的 HTTP 回應。 */
    interface Http {
        HttpResponse<String> respond(String uri) throws Exception;
    }

    private interface Quote {
        Optional<?> get(String symbol);
    }

    private final TelegramFixture f = new TelegramFixture();
    private final List<String> requests = new ArrayList<>();
    private Http http = uri -> response(404);
    private QuoteOutageMonitor monitor = monitor(true);

    @AfterEach
    void close() {
        // 中斷的案例失敗時會留下中斷狀態
        Thread.interrupted();
        f.close();
    }

    private QuoteOutageMonitor monitor(boolean enabled) {
        return new QuoteOutageMonitor(f.clock, new MarketHoursService(), f.api, enabled, 5, 10);
    }

    private HttpResponse<String> respond(HttpRequest request) throws Exception {
        requests.add(request.uri().toString());
        return http.respond(request.uri().toString());
    }

    private YahooChartApi yahoo() {
        Duration timeout = Duration.ofSeconds(10);
        return new YahooChartApi(new MarketHoursService(), "https://example.invalid/chart/%s",
                "https://example.invalid/daily/%s", "https://example.invalid/history/%s/%d/%d", timeout, timeout,
                monitor) {
            @Override
            HttpResponse<String> send(HttpRequest request) throws Exception {
                return respond(request);
            }
        };
    }

    private FinnhubApi finnhub() {
        return finnhub(QUOTE_URL, EARNINGS_URL);
    }

    private FinnhubApi finnhub(String quoteUrl, String earningsUrl) {
        Duration timeout = Duration.ofSeconds(10);
        return new FinnhubApi(KEY, quoteUrl, earningsUrl, timeout, timeout, monitor) {
            @Override
            HttpResponse<String> send(HttpRequest request) throws Exception {
                return respond(request);
            }
        };
    }

    private Quote quote(String source) {
        if (source.equals("Yahoo")) {
            YahooChartApi api = yahoo();
            return symbol -> api.getQuote(symbol, f.clock.instant());
        }
        return finnhub()::getQuote;
    }

    /** 到目前為止送出的訊息標題。 */
    private List<String> titles() {
        f.drain();
        return f.texts().stream().map(text -> text.lines().findFirst().orElseThrow()).toList();
    }

    private static String chart(String meta) {
        return "{\"chart\":{\"result\":[{\"meta\":" + meta + "}]}}";
    }

    /** 涵蓋測試時間的盤前時段，還沒有任何成交。 */
    private static String preMarketWithoutTrades() {
        long start = Instant.parse("2026-12-01T09:00:00Z").getEpochSecond();
        long end = Instant.parse("2026-12-01T18:00:00Z").getEpochSecond();
        return chart("{\"currentTradingPeriod\":{\"pre\":{\"start\":" + start + ",\"end\":" + end + "}}}");
    }

    private static Http fails(Exception e) {
        return uri -> {
            throw e;
        };
    }

    /** 從第 from 到第 to 分鐘（含）每分鐘失敗一次。 */
    private void failEveryMinute(Quote quote, int from, int to) {
        for (int minute = from; minute <= to; minute++) {
            f.at(minute * 60);
            assertEquals(Optional.empty(), quote.get("AAA"));
        }
    }

    // ---- AC-7 ----

    static Stream<Arguments> failures() {
        List<Http> common = List.of(uri -> response(404), uri -> response(429), uri -> response(500),
                fails(new ConnectException()), fails(new HttpTimeoutException("request timed out")),
                fails(new TimeoutException()), uri -> response(200, "<html>"), uri -> response(200, "{}"));
        Stream<Arguments> both = Stream.of("Yahoo", "Finnhub")
                .flatMap(source -> common.stream().map(failure -> Arguments.of(source, failure)));
        Http noPeriod = uri -> response(200, chart("{}"));
        Http noResult = uri -> response(200, "{\"chart\":{\"result\":[]}}");
        Http nullPrice = uri -> response(200, "{\"c\":null,\"t\":0}");
        return Stream.concat(both, Stream.of(Arguments.of("Yahoo", noPeriod), Arguments.of("Yahoo", noResult),
                Arguments.of("Finnhub", nullPrice)));
    }

    @ParameterizedTest
    @MethodSource("failures")
    @DisplayName("AC-7：失敗的種類")
    void failuresAreCounted(String source, Http failure) {
        http = failure;
        failEveryMinute(quote(source), 0, 10);
        assertEquals(List.of("⚠️ 報價中斷｜" + source), titles());
        assertFalse(f.warns().isEmpty());
        f.warns().forEach(warn -> assertFalse(warn.endsWith("null"), warn));
    }

    static Stream<Arguments> successes() {
        return Stream.of(
                Arguments.of("Yahoo", CLOSED),
                Arguments.of("Yahoo", preMarketWithoutTrades()),
                Arguments.of("Finnhub", "{\"c\":0,\"t\":0}"));
    }

    @ParameterizedTest
    @MethodSource("successes")
    @DisplayName("AC-7：休市、還沒有成交、現價 0 都是成功")
    void successesEndTheOutage(String source, String body) {
        Quote quote = quote(source);
        failEveryMinute(quote, 0, 10);
        http = uri -> response(200, body);
        f.at(11 * 60);
        assertTrue(quote.get("AAA").isPresent());
        assertEquals(List.of("⚠️ 報價中斷｜" + source, "✅ 報價恢復｜" + source), titles());
    }

    @Test
    @DisplayName("AC-7：測試資料真的是休市、盤前還沒有成交")
    void fixturesMeanWhatTheySay() {
        http = uri -> response(200, uri.endsWith("/PRE") ? preMarketWithoutTrades() : CLOSED);
        ExtendedHoursQuote pre = yahoo().getQuote("PRE", f.clock.instant()).orElseThrow();
        assertEquals(MarketSession.PRE, pre.session());
        assertNull(pre.lastPrice());
        assertEquals(MarketSession.CLOSED, yahoo().getQuote("AAA", f.clock.instant()).orElseThrow().session());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Yahoo", "Finnhub"})
    @DisplayName("AC-7：執行緒被中斷不算失敗，也不算成功")
    void interruptionsAreIgnored(String source) {
        Quote quote = quote(source);
        http = fails(new InterruptedException());
        for (int minute = 0; minute <= 30; minute++) {
            f.at(minute * 60);
            assertEquals(Optional.empty(), quote.get("AAA"));
            assertTrue(Thread.interrupted());
        }
        assertEquals(List.of(), titles());

        // 也不會結束連續失敗：第 31 分鐘開始失敗，中間夾一次中斷
        http = uri -> response(500);
        failEveryMinute(quote, 31, 33);
        http = fails(new InterruptedException());
        f.at(33 * 60 + 30);
        quote.get("AAA");
        assertTrue(Thread.interrupted());
        http = uri -> response(500);
        failEveryMinute(quote, 34, 41);
        assertEquals(List.of("⚠️ 報價中斷｜" + source), titles());
        assertTrue(f.texts().get(0).contains("開始：美東 12/01 10:01"), f.texts().get(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Yahoo", "Finnhub"})
    @DisplayName("AC-4、AC-7：日 K 與財報的失敗不是報價結果，但算請求（不是停頓）")
    void otherRequestsOnlyCountAsActivity(String source) {
        YahooChartApi yahoo = yahoo();
        FinnhubApi finnhub = finnhub();
        boolean isYahoo = source.equals("Yahoo");
        Quote quote = isYahoo ? symbol -> yahoo.getQuote(symbol, f.clock.instant()) : finnhub::getQuote;
        Runnable other = isYahoo
                ? () -> assertEquals(List.of(), yahoo.getDailyBars("AAA", f.clock.instant()))
                : () -> assertEquals(Optional.empty(), finnhub.getEarnings("AAA", DAY, DAY));
        for (int minute = 0; minute <= 30; minute++) {
            f.at(minute * 60);
            other.run();
        }
        assertEquals(List.of(), titles());

        // 報價只在第 31～32、42～45 分鐘失敗，中間有其他請求，所以開始時間仍是第 31 分鐘
        failEveryMinute(quote, 31, 32);
        for (int minute = 33; minute <= 41; minute++) {
            f.at(minute * 60);
            other.run();
        }
        failEveryMinute(quote, 42, 45);
        assertEquals(List.of("⚠️ 報價中斷｜" + source), titles());
        assertTrue(f.texts().get(0).contains("開始：美東 12/01 10:01"), f.texts().get(0));
    }

    // ---- AC-8 ----

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-8：監控不增加 HTTP 呼叫，45 秒快取不變")
    void monitoringMakesNoExtraCalls(boolean enabled) {
        monitor = monitor(enabled);
        http = uri -> response(200, CLOSED);
        YahooChartApi yahoo = yahoo();
        for (int round = 0; round < 2; round++) {
            f.at(round * 30);
            for (int i = 0; i < 10; i++) {
                assertTrue(yahoo.getQuote("S" + i, f.clock.instant()).isPresent());
            }
            assertEquals(10, requests.size());
        }

        // Finnhub 沒有快取，每次呼叫剛好一次 HTTP；中斷通知送出後也一樣
        requests.clear();
        http = uri -> response(500);
        failEveryMinute(finnhub()::getQuote, 1, 20);
        assertEquals(20, requests.size());
        assertEquals(enabled ? List.of("⚠️ 報價中斷｜Finnhub") : List.of(), titles());
    }

    @Test
    @DisplayName("AC-8：快取命中不算成功，不會打斷連續失敗")
    void cacheHitsAreNotResults() {
        YahooChartApi yahoo = yahoo();
        http = uri -> uri.endsWith("/A") ? response(200, CLOSED) : response(500);
        f.at(0);
        assertTrue(yahoo.getQuote("A", f.clock.instant()).isPresent());
        f.at(10);
        yahoo.getQuote("B", f.clock.instant());
        f.at(40);
        assertTrue(yahoo.getQuote("A", f.clock.instant()).isPresent());
        assertEquals(2, requests.size());
        for (int t : new int[]{70, 130, 190, 250, 309}) {
            f.at(t);
            yahoo.getQuote("B", f.clock.instant());
        }
        assertEquals(List.of(), titles());
        f.at(310);
        yahoo.getQuote("B", f.clock.instant());
        assertEquals(List.of("⚠️ 報價中斷｜Yahoo"), titles());
    }

    // ---- AC-9 ----

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-9：中斷、仍中斷、恢復都照 silent-non-signal 靜音")
    void messagesFollowTheSilentSetting(boolean silentNonSignal) {
        ReflectionTestUtils.setField(f.api, "silentNonSignal", silentNonSignal);
        Quote quote = quote("Yahoo");
        for (int minute = 0; minute <= 65; minute++) {
            f.at(DEC_3_10_00 + minute * 60);
            quote.get("AAA");
        }
        http = uri -> response(200, CLOSED);
        f.at(DEC_3_10_00 + 90 * 60);
        quote.get("AAA");

        assertEquals(List.of("⚠️ 報價中斷｜Yahoo", "⚠️ 報價仍中斷｜Yahoo", "✅ 報價恢復｜Yahoo"), titles());
        for (TelegramFixture.Call call : f.calls) {
            assertEquals(silentNonSignal, call.hasSilentField());
            assertEquals(silentNonSignal, call.silent());
            assertEquals("42", new JSONObject(call.body()).getString("chat_id"));
        }
    }

    // ---- AC-10 ----

    @ParameterizedTest
    @ValueSource(strings = {"Yahoo", "Finnhub"})
    @DisplayName("AC-10：送訊息時丟例外，getQuote 照常回傳")
    void brokenTelegramDoesNotAffectQuotes(String source) {
        List<String> attempts = new ArrayList<>();
        monitor = new QuoteOutageMonitor(f.clock, new MarketHoursService(), new TelegramApi() {
            @Override
            public void sendMessage(String text) {
                attempts.add(text);
                throw new IllegalStateException("送不出去");
            }
        }, true, 5, 10);
        Quote quote = quote(source);
        failEveryMinute(quote, 0, 10);
        assertEquals(1, attempts.size());
        http = uri -> response(200, source.equals("Yahoo") ? CLOSED : "{\"c\":12.5,\"t\":1}");
        f.at(11 * 60);
        assertTrue(quote.get("AAA").isPresent());
        assertEquals(2, attempts.size());
    }

    // ---- AC-16 ----

    static Stream<Arguments> leakingFailures() {
        Http message = uri -> {
            throw new IOException("cannot reach " + uri);
        };
        Http cause = uri -> {
            throw new IOException("failed", new IOException("cannot reach " + uri));
        };
        // 網址格式錯誤時，JDK 丟的例外訊息含完整網址，而且不會送出 HTTP
        Http never = uri -> {
            throw new AssertionError("不應該送出");
        };
        String host = "https://example.invalid/";
        String broken = "https://exa mple.invalid/";
        return Stream.of(
                Arguments.of("訊息含網址", message, QUOTE_URL, EARNINGS_URL),
                Arguments.of("cause 含網址", cause, QUOTE_URL, EARNINGS_URL),
                Arguments.of("網址格式錯誤", never, QUOTE_URL.replace(host, broken), EARNINGS_URL.replace(host, broken)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("leakingFailures")
    @DisplayName("AC-16：log 不會出現 Finnhub 金鑰")
    void finnhubKeyIsMasked(String name, Http failure, String quoteUrl, String earningsUrl, CapturedOutput output) {
        http = failure;
        FinnhubApi api = finnhub(quoteUrl, earningsUrl);

        assertEquals(Optional.empty(), api.getQuote("AAA"));
        assertEquals(Optional.empty(), api.getEarnings("AAA", DAY, DAY));

        assertEquals(2, f.warns().size());
        f.warns().forEach(warn -> assertTrue(warn.contains("token=***"), warn));
        for (String all : List.of(f.allLogs(), output.getAll())) {
            for (String key : List.of(KEY, "TEST+key%2F123", "TEST%20key%2F123")) {
                assertFalse(all.contains(key), all);
            }
        }
    }

    @Test
    @DisplayName("失敗的 log 有例外類別名稱（TimeoutException 的訊息是 null）")
    void failureLogsNameTheException() {
        http = fails(new TimeoutException());
        yahoo().getQuote("AAA", f.clock.instant());
        yahoo().getDailyBars("AAA", f.clock.instant());
        yahoo().getDailyBarsBetween("AAA", DAY, DAY);
        finnhub().getQuote("AAA");
        finnhub().getEarnings("AAA", DAY, DAY);
        assertEquals(5, f.warns().size());
        f.warns().forEach(warn -> assertTrue(warn.contains("TimeoutException"), warn));
    }
}
