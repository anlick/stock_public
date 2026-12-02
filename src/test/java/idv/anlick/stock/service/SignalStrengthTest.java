package idv.anlick.stock.service;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.service.SignalStrength.Daily;
import idv.anlick.stock.service.SignalStrength.Inputs;
import idv.anlick.stock.service.SignalStrength.Result;
import idv.anlick.stock.service.SignalStrength.Side;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SignalStrengthTest {

    private static final Daily UPTREND = new Daily(new BigDecimal("2"), new BigDecimal("100"),
            new BigDecimal("95"), null);
    private static final Daily DOWNTREND = new Daily(new BigDecimal("2"), new BigDecimal("90"),
            new BigDecimal("95"), null);

    @Test
    void headerAndBasisShowSideLevelAndReasons() {
        Result result = SignalStrength.score(Side.BUY, 2, "突破 20 日高點",
                new Inputs(new BigDecimal("101"), UPTREND, MarketSession.REGULAR));

        assertEquals(3, result.level());
        assertEquals("🟢 買進訊號｜強度 ★★★ 強", result.header());
        assertEquals("依據：突破 20 日高點 基礎 2、趨勢向上 +1", result.basis());
        assertEquals("基礎 2、趨勢向上 +1", result.shortReasons());
    }

    @Test
    void trendCountsOppositeWaysForBuyAndSell() {
        Inputs down = new Inputs(new BigDecimal("92"), DOWNTREND, null);

        assertEquals(1, SignalStrength.score(Side.BUY, 2, "買入價", down).level());
        assertEquals(3, SignalStrength.score(Side.SELL, 2, "賣出價", down).level());

        // 現價在 MA50 之上但 MA20 < MA50：趨勢不明，不加不扣
        Result mixed = SignalStrength.score(Side.BUY, 2, "買入價",
                new Inputs(new BigDecimal("96"), new Daily(null, new BigDecimal("90"),
                        new BigDecimal("95"), null), null));
        assertEquals(2, mixed.level());
        assertTrue(mixed.adjustments().isEmpty());
    }

    @Test
    void stretchedPriceCountsAgainstBuyAndForSell() {
        // 現價 105 比 MA20 100 高 2.5×ATR
        Inputs stretched = new Inputs(new BigDecimal("105"), UPTREND, null);

        Result buy = SignalStrength.score(Side.BUY, 2, "突破", stretched);
        assertEquals(2, buy.level());
        assertTrue(buy.adjustments().contains("高於 MA20 2.5×ATR（追高）−1"));

        Result sell = SignalStrength.score(Side.SELL, 1, "停利線", stretched);
        assertEquals(1, sell.level()); // 1 − 1（趨勢向上）+ 1（漲多）
        assertTrue(sell.adjustments().contains("高於 MA20 2.5×ATR（漲多）+1"));
    }

    @Test
    void earningsVolumeAndSessionAdjustments() {
        Daily earningsIn5 = new Daily(null, null, null, 5L);
        Daily earningsIn2 = new Daily(null, null, null, 2L);
        BigDecimal price = new BigDecimal("50");

        assertEquals(List.of("5 天後財報 −1"), SignalStrength.score(Side.BUY, 2, "x",
                new Inputs(price, earningsIn5, null)).adjustments());
        // 賣出只看 3 天內的財報
        assertTrue(SignalStrength.score(Side.SELL, 2, "x",
                new Inputs(price, earningsIn5, null)).adjustments().isEmpty());
        assertEquals(List.of("2 天後財報 +1"), SignalStrength.score(Side.SELL, 2, "x",
                new Inputs(price, earningsIn2, null)).adjustments());

        assertEquals(List.of("量 1.6 倍 +1"), SignalStrength.score(Side.BUY, 1, "x",
                new Inputs(price, Daily.NONE, null, 1.6)).adjustments());
        assertTrue(SignalStrength.score(Side.BUY, 1, "x",
                new Inputs(price, Daily.NONE, null, 1.2)).adjustments().isEmpty());

        // 放量但當日漲跌和訊號方向相反：不加分，依據裡註明原因
        Result buyOnDownDay = SignalStrength.score(Side.BUY, 1, "x",
                new Inputs(price, Daily.NONE, null, 2.0, new BigDecimal("-0.01")));
        assertEquals(1, buyOnDownDay.level());
        assertEquals(List.of("量 2.0 倍但當日收跌，不加分"), buyOnDownDay.adjustments());
        assertEquals(List.of("量 2.0 倍 +1"), SignalStrength.score(Side.SELL, 1, "x",
                new Inputs(price, Daily.NONE, null, 2.0, new BigDecimal("-0.01"))).adjustments());
        assertEquals(List.of("量 2.0 倍但當日收漲，不加分"), SignalStrength.score(Side.SELL, 1, "x",
                new Inputs(price, Daily.NONE, null, 2.0, new BigDecimal("0.01"))).adjustments());
        assertEquals(List.of("量 2.0 倍但當日平盤，不加分"), SignalStrength.score(Side.BUY, 1, "x",
                new Inputs(price, Daily.NONE, null, 2.0, BigDecimal.ZERO)).adjustments());

        Result post = SignalStrength.score(Side.SELL, 2, "x",
                new Inputs(price, Daily.NONE, MarketSession.POST));
        assertEquals(1, post.level());
        assertEquals(List.of("盤後量少 −1"), post.adjustments());
    }

    @Test
    void levelIsClampedAndFixedIgnoresAdjustments() {
        Result floor = SignalStrength.score(Side.BUY, 1, "x",
                new Inputs(new BigDecimal("92"), new Daily(null, new BigDecimal("90"),
                        new BigDecimal("95"), 1L), MarketSession.PRE));
        assertEquals(1, floor.level());
        assertEquals("★☆☆", floor.stars());
        assertEquals("弱", floor.levelLabel());

        Result stop = SignalStrength.fixed(Side.SELL, 3, "停損線");
        assertEquals("🔴 賣出訊號｜強度 ★★★ 強", stop.header());
        assertEquals("依據：停損線 固定為強", stop.basis());
    }

    @Test
    void extraAdjustmentsComeLastAndApplyBeforeClamping() {
        List<SignalStrength.Adjustment> sameDaySell =
                List.of(new SignalStrength.Adjustment(-1, "同日跌破 20 日低點 −1"));

        // 基礎 2、趨勢向下 −1、同日 −1 = 0，限制成 1
        Result down = SignalStrength.score(Side.BUY, 2, "回檔便宜",
                new Inputs(new BigDecimal("92"), DOWNTREND, null), sameDaySell);
        assertEquals(List.of("趨勢向下 −1", "同日跌破 20 日低點 −1"), down.adjustments());
        assertEquals("基礎 2、趨勢向下 −1、同日跌破 20 日低點 −1", down.shortReasons());
        assertEquals(1, down.level());

        // 基礎 3、趨勢向上 +1 = 4，先扣 1 再限制：仍是 3，而不是「限制成 3 再扣成 2」
        Result up = SignalStrength.score(Side.BUY, 3, "回檔便宜",
                new Inputs(new BigDecimal("101"), UPTREND, null), sameDaySell);
        assertEquals(3, up.level());

        // 沒有額外加減分時和原本的 score 一樣
        Result plain = SignalStrength.score(Side.BUY, 2, "回檔便宜",
                new Inputs(new BigDecimal("101"), UPTREND, null), List.of());
        assertEquals(List.of("趨勢向上 +1"), plain.adjustments());
        assertEquals(3, plain.level());
    }

    @Test
    void closeInputsUseTodaysBarVolumeAndAverages() {
        List<DailyBar> bars = new ArrayList<>();
        LocalDate day = LocalDate.of(2026, 9, 1);
        for (int i = 0; i < 55; i++) {
            bars.add(new DailyBar(day.plusDays(i), new BigDecimal("101"), new BigDecimal("99"),
                    new BigDecimal("100"), 1_000_000));
        }
        bars.add(new DailyBar(day.plusDays(55), new BigDecimal("106"), new BigDecimal("100"),
                new BigDecimal("105"), 2_000_000));

        Inputs inputs = CloseSignalDetector.strengthInputs("AMD", bars, 3L);

        assertEquals(0, new BigDecimal("105").compareTo(inputs.price()));
        assertEquals(2.0, inputs.volumeRatio(), 1e-9);
        assertEquals(0, new BigDecimal("0.05").compareTo(inputs.dayChange()));
        assertEquals(0, new BigDecimal("100.25").compareTo(inputs.daily().ma20()));
        assertEquals(0, new BigDecimal("100.1").compareTo(inputs.daily().ma50()));
        assertEquals(3L, inputs.daily().earningsInDays());
        assertTrue(inputs.daily().atr().signum() > 0);

        // 沒有成交量資料時不判斷量能
        List<DailyBar> noVolume = bars.stream()
                .map(bar -> new DailyBar(bar.date(), bar.high(), bar.low(), bar.close(), 0))
                .toList();
        assertNull(CloseSignalDetector.volumeRatio(noVolume));
    }
}
