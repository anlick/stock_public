package idv.anlick.stock.service;

import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.model.PriceTarget;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtendedHoursAlertEvaluatorTest {

    private static final Instant PRE_START = Instant.parse("2026-11-30T09:00:00Z"); // 04:00 ET
    private static final Instant PRE_END = Instant.parse("2026-11-30T14:30:00Z");   // 09:30 ET
    private static final Instant EARLY = PRE_START.plus(Duration.ofHours(2));

    private final ExtendedHoursAlertEvaluator evaluator = new ExtendedHoursAlertEvaluator(
            List.of(new BigDecimal("0.05"), new BigDecimal("0.03"), new BigDecimal("0.08")),
            10, 30);

    @Test
    void alertsOncePerTierAndDirection() {
        assertTrue(evaluator.evaluate(List.of(pre("NVDA", "102")), EARLY).isEmpty());

        List<String> first = evaluator.evaluate(List.of(pre("NVDA", "103.5")), EARLY);
        assertEquals(1, first.size());
        assertTrue(first.get(0).contains("NVDA"));
        assertTrue(first.get(0).contains("+3.50%"));
        assertTrue(first.get(0).contains("3%"));

        assertTrue(evaluator.evaluate(List.of(pre("NVDA", "104.5")), EARLY).isEmpty());

        List<String> higher = evaluator.evaluate(List.of(pre("NVDA", "105.2")), EARLY);
        assertEquals(1, higher.size());
        assertTrue(higher.get(0).contains("5%"));

        List<String> down = evaluator.evaluate(List.of(pre("NVDA", "96.9")), EARLY);
        assertEquals(1, down.size());
        assertTrue(down.get(0).contains("下跌"));
        assertTrue(down.get(0).contains("-3.10%"));
    }

    @Test
    void jumpingPastSeveralTiersSendsOneAlertAtTheHighestTier() {
        List<String> messages = evaluator.evaluate(List.of(pre("TSLA", "109")), EARLY);

        assertEquals(1, messages.size());
        assertTrue(messages.get(0).contains("8%"));
    }

    @Test
    void newSessionResetsAlertState() {
        evaluator.evaluate(List.of(pre("NVDA", "104")), EARLY);
        assertTrue(evaluator.evaluate(List.of(pre("NVDA", "104")), EARLY).isEmpty());

        Instant nextDay = PRE_START.plus(Duration.ofDays(1));
        ExtendedHoursQuote tomorrow = new ExtendedHoursQuote("NVDA", MarketSession.PRE,
                nextDay, PRE_END.plus(Duration.ofDays(1)),
                new BigDecimal("100"), new BigDecimal("104"), nextDay.plusSeconds(60));

        assertEquals(1, evaluator.evaluate(List.of(tomorrow), nextDay.plusSeconds(120)).size());
    }

    @Test
    void sendsPreMarketSummaryOnceNearTheOpen() {
        Instant summaryTime = PRE_END.minus(Duration.ofMinutes(10));
        List<ExtendedHoursQuote> quotes = List.of(
                pre("AMD", "101"), pre("META", "99"), noTrade("NOK"));

        assertTrue(evaluator.evaluate(quotes, summaryTime.minusSeconds(60)).isEmpty());

        List<String> messages = evaluator.evaluate(quotes, summaryTime);
        assertEquals(1, messages.size());
        String summary = messages.get(0);
        assertTrue(summary.contains("盤前摘要"));
        assertTrue(summary.indexOf("AMD") < summary.indexOf("META"));
        assertTrue(summary.contains("尚無成交：NOK"));

        assertTrue(evaluator.evaluate(quotes, summaryTime.plusSeconds(60)).isEmpty());
    }

    @Test
    void ignoresRegularSession() {
        ExtendedHoursQuote regular = new ExtendedHoursQuote("NVDA", MarketSession.REGULAR,
                PRE_END, PRE_END.plus(Duration.ofHours(6)),
                new BigDecimal("100"), new BigDecimal("110"), PRE_END.plusSeconds(60));

        assertTrue(evaluator.evaluate(List.of(regular), PRE_END.plusSeconds(120)).isEmpty());
    }

    @Test
    void alertsBuyAndSellTargetsOncePerSessionAndPrice() {
        // 門檻設高，避免分級漲跌警示干擾
        ExtendedHoursAlertEvaluator targetsOnly = new ExtendedHoursAlertEvaluator(
                List.of(new BigDecimal("0.5")), 10, 30);
        Map<String, PriceTarget> sell = Map.of("NVDA", new PriceTarget(
                "NVDA", new BigDecimal("0.005"), null, new BigDecimal("101")));

        // 101.4 只高出 0.40%，未超過 0.5%
        assertTrue(targetsOnly.evaluate(List.of(pre("NVDA", "101.4")), sell, EARLY).isEmpty());

        List<String> sellAlert = targetsOnly.evaluate(List.of(pre("NVDA", "102")), sell, EARLY);
        assertEquals(1, sellAlert.size());
        assertTrue(sellAlert.get(0).contains("盤前賣出告警 NVDA"));
        assertTrue(sellAlert.get(0).contains("賣出價 101"));
        assertTrue(sellAlert.get(0).contains("+0.99%"));
        assertTrue(targetsOnly.evaluate(List.of(pre("NVDA", "103")), sell, EARLY).isEmpty());

        // 在 xlsx 調高賣出價後重新監控
        Map<String, PriceTarget> raised = Map.of("NVDA", new PriceTarget(
                "NVDA", new BigDecimal("0.005"), null, new BigDecimal("102")));
        assertEquals(1, targetsOnly.evaluate(List.of(pre("NVDA", "103")), raised, EARLY).size());

        Map<String, PriceTarget> buy = Map.of("AMD", new PriceTarget(
                "AMD", new BigDecimal("0.01"), new BigDecimal("98"), null));
        List<String> buyAlert = targetsOnly.evaluate(List.of(pre("AMD", "96.5")), buy, EARLY);
        assertEquals(1, buyAlert.size());
        assertTrue(buyAlert.get(0).contains("盤前買入告警 AMD"));
        assertTrue(buyAlert.get(0).contains("-1.53%"));
    }

    private static ExtendedHoursQuote pre(String symbol, String lastPrice) {
        return new ExtendedHoursQuote(symbol, MarketSession.PRE, PRE_START, PRE_END,
                new BigDecimal("100"), new BigDecimal(lastPrice), PRE_START.plusSeconds(600));
    }

    private static ExtendedHoursQuote noTrade(String symbol) {
        return new ExtendedHoursQuote(symbol, MarketSession.PRE, PRE_START, PRE_END,
                new BigDecimal("5"), null, null);
    }
}
