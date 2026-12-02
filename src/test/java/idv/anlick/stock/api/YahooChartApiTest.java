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

    // 2026-12-02（週三）的時段
    private static final Instant DEC2_PRE = Instant.parse("2026-12-02T09:00:00Z");     // 04:00 ET
    private static final Instant DEC2_OPEN = Instant.parse("2026-12-02T14:30:00Z");    // 09:30 ET
    private static final Instant DEC2_CLOSE = Instant.parse("2026-12-02T21:00:00Z");   // 16:00 ET
    private static final Instant DEC2_POST_END = Instant.parse("2026-12-03T01:00:00Z"); // 20:00 ET

    /** 04:00 起每分鐘一根；closes[i] 是 04:00 + i 分的收盤，null = 沒有成交。 */
    private static String dec2Chart(long[] timestamps, Object[] closes) {
        JSONObject periods = new JSONObject()
                .put("pre", window(DEC2_PRE.getEpochSecond(), DEC2_OPEN.getEpochSecond()))
                .put("regular", window(DEC2_OPEN.getEpochSecond(), DEC2_CLOSE.getEpochSecond()))
                .put("post", window(DEC2_CLOSE.getEpochSecond(), DEC2_POST_END.getEpochSecond()));
        JSONArray closeArray = new JSONArray();
        for (Object close : closes) {
            closeArray.put(close == null ? JSONObject.NULL : close);
        }
        JSONObject result = new JSONObject()
                .put("meta", new JSONObject().put("currentTradingPeriod", periods))
                .put("timestamp", new JSONArray(timestamps))
                .put("indicators", new JSONObject().put("quote",
                        new JSONArray().put(new JSONObject().put("close", closeArray))));
        return new JSONObject().put("chart", new JSONObject().put("result", new JSONArray().put(result)))
                .toString();
    }

    private static long minute(Instant start, int minutes) {
        return start.getEpochSecond() + minutes * 60L;
    }

    @Test
    void firstTradeOfTheDayIsTheFirstPreMarketBarWithAPrice() {
        // AC-9：04:00～04:06 沒有成交，04:07 收 37.32，04:08 收 37.50
        long[] timestamps = new long[9];
        Object[] closes = new Object[9];
        for (int i = 0; i < 9; i++) {
            timestamps[i] = minute(DEC2_PRE, i);
        }
        closes[7] = 37.32;
        closes[8] = 37.50;
        String body = dec2Chart(timestamps, closes);
        java.time.LocalDate dec2 = java.time.LocalDate.of(2026, 12, 2);

        // 04:20 或 11:00 才處理，都是 37.32
        for (Instant now : new Instant[]{Instant.ofEpochSecond(minute(DEC2_PRE, 20)),
                Instant.parse("2026-12-02T16:00:00Z")}) {
            YahooChartApi.FirstTrade first = YahooChartApi.parseFirstTrade("NKE", body, dec2, now).orElseThrow();
            assertEquals(0, new BigDecimal("37.32").compareTo(first.price()));
            assertEquals(Instant.ofEpochSecond(minute(DEC2_PRE, 7)), first.time());
        }
        // 04:05 時還沒有成交
        assertTrue(YahooChartApi.parseFirstTrade("NKE", body, dec2, Instant.ofEpochSecond(minute(DEC2_PRE, 5)))
                .isEmpty());
        // 別的日期的 K 棒不算
        assertTrue(YahooChartApi.parseFirstTrade("NKE", body, dec2.plusDays(1),
                Instant.parse("2026-12-03T16:00:00Z")).isEmpty());
    }

    @Test
    void withoutPreMarketTradesTheFirstRegularBarIsUsed() {
        // AC-10：盤前完全沒有成交，盤中第一根（09:30）收 37.40
        long[] timestamps = {minute(DEC2_PRE, 0), minute(DEC2_PRE, 1), minute(DEC2_OPEN, 0), minute(DEC2_OPEN, 1)};
        Object[] closes = {null, null, 37.40, 37.10};
        String body = dec2Chart(timestamps, closes);

        YahooChartApi.FirstTrade first = YahooChartApi.parseFirstTrade("NKE", body,
                java.time.LocalDate.of(2026, 12, 2), Instant.parse("2026-12-02T16:00:00Z")).orElseThrow();

        assertEquals(0, new BigDecimal("37.40").compareTo(first.price()));
        assertEquals(DEC2_OPEN, first.time());
    }

    @Test
    void postMarketTradesAreNotTheFirstTrade() {
        long[] timestamps = {minute(DEC2_PRE, 0), minute(DEC2_CLOSE, 5)};
        Object[] closes = {null, 38.00};
        String body = dec2Chart(timestamps, closes);

        assertTrue(YahooChartApi.parseFirstTrade("NKE", body, java.time.LocalDate.of(2026, 12, 2),
                Instant.parse("2026-12-03T00:00:00Z")).isEmpty());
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

    @Test
    void historyParsesTheOpenAndKeepsOnlyTheRequestedDates() {
        // 回測：11/25、11/27（11/26 感恩節沒有資料），迄日 11/25 → 11/27 那根不用
        long nov25 = 1795617000L; // 2026-11-25 09:30 ET
        long nov27 = nov25 + 2 * 86_400L;
        JSONObject quote = new JSONObject()
                .put("open", new JSONArray().put(148.0).put(150.0))
                .put("high", new JSONArray().put(151.0).put(152.0))
                .put("low", new JSONArray().put(147.0).put(149.0))
                .put("close", new JSONArray().put(149.3).put(150.49))
                .put("volume", new JSONArray().put(1000).put(2000));
        String body = new JSONObject().put("chart", new JSONObject().put("result",
                new JSONArray().put(new JSONObject()
                        .put("timestamp", new JSONArray(new long[]{nov25, nov27}))
                        .put("indicators", new JSONObject().put("quote",
                                new JSONArray().put(quote)))))).toString();

        var bars = YahooChartApi.parseDailyBarsBetween("NVDA", body, java.time.LocalDate.of(2026, 11, 25),
                java.time.LocalDate.of(2026, 11, 25));

        assertEquals(1, bars.size());
        assertEquals(0, new BigDecimal("148.0").compareTo(bars.get(0).open()));
        assertEquals(0, new BigDecimal("149.3").compareTo(bars.get(0).close()));
        assertEquals(2, YahooChartApi.parseDailyBarsBetween("NVDA", body, java.time.LocalDate.of(2026, 11, 1),
                java.time.LocalDate.of(2026, 11, 27)).size());
        // 舊格式沒有 open：open 為 null
        assertNull(new idv.anlick.stock.model.DailyBar(java.time.LocalDate.of(2026, 11, 25), BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, 0).open());
    }

    @Test
    void historyUrlUsesNewYorkMidnights() {
        String url = YahooChartApi.historyUrl(
                "https://query1.finance.yahoo.com/v8/finance/chart/%s?interval=1d&period1=%d&period2=%d",
                "BRK.B", java.time.LocalDate.of(2019, 2, 1), java.time.LocalDate.of(2026, 12, 1));

        // 2019-02-01 00:00 EST = 05:00Z；2026-12-02 00:00 EST = 05:00Z
        assertEquals("https://query1.finance.yahoo.com/v8/finance/chart/BRK.B?interval=1d&period1="
                + Instant.parse("2019-02-01T05:00:00Z").getEpochSecond() + "&period2="
                + Instant.parse("2026-12-02T05:00:00Z").getEpochSecond(), url);
    }

    private static JSONObject window(long start, long end) {
        return new JSONObject().put("start", start).put("end", end);
    }
}
