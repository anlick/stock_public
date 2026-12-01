package idv.anlick.stock.service;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.PaperAccount.Decision;
import idv.anlick.stock.service.PaperAccount.ExitReason;
import idv.anlick.stock.service.PaperAccount.NavRow;
import idv.anlick.stock.service.PaperAccount.SignalInfo;
import idv.anlick.stock.service.PaperAccount.SkipReason;
import idv.anlick.stock.service.PaperAccount.Trade;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static idv.anlick.stock.service.PaperAccountTest.d;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class PaperTradingMessagesTest {

    private static final LocalDate DEC_2 = LocalDate.of(2026, 12, 2);
    private static final SignalInfo CHEAP = new SignalInfo("便宜區", 2, "收盤",
            LocalDateTime.of(2026, 12, 1, 16, 31), d("37.80"));

    private static List<String> lines(String text) {
        return text.lines().toList();
    }

    private static void assertNotATradeSignal(String text) {
        assertFalse(SignalStrength.containsTradeSignal(text), text);
        assertFalse(lines(text).stream().anyMatch(line -> line.startsWith("🟢 買進訊號")
                || line.startsWith("🔴 賣出訊號")), text);
    }

    /** 30,000 開戶後在 12/02 以 37.32 成交便宜區的待成交。 */
    private static String buyMessage(PaperGroup group, PaperAccount account) {
        PaperSettings settings = PaperSettings.defaults(group);
        Decision decision = account.decide(group, settings, "NKE", DEC_2, d("37.32"), d("30000"), null,
                d("1.20"));
        Trade trade = account.buy(group, "NKE", decision, d("37.32"), DEC_2, DEC_2.atTime(4, 20), CHEAP);
        return PaperTradingMessages.buy(trade, account.position(group, "NKE"), settings, d("30000"), d("1.20"));
    }

    @Test
    void buyMessageForBothGroups() {
        // AC-41 / 7.2 節的範例
        PaperAccount account = PaperAccount.open(d("30000"), LocalDate.of(2026, 12, 1));

        String first = buyMessage(PaperGroup.FIRST, account);
        assertEquals(List.of(
                "🧪 模擬買進 NKE 80 股 @ $37.32（第一組）",
                "便宜區 ★★☆ 中｜訊號 12/01 收盤 $37.80",
                "金額 $2,985.60（淨值 10.0%）｜手續費 $2.39｜現金 $27,012.01",
                "停利 $38.63（+3.5%）｜停損 $34.71（-7%）"), lines(first));

        String second = buyMessage(PaperGroup.SECOND, account);
        assertEquals("🧪 模擬買進 NKE 80 股 @ $37.32（第二組）", lines(second).get(0));
        assertEquals("停利 $39.12（+1.5×ATR）｜停損 $34.92（-2×ATR）｜ATR 1.20", lines(second).get(3));
        assertNotATradeSignal(first);
        assertNotATradeSignal(second);
    }

    @Test
    void addOnMessageShowsTheNewPosition() {
        // AC-41：AC-13 的加碼
        PaperAccount account = PaperAccountTest.accountWithNke();
        LocalDate dec7 = LocalDate.of(2026, 12, 7);
        BigDecimal nav = d("29812.01");
        PaperSettings settings = PaperSettings.defaults(PaperGroup.FIRST);
        SignalInfo signal = new SignalInfo("觀察買點", 3, "盤中", dec7.atTime(11, 0), d("35.00"));
        Decision decision = account.decide(PaperGroup.FIRST, settings, "NKE", dec7, d("35.00"), nav, null, null);
        Trade trade = account.buy(PaperGroup.FIRST, "NKE", decision, d("35.00"), dec7, dec7.atTime(11, 0), signal);

        String text = PaperTradingMessages.buy(trade, account.position(PaperGroup.FIRST, "NKE"), settings, nav, null);

        assertEquals(List.of(
                "🧪 模擬加碼 NKE 56 股 @ $35.00（第一組）",
                "觀察買點 ★★★ 強｜訊號 12/07 盤中 $35.00",
                "金額 $1,960.00（淨值 6.6%）｜手續費 $1.57｜現金 $25,050.44",
                "持有 136 股｜均價 36.36｜停利 $37.64（+3.5%）｜停損 $33.82（-7%）"), lines(text));
    }

    @Test
    void sellMessage() {
        // AC-41：AC-25 的賣出
        PaperAccount account = PaperAccountTest.accountWithNke();
        LocalDate dec3 = LocalDate.of(2026, 12, 3);
        Trade trade = account.sell(PaperGroup.FIRST, "NKE", d("38.70"), d("0.0008"), dec3, dec3.atTime(11, 0),
                ExitReason.TAKE_PROFIT, null);

        String text = PaperTradingMessages.sell(trade, null, null);

        assertEquals(List.of(
                "🧪 模擬賣出 NKE 80 股 @ $38.70（第一組）",
                "停利｜損益 +$105.53（+3.53%）｜持有 2 天",
                "金額 $3,096.00｜手續費 $2.48｜現金 $30,105.53"), lines(text));
        assertNotATradeSignal(text);
    }

    @Test
    void backfilledSellHasAnExtraLine() {
        // AC-31 / AC-32
        PaperAccount account = PaperAccountTest.accountWithNke();
        LocalDate dec8 = LocalDate.of(2026, 12, 8);
        BigDecimal stop = d("34.7076");
        Trade trade = account.sell(PaperGroup.FIRST, "NKE", PaperAccount.money(stop), d("0.0008"), dec8, null,
                ExitReason.STOP, "補算");

        String text = PaperTradingMessages.sell(trade,
                new DailyBar(dec8, d("39.00"), d("34.00"), d("35.00"), 0), stop);

        assertEquals("停損｜損益 -$213.41（-7.14%）｜持有 7 天", lines(text).get(1));
        assertEquals("補算：12/08 日 K 高 39.00／低 34.00，碰到停損線 34.71", lines(text).get(3));
    }

    @Test
    void dailySummaryListsBothGroups() {
        // AC-43
        PaperAccount account = PaperAccountTest.accountWithNke();
        LocalDate dec4 = LocalDate.of(2026, 12, 4);
        NavRow first = account.closeDay(PaperGroup.FIRST, dec4, Map.of("NKE", d("36.10")), null);
        NavRow second = account.closeDay(PaperGroup.SECOND, dec4, Map.of("NKE", d("36.10")), null);
        Map<SkipReason, Integer> skips = new EnumMap<>(SkipReason.class);
        skips.put(SkipReason.EARNINGS, 1);
        skips.put(SkipReason.NO_CASH, 2);

        String text = PaperTradingMessages.summary(dec4, List.of(
                new PaperTradingMessages.GroupSummary(PaperGroup.FIRST, first,
                        List.copyOf(account.positions(PaperGroup.FIRST)), 6, skips),
                new PaperTradingMessages.GroupSummary(PaperGroup.SECOND, second,
                        List.copyOf(account.positions(PaperGroup.SECOND)), 6, Map.of())),
                List.of("⚠️ 設定檔第一組有誤（停利 % 與停利 ×ATR 都有填），沿用 12/01 的設定"));

        assertEquals(List.of(
                "🧪 模擬交易｜12/04（五）收盤",
                "第一組｜淨值 $29,900.01（今日 -0.33%）",
                "　累計 -0.33%｜最大回撤 -0.33%｜現金 $27,012.01",
                "　持倉 1/6 檔｜今日 買 0、賣 0｜已實現 $0.00",
                "　・NKE 80 股 均價 37.32｜收盤 36.10（-3.27%）",
                "　略過：財報將至 1、現金不足 2",
                "第二組｜淨值 $29,900.01（今日 -0.33%）",
                "　累計 -0.33%｜最大回撤 -0.33%｜現金 $27,012.01",
                "　持倉 1/6 檔｜今日 買 0、賣 0｜已實現 $0.00",
                "　・NKE 80 股 均價 37.32｜收盤 36.10（-3.27%）",
                "⚠️ 設定檔第一組有誤（停利 % 與停利 ×ATR 都有填），沿用 12/01 的設定"), lines(text));
        assertNotATradeSignal(text);
    }

    @Test
    void summaryWithoutTradesOrPositions() {
        PaperAccount account = PaperAccount.open(d("30000"), LocalDate.of(2026, 12, 1));
        LocalDate dec2 = DEC_2;
        NavRow row = account.closeDay(PaperGroup.FIRST, dec2, Map.of(), null);

        String text = PaperTradingMessages.summary(dec2, List.of(
                new PaperTradingMessages.GroupSummary(PaperGroup.FIRST, row, List.of(), 6, Map.of())), List.of());

        assertEquals(List.of(
                "🧪 模擬交易｜12/02（三）收盤",
                "第一組｜淨值 $30,000.00（今日 0.00%）",
                "　累計 0.00%｜最大回撤 0.00%｜現金 $30,000.00",
                "　持倉 0/6 檔｜今日 買 0、賣 0｜已實現 $0.00"), lines(text));
    }
}
