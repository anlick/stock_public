package idv.anlick.stock.task;

import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.model.VolatilityStats;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.TradeSignal;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortfolioSignalEvaluatorTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 30);
    private static final Instant TRADE_TIME = Instant.parse("2026-11-30T16:00:00Z"); // 11:00 ET

    private final PortfolioSignalEvaluator evaluator = new PortfolioSignalEvaluator(
            new BigDecimal("1.5"), new BigDecimal("3.0"), new BigDecimal("0.25"), 3, 7);

    @Test
    void stopLossOncePerDayAndAgainNextDay() {
        // 均價 100、ATR 4 → 停損線 94
        PortfolioSheetReader.Holding holding = holding("NVDA", "30", "100");
        VolatilityStats stats = stats("NVDA", "4", "90", "120");

        assertTrue(holdingSignals(holding, quote("NVDA", "94.5"), stats,
                Optional.empty(), MONDAY, MuteList.Rules.EMPTY).isEmpty());

        List<String> messages = holdingSignals(holding, quote("NVDA", "93"), stats,
                Optional.empty(), MONDAY, MuteList.Rules.EMPTY);
        assertEquals(1, messages.size());
        String text = messages.get(0);
        assertTrue(text.startsWith("🔴 賣出訊號｜強度 ★★★ 強"));
        assertTrue(text.contains("持股停損提醒 NVDA（盤中）"));
        assertTrue(text.contains("依據：停損線 固定為強"));
        assertTrue(SignalStrength.containsTradeSignal(text));
        assertTrue(text.contains("現價 93.00｜均價 100.00（-7.00%）"));
        assertTrue(text.contains("持有 30 股｜未實現 -210.00"));
        assertTrue(text.contains("停損線 94.00（均價 − 1.5×ATR，ATR 4.00）"));

        assertTrue(holdingSignals(holding, quote("NVDA", "92"), stats,
                Optional.empty(), MONDAY, MuteList.Rules.EMPTY).isEmpty());
        assertEquals(1, holdingSignals(holding, quote("NVDA", "92"), stats,
                Optional.empty(), MONDAY.plusDays(1), MuteList.Rules.EMPTY).size());
    }

    @Test
    void takeProfitAndBreakBelowTwentyDayLow() {
        // 均價 20、ATR 1 → 停利線 23
        List<String> profit = holdingSignals(holding("SMCI", "65", "20"),
                quote("SMCI", "23.5"), stats("SMCI", "1", "18", "24"), Optional.empty(), MONDAY, MuteList.Rules.EMPTY);
        assertEquals(1, profit.size());
        assertTrue(profit.get(0).startsWith("🔴 賣出訊號｜強度 ★☆☆ 弱"));
        assertTrue(profit.get(0).contains("持股停利提醒 SMCI"));
        assertTrue(profit.get(0).contains("停利線 23.00"));

        List<String> broken = holdingSignals(holding("TSM", "22", "300"),
                quote("TSM", "317"), stats("TSM", "20", "318.48", "408"), Optional.empty(), MONDAY, MuteList.Rules.EMPTY);
        assertEquals(1, broken.size());
        assertTrue(broken.get(0).startsWith("🔴 賣出訊號｜強度 ★★☆ 中"));
        assertTrue(broken.get(0).contains("持股跌破 20 日低點 TSM"));
        assertTrue(broken.get(0).contains("20 日低 318.48"));
    }

    @Test
    void earningsReminderForHoldingWithinThreeDays() {
        PortfolioSheetReader.Holding holding = holding("CRWD", "10", "200");
        VolatilityStats stats = stats("CRWD", "10", "150", "260");

        List<String> messages = holdingSignals(holding, quote("CRWD", "210"), stats,
                Optional.of(new EarningsEvent("CRWD", MONDAY.plusDays(1), "amc", null)), MONDAY, MuteList.Rules.EMPTY);

        assertEquals(1, messages.size());
        assertTrue(messages.get(0).startsWith("📅 持股財報將至 CRWD：12/01（二）盤後｜明天"));
        // 財報提醒不是買賣訊號，不進訊號紀錄
        assertNull(evaluator.holdingAlerts(holding("CRWD", "10", "200"), quote("CRWD", "210"),
                stats("CRWD", "10", "150", "260"), null, null,
                Optional.of(new EarningsEvent("CRWD", MONDAY.plusDays(1), "amc", null)), MONDAY.plusDays(1),
                MuteList.Rules.EMPTY).get(0).signal());
        // 財報提醒不是買賣訊號，會以靜音送出
        assertFalse(SignalStrength.containsTradeSignal(messages.get(0)));
        assertTrue(holdingSignals(holding("UBER", "5", "60"), quote("UBER", "61"),
                stats("UBER", "2", "50", "70"),
                Optional.of(new EarningsEvent("UBER", MONDAY.plusDays(5), "bmo", null)), MONDAY, MuteList.Rules.EMPTY).isEmpty());
    }

    @Test
    void buyOnBreakoutWithEarningsWarning() {
        List<String> messages = evaluator.evaluateCandidate("GLW", quote("GLW", "102"),
                stats("GLW", "2", "90", "101.2"), new BigDecimal("98"), new BigDecimal("95"),
                Optional.of(new EarningsEvent("GLW", MONDAY.plusDays(6), "bmo", null)), MONDAY, MuteList.Rules.EMPTY);

        assertEquals(1, messages.size());
        String text = messages.get(0);
        assertTrue(text.startsWith("🟢 買進訊號｜強度 ★★☆ 中"));
        assertTrue(text.contains("觀察買點 GLW（盤中）｜突破 20 日高點"));
        assertTrue(text.contains("依據：突破 20 日高點 基礎 2、趨勢向上 +1、6 天後財報 −1"));
        assertTrue(text.contains("20 日高 101.20"));
        assertTrue(text.contains("參考停損 99.00（現價 − 1.5×ATR）"));
        assertTrue(text.contains("⚠️ 6 天後財報：12/06（日）盤前"));
    }

    @Test
    void buyOnPullbackOnlyInUptrend() {
        VolatilityStats stats = stats("PLTR", "8", "130", "180");

        // MA20 150 > MA50 140，現價 151 ≤ 150 + 0.25×8 = 152 → 回檔買點
        List<String> pullback = evaluator.evaluateCandidate("PLTR", quote("PLTR", "151"), stats,
                new BigDecimal("150"), new BigDecimal("140"), Optional.empty(), MONDAY, MuteList.Rules.EMPTY);
        assertEquals(1, pullback.size());
        assertTrue(pullback.get(0).startsWith("🟢 買進訊號｜強度 ★★★ 強"));
        assertTrue(pullback.get(0).contains("依據：上升趨勢回檔至 20 日均線 基礎 2、趨勢向上 +1"));
        assertTrue(pullback.get(0).contains("上升趨勢回檔至 20 日均線"));
        assertTrue(pullback.get(0).contains("MA20 150.00｜MA50 140.00"));

        // 下降趨勢（MA20 < MA50）不提醒
        assertTrue(evaluator.evaluateCandidate("MU", quote("MU", "151"), stats,
                new BigDecimal("150"), new BigDecimal("160"), Optional.empty(), MONDAY, MuteList.Rules.EMPTY).isEmpty());
        // 跌破 50 日均線不提醒
        assertTrue(evaluator.evaluateCandidate("APP", quote("APP", "139"), stats,
                new BigDecimal("150"), new BigDecimal("140"), Optional.empty(), MONDAY, MuteList.Rules.EMPTY).isEmpty());
    }

    @Test
    void mutedRuleIsSkippedAndStillNotifiesAfterUnmutingSameDay() {
        PortfolioSheetReader.Holding holding = holding("NOK", "1100", "9.73");
        VolatilityStats stats = stats("NOK", "0.42", "6.81", "8.23");
        MuteList.Rules muteStop = MuteList.parse(List.of("NOK 停損"), MONDAY);

        assertTrue(holdingSignals(holding, quote("NOK", "7.58"), stats,
                Optional.empty(), MONDAY, muteStop).isEmpty());

        // 當天解除靜音後仍會通知（靜音期間沒有記成「已通知」）
        List<String> unmuted = holdingSignals(holding, quote("NOK", "7.58"), stats,
                Optional.empty(), MONDAY, MuteList.Rules.EMPTY);
        assertEquals(1, unmuted.size());
        assertTrue(unmuted.get(0).contains("持股停損提醒 NOK"));
    }

    @Test
    void ruleSpecificMuteKeepsOtherRules() {
        // 靜音停損，但跌破 20 日低點仍通知
        MuteList.Rules muteStop = MuteList.parse(List.of("TSM 停損"), MONDAY);

        List<String> messages = holdingSignals(holding("TSM", "22", "373"),
                quote("TSM", "317"), stats("TSM", "20", "318.48", "408"), Optional.empty(), MONDAY, muteStop);

        assertEquals(1, messages.size());
        assertTrue(messages.get(0).contains("持股跌破 20 日低點 TSM"));
    }

    @Test
    void alertsCarryTheSignalForTheSignalLog() {
        List<TradeSignal.Alert> alerts = evaluator.holdingAlerts(holding("NVDA", "30", "100"), quote("NVDA", "93"),
                stats("NVDA", "4", "90", "120"), null, null, Optional.empty(), MONDAY, MuteList.Rules.EMPTY);

        TradeSignal signal = alerts.get(0).signal();
        assertEquals("NVDA", signal.symbol());
        assertEquals("持股賣點", signal.source());
        assertEquals("盤中", signal.session());
        assertEquals("停損線", signal.strength().rule());
        assertEquals(new BigDecimal("93"), signal.price());

        TradeSignal buy = evaluator.candidateAlerts("PLTR", quote("PLTR", "151"), stats("PLTR", "8", "130", "180"),
                new BigDecimal("150"), new BigDecimal("140"), Optional.empty(), MONDAY, MuteList.Rules.EMPTY)
                .get(0).signal();
        assertEquals("觀察買點", buy.source());
        assertEquals(SignalStrength.Side.BUY, buy.strength().side());
    }

    @Test
    void strengthFollowsTrendAndSession() {
        // 跌破 20 日低點且 MA20 < MA50、現價在 MA50 之下 → 賣出 2 + 1 = 強
        List<String> broken = evaluator.evaluateHolding(holding("TSM", "22", "300"),
                quote("TSM", "317"), stats("TSM", "20", "318.48", "408"),
                new BigDecimal("330"), new BigDecimal("350"), Optional.empty(), MONDAY, MuteList.Rules.EMPTY);
        assertTrue(broken.get(0).startsWith("🔴 賣出訊號｜強度 ★★★ 強"));
        assertTrue(broken.get(0).contains("依據：跌破 20 日低點 基礎 2、趨勢向下 +1"));

        // 停利時趨勢仍向上 → 賣出 1 − 1，下限為弱
        List<String> profit = evaluator.evaluateHolding(holding("SMCI", "65", "20"),
                quote("SMCI", "23.5"), stats("SMCI", "1", "18", "24"),
                new BigDecimal("22.8"), new BigDecimal("21"), Optional.empty(), MONDAY, MuteList.Rules.EMPTY);
        assertTrue(profit.get(0).startsWith("🔴 賣出訊號｜強度 ★☆☆ 弱"));
        assertTrue(profit.get(0).contains("趨勢向上 −1"));

        // 盤前突破、離 MA20 超過 2×ATR → 買進 2 + 1 − 1 − 1 = 弱
        ExtendedHoursQuote preMarket = new ExtendedHoursQuote("GLW", MarketSession.PRE,
                Instant.parse("2026-11-30T09:00:00Z"), Instant.parse("2026-11-30T14:30:00Z"),
                new BigDecimal("100"), new BigDecimal("106"), Instant.parse("2026-11-30T13:00:00Z"));
        List<String> chase = evaluator.evaluateCandidate("GLW", preMarket,
                stats("GLW", "2", "90", "101.2"), new BigDecimal("98"), new BigDecimal("95"),
                Optional.empty(), MONDAY, MuteList.Rules.EMPTY);
        assertTrue(chase.get(0).startsWith("🟢 買進訊號｜強度 ★☆☆ 弱"));
        assertTrue(chase.get(0).contains("高於 MA20 4.0×ATR（追高）−1"));
        assertTrue(chase.get(0).contains("盤前量少 −1"));
    }

    @Test
    void candidateBreakBelowTwentyDayLowIsMarkedAsNotHeld() {
        // 跌破 20 日低點且趨勢向下 → 賣出 2 + 1 = 強；6 天後財報不影響賣出強度（賣出看 3 天內），但附上警告
        List<TradeSignal.Alert> alerts = evaluator.candidateAlerts("TSM", quote("TSM", "317"),
                stats("TSM", "20", "318.48", "408"), new BigDecimal("330"), new BigDecimal("350"),
                Optional.of(new EarningsEvent("TSM", MONDAY.plusDays(6), "bmo", null)), MONDAY, MuteList.Rules.EMPTY);

        assertEquals(1, alerts.size());
        String text = alerts.get(0).message();
        List<String> lines = text.lines().toList();
        assertEquals("🔴 賣出訊號｜強度 ★★★ 強｜👀 未持有", lines.get(0));
        assertEquals("👀 觀察股跌破 20 日低點 TSM（盤中）", lines.get(1));
        assertEquals("現價 317.00｜20 日低 318.48（-0.46%）｜ATR 20.00（4.60%）", lines.get(2));
        assertEquals("⚠️ 6 天後財報：12/06（日）盤前", lines.get(3));
        assertEquals("依據：跌破 20 日低點 基礎 2、趨勢向下 +1", lines.get(4));
        assertFalse(text.contains("持股"));
        // 第一行仍以「🔴 賣出訊號」開頭：正常響鈴
        assertTrue(SignalStrength.containsTradeSignal(text));

        TradeSignal signal = alerts.get(0).signal();
        assertEquals("觀察股賣點", signal.source());
        assertEquals(TradeSignal.CANDIDATE_SELL, signal.source());
        assertEquals(SignalStrength.Side.SELL, signal.strength().side());
        assertEquals("跌破 20 日低點", signal.strength().rule());
        assertEquals("盤中", signal.session());
        assertEquals(new BigDecimal("317"), signal.price());
    }

    @Test
    void candidateBreakLowOncePerDayAndSharedWithHolding() {
        VolatilityStats stats = stats("TSM", "20", "318.48", "408");

        // 還在 20 日低點之上：不提醒
        assertTrue(evaluator.evaluateCandidate("TSM", quote("TSM", "318.48"), stats, null, null,
                Optional.empty(), MONDAY, MuteList.Rules.EMPTY).isEmpty());
        assertEquals(1, evaluator.evaluateCandidate("TSM", quote("TSM", "317"), stats, null, null,
                Optional.empty(), MONDAY, MuteList.Rules.EMPTY).size());
        assertTrue(evaluator.evaluateCandidate("TSM", quote("TSM", "310"), stats, null, null,
                Optional.empty(), MONDAY, MuteList.Rules.EMPTY).isEmpty());
        // 隔天（紐約時間換日）重新計算
        assertEquals(1, evaluator.evaluateCandidate("TSM", quote("TSM", "310"), stats, null, null,
                Optional.empty(), MONDAY.plusDays(1), MuteList.Rules.EMPTY).size());

        // 持股跌破已經通知過，當天賣光變成觀察股時不再通知一次（反過來也一樣）
        assertEquals(1, holdingSignals(holding("MU", "10", "300"), quote("MU", "317"), stats,
                Optional.empty(), MONDAY, MuteList.Rules.EMPTY).size());
        assertTrue(evaluator.evaluateCandidate("MU", quote("MU", "316"), stats, null, null,
                Optional.empty(), MONDAY, MuteList.Rules.EMPTY).isEmpty());
    }

    @Test
    void candidateBreakLowWithoutAtrStillNotifies() {
        VolatilityStats noAtr = new VolatilityStats("IPO", null, null, null, BigDecimal.TEN,
                new BigDecimal("12"), new BigDecimal("9"), null, MONDAY.minusDays(3));

        List<String> messages = evaluator.evaluateCandidate("IPO", quote("IPO", "8.5"), noAtr, null, null,
                Optional.empty(), MONDAY, MuteList.Rules.EMPTY);

        assertEquals(1, messages.size());
        assertTrue(messages.get(0).contains("現價 8.50｜20 日低 9.00（-5.56%）" + System.lineSeparator()));
        assertFalse(messages.get(0).contains("ATR"));
    }

    @Test
    void candidateBreakLowCanBeMutedOrTurnedOff() {
        VolatilityStats stats = stats("TSM", "20", "318.48", "408");

        // muted-symbols.txt 的「跌破」也關掉觀察股的跌破
        assertTrue(evaluator.evaluateCandidate("TSM", quote("TSM", "317"), stats, null, null,
                Optional.empty(), MONDAY, MuteList.parse(List.of("TSM 跌破"), MONDAY)).isEmpty());

        // candidate-break-low=false：只剩買點
        PortfolioSignalEvaluator off = new PortfolioSignalEvaluator(
                new BigDecimal("1.5"), new BigDecimal("3.0"), new BigDecimal("0.25"), 3, 7, false);
        assertTrue(off.evaluateCandidate("TSM", quote("TSM", "317"), stats, null, null,
                Optional.empty(), MONDAY, MuteList.Rules.EMPTY).isEmpty());
        assertEquals(1, off.evaluateCandidate("GLW", quote("GLW", "102"), stats("GLW", "2", "90", "101.2"),
                null, null, Optional.empty(), MONDAY, MuteList.Rules.EMPTY).size());
    }

    /** 不帶均線的持股判斷（均線只影響訊號強度）。 */
    private List<String> holdingSignals(PortfolioSheetReader.Holding holding, ExtendedHoursQuote quote,
                                        VolatilityStats stats, Optional<EarningsEvent> nextEarnings,
                                        LocalDate today, MuteList.Rules mutes) {
        return evaluator.evaluateHolding(holding, quote, stats, null, null, nextEarnings, today, mutes);
    }

    private static PortfolioSheetReader.Holding holding(String symbol, String shares, String cost) {
        return new PortfolioSheetReader.Holding(symbol, new BigDecimal(shares), new BigDecimal(cost));
    }

    private static ExtendedHoursQuote quote(String symbol, String price) {
        return new ExtendedHoursQuote(symbol, MarketSession.REGULAR,
                Instant.parse("2026-11-30T14:30:00Z"), Instant.parse("2026-11-30T21:00:00Z"),
                new BigDecimal("100"), new BigDecimal(price), TRADE_TIME);
    }

    private static VolatilityStats stats(String symbol, String atr, String low, String high) {
        return new VolatilityStats(symbol, new BigDecimal(atr), new BigDecimal("0.046"), null,
                BigDecimal.TEN, new BigDecimal(high), new BigDecimal(low), null, MONDAY.minusDays(3));
    }
}
