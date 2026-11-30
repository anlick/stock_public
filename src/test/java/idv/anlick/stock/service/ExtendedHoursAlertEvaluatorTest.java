package idv.anlick.stock.service;

import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.model.PriceTarget;
import idv.anlick.stock.model.SessionSummary;
import idv.anlick.stock.service.ExtendedHoursAlertEvaluator.AlertContext;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
        // 分級漲跌警示只是價格異動，不標示買賣，會以靜音送出
        assertFalse(SignalStrength.containsTradeSignal(first.get(0)));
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
        assertFalse(SignalStrength.containsTradeSignal(summary));
        assertTrue(summary.indexOf("AMD") < summary.indexOf("META"));
        assertTrue(summary.contains("尚無成交：NOK"));

        assertTrue(evaluator.evaluate(quotes, summaryTime.plusSeconds(60)).isEmpty());
    }

    @Test
    void summaryDataComesWithTheSummaryMessageOnly() {
        Instant summaryTime = PRE_END.minus(Duration.ofMinutes(10));
        List<ExtendedHoursQuote> quotes = List.of(pre("AMD", "101"), noTrade("NOK"));
        AlertContext context = new AlertContext(Map.of(), Map.of("AMD", new BigDecimal("0.02")), List.of());

        assertTrue(evaluator.evaluateWithSummary(quotes, context, EARLY).summary().isEmpty());

        SessionSummary summary = evaluator.evaluateWithSummary(quotes, context, summaryTime)
                .summary().orElseThrow();
        assertEquals(MarketSession.PRE, summary.session());
        assertEquals(LocalDate.of(2026, 11, 30), summary.sessionDate());
        assertEquals(summaryTime, summary.time());
        SessionSummary.Row amd = summary.rows().get(0);
        assertEquals("AMD", amd.symbol());
        assertEquals(0, new BigDecimal("0.01").compareTo(amd.changeRatio()));
        assertEquals(0, new BigDecimal("0.5").compareTo(amd.atrMultiple()));
        SessionSummary.Row nok = summary.rows().get(1);
        assertEquals("NOK", nok.symbol());
        assertNull(nok.lastPrice());
        assertNull(nok.atrMultiple());

        assertTrue(evaluator.evaluateWithSummary(quotes, context, summaryTime.plusSeconds(60))
                .summary().isEmpty());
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
        assertTrue(sellAlert.get(0).startsWith("🔴 賣出訊號｜強度 ★☆☆ 弱"));
        assertTrue(sellAlert.get(0).contains("依據：portfolio.xlsx 賣出價 基礎 2、盤前量少 −1"));
        assertTrue(SignalStrength.containsTradeSignal(sellAlert.get(0)));
        assertTrue(sellAlert.get(0).contains("盤前賣出告警 NVDA"));
        // 價位告警也帶出買賣訊號，供訊號紀錄使用
        assertEquals(List.of(), targetsOnly.evaluateWithSummary(List.of(pre("NVDA", "103")),
                new AlertContext(sell, Map.of(), List.of()), EARLY).signals());
        assertTrue(sellAlert.get(0).contains("賣出價 101"));
        assertTrue(sellAlert.get(0).contains("+0.99%"));
        assertTrue(targetsOnly.evaluate(List.of(pre("NVDA", "103")), sell, EARLY).isEmpty());

        // 在 xlsx 調高賣出價後重新監控
        Map<String, PriceTarget> raised = Map.of("NVDA", new PriceTarget(
                "NVDA", new BigDecimal("0.005"), null, new BigDecimal("102")));
        assertEquals(1, targetsOnly.evaluate(List.of(pre("NVDA", "103")), raised, EARLY).size());

        Map<String, PriceTarget> buy = Map.of("AMD", new PriceTarget(
                "AMD", new BigDecimal("0.01"), new BigDecimal("98"), null));
        var buyEvaluation = new ExtendedHoursAlertEvaluator(List.of(new BigDecimal("0.5")), 10, 30).evaluateWithSummary(List.of(pre("AMD", "96.5")),
                new AlertContext(buy, Map.of(), List.of()), EARLY);
        assertEquals(1, buyEvaluation.signals().size());
        assertEquals("AMD", buyEvaluation.signals().get(0).symbol());
        assertEquals("portfolio.xlsx 價位", buyEvaluation.signals().get(0).source());
        assertEquals("盤前", buyEvaluation.signals().get(0).session());
        assertEquals(SignalStrength.Side.BUY, buyEvaluation.signals().get(0).strength().side());
        assertEquals(new BigDecimal("96.5"), buyEvaluation.signals().get(0).price());
        List<String> buyAlert = targetsOnly.evaluate(List.of(pre("AMD", "96.5")), buy, EARLY);
        assertEquals(1, buyAlert.size());
        assertTrue(buyAlert.get(0).contains("盤前買入告警 AMD"));
        assertTrue(buyAlert.get(0).contains("-1.53%"));
    }

    @Test
    void atrModeUsesPerSymbolThresholdsAndFallsBackToFixed() {
        ExtendedHoursAlertEvaluator atr = new ExtendedHoursAlertEvaluator(
                List.of(new BigDecimal("0.03"), new BigDecimal("0.05")), 10, 30,
                "atr", List.of(new BigDecimal("1.5"), new BigDecimal("2.5")),
                new BigDecimal("0.01"));
        // SMCI ATR 6% → 門檻 9% / 15%；COST ATR 0.4% → 1.5× = 0.6% 低於下限，取 1%
        AlertContext context = new AlertContext(Map.of(),
                Map.of("SMCI", new BigDecimal("0.06"), "COST", new BigDecimal("0.004")),
                List.of());

        // SMCI +5%：固定門檻會通知，ATR 門檻 9% 不會
        assertTrue(atr.evaluate(List.of(pre("SMCI", "105")), context, EARLY).isEmpty());
        List<String> smci = atr.evaluate(List.of(pre("SMCI", "109.5")), context, EARLY);
        assertEquals(1, smci.size());
        assertTrue(smci.get(0).contains("1.5×ATR（9%）"));

        List<String> cost = atr.evaluate(List.of(pre("COST", "101.2")), context, EARLY);
        assertEquals(1, cost.size());
        assertTrue(cost.get(0).contains("1.5×ATR（1%）"));

        // 沒有 ATR 資料的代號退回固定門檻
        List<String> nvda = atr.evaluate(List.of(pre("NVDA", "103.1")), context, EARLY);
        assertEquals(1, nvda.size());
        assertTrue(nvda.get(0).contains("越過 3% 門檻"));
    }

    @Test
    void mutedSymbolHasNoAlertsButStaysInSummary() {
        AlertContext context = new AlertContext(Map.of(), Map.of(), List.of(), java.util.Set.of("NVDA"));

        assertTrue(evaluator.evaluate(List.of(pre("NVDA", "110")), context, EARLY).isEmpty());

        List<String> messages = evaluator.evaluate(List.of(pre("NVDA", "110")), context,
                PRE_END.minus(Duration.ofMinutes(5)));
        assertEquals(1, messages.size());
        assertTrue(messages.get(0).contains("盤前摘要"));
        assertTrue(messages.get(0).contains("NVDA"));
    }

    @Test
    void summaryShowsAtrMultipleAndNotes() {
        AlertContext context = new AlertContext(Map.of(),
                Map.of("AMD", new BigDecimal("0.02")),
                List.of("📅 今日財報：CRWD（盤後）"));
        Instant summaryTime = PRE_END.minus(Duration.ofMinutes(5));

        List<String> messages = evaluator.evaluate(List.of(pre("AMD", "101")), context, summaryTime);

        String summary = messages.get(messages.size() - 1);
        assertTrue(summary.contains("盤前摘要"));
        assertTrue(summary.contains("（0.5×ATR）"));
        assertTrue(summary.contains("📅 今日財報：CRWD（盤後）"));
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
