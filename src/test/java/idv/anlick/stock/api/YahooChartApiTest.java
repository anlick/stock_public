package idv.anlick.stock.api;

import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YahooChartApiTest {

    // 2026-11-27（感恩節隔天，13:00 提早收盤）的時段，單位：epoch 秒
    private static final long PRE_START = 1795770000L;   // 04:00 ET
    private static final long REGULAR_START = 1795789800L; // 09:30 ET
    private static final long REGULAR_END = 1795802400L;   // 13:00 ET
    private static final long POST_END = 1795827600L;      // 20:00 ET

    @Test
    void preMarketUsesLastBarInWindowAndPreviousClose() {
        String body = chart(1795716000L, "149.3", "149.3",
                new long[]{PRE_START + 60, PRE_START + 120, PRE_START + 180, PRE_START + 7200},
                new Object[]{150.0, null, 152.0, 160.0});

        ExtendedHoursQuote quote = YahooChartApi.parse(
                "NVDA", body, Instant.ofEpochSecond(PRE_START + 3600)).orElseThrow();

        assertEquals(MarketSession.PRE, quote.session());
        assertEquals(0, new BigDecimal("149.3").compareTo(quote.referencePrice()));
        assertEquals(0, new BigDecimal("152").compareTo(quote.lastPrice()));
        assertEquals(Instant.ofEpochSecond(PRE_START + 180), quote.lastTradeTime());
    }

    @Test
    void postMarketComparesAgainstTodaysRegularClose() {
        String body = chart(REGULAR_END, "150.49", "149.3",
                new long[]{REGULAR_END - 60, REGULAR_END + 60},
                new Object[]{150.4, 151.0});

        ExtendedHoursQuote quote = YahooChartApi.parse(
                "NVDA", body, Instant.ofEpochSecond(REGULAR_END + 1800)).orElseThrow();

        assertEquals(MarketSession.POST, quote.session());
        assertEquals(0, new BigDecimal("150.49").compareTo(quote.referencePrice()));
        assertEquals(0, new BigDecimal("151").compareTo(quote.lastPrice()));
        assertTrue(quote.changeRatio().orElseThrow().signum() > 0);
    }

    @Test
    void postMarketWithoutTradesHasNoPrice() {
        String body = chart(REGULAR_END, "150.49", "149.3",
                new long[]{REGULAR_END - 60}, new Object[]{150.4});

        ExtendedHoursQuote quote = YahooChartApi.parse(
                "NOK", body, Instant.ofEpochSecond(REGULAR_END + 60)).orElseThrow();

        assertEquals(MarketSession.POST, quote.session());
        assertNull(quote.lastPrice());
        assertTrue(quote.changeRatio().isEmpty());
    }

    @Test
    void outsideAllWindowsIsClosed() {
        String body = chart(REGULAR_END, "150.49", "149.3", new long[0], new Object[0]);

        ExtendedHoursQuote quote = YahooChartApi.parse(
                "NVDA", body, Instant.ofEpochSecond(POST_END + 10)).orElseThrow();

        assertEquals(MarketSession.CLOSED, quote.session());
    }

    @Test
    void parsesDailyBarsAndDropsTodaysUnfinishedBar() {
        // 11/25、11/26 感恩節（無資料的 null 列）、11/27，今天 = 11/27
        long nov25 = 1795617000L; // 2026-11-25 09:30 ET
        long nov26 = nov25 + 86_400L;
        long nov27 = nov26 + 86_400L;
        JSONObject quote = new JSONObject()
                .put("high", new JSONArray().put(151.0).put(JSONObject.NULL).put(152.0))
                .put("low", new JSONArray().put(147.0).put(JSONObject.NULL).put(149.0))
                .put("close", new JSONArray().put(149.3).put(JSONObject.NULL).put(150.49));
        String body = new JSONObject().put("chart", new JSONObject().put("result",
                new JSONArray().put(new JSONObject()
                        .put("timestamp", new JSONArray(new long[]{nov25, nov26, nov27}))
                        .put("indicators", new JSONObject().put("quote",
                                new JSONArray().put(quote)))))).toString();

        var bars = YahooChartApi.parseDailyBars("NVDA", body, java.time.LocalDate.of(2026, 11, 27));

        assertEquals(1, bars.size());
        assertEquals(java.time.LocalDate.of(2026, 11, 25), bars.get(0).date());
        assertEquals(0, new BigDecimal("149.3").compareTo(bars.get(0).close()));

        var allBars = YahooChartApi.parseDailyBars("NVDA", body, java.time.LocalDate.of(2026, 11, 28));
        assertEquals(2, allBars.size());
    }

    @Test
    void exposesRegularWindowForMarketHours() {
        String body = chart(REGULAR_END, "150.49", "149.3", new long[0], new Object[0]);

        YahooChartApi.ParsedChart chart = YahooChartApi.parseChart(
                "NVDA", body, Instant.ofEpochSecond(POST_END + 10)).orElseThrow();

        assertEquals(Instant.ofEpochSecond(REGULAR_START), chart.regularStart());
        assertEquals(Instant.ofEpochSecond(REGULAR_END), chart.regularEnd());
    }

    @Test
    void missingResultReturnsEmpty() {
        String body = "{\"chart\":{\"result\":null,\"error\":{\"code\":\"Not Found\"}}}";

        assertTrue(YahooChartApi.parse("XXXX", body, Instant.now()).isEmpty());
    }

    private static String chart(long regularMarketTime, String regularMarketPrice,
                                String previousClose, long[] timestamps, Object[] closes) {
        JSONObject periods = new JSONObject()
                .put("pre", window(PRE_START, REGULAR_START))
                .put("regular", window(REGULAR_START, REGULAR_END))
                .put("post", window(REGULAR_END, POST_END));
        JSONObject meta = new JSONObject()
                .put("symbol", "TEST")
                .put("regularMarketTime", regularMarketTime)
                .put("regularMarketPrice", new BigDecimal(regularMarketPrice))
                .put("chartPreviousClose", new BigDecimal(previousClose))
                .put("currentTradingPeriod", periods);
        JSONArray closeArray = new JSONArray();
        for (Object close : closes) {
            closeArray.put(close == null ? JSONObject.NULL : close);
        }
        JSONObject result = new JSONObject()
                .put("meta", meta)
                .put("timestamp", new JSONArray(timestamps))
                .put("indicators", new JSONObject().put("quote",
                        new JSONArray().put(new JSONObject().put("close", closeArray))));
        return new JSONObject()
                .put("chart", new JSONObject().put("result", new JSONArray().put(result)))
                .toString();
    }

    private static JSONObject window(long start, long end) {
        return new JSONObject().put("start", start).put("end", end);
    }
}
