package idv.anlick.stock.service;

import idv.anlick.stock.model.DailyBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CheapZoneTest {

    private static final LocalDate START = LocalDate.of(2025, 11, 3);
    /** 預設門檻、至少符合 2 條：測「至少 N 條」與便宜價取第 N 個的邏輯，不受 Rules.DEFAULT 改變影響。 */
    private static final CheapZone.Rules TWO_OF_THREE =
            new CheapZone.Rules(BigDecimal.ONE, 35, new BigDecimal("0.25"), 2, 5);

    /** close(i)，高 = 收盤 + 0.5、低 = 收盤 − 0.5，量固定。 */
    private static List<DailyBar> bars(int count, IntFunction<Double> close) {
        List<DailyBar> bars = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            double c = close.apply(i);
            bars.add(new DailyBar(START.plusDays(i), BigDecimal.valueOf(c + 0.5),
                    BigDecimal.valueOf(c - 0.5), BigDecimal.valueOf(c), 1_000_000));
        }
        return bars;
    }

    /** 一路上漲，最後一天從 229 急跌到 200。 */
    private static List<DailyBar> risingThenDrop(int count) {
        List<DailyBar> bars = bars(count - 1, i -> 100 + 0.5 * i);
        double previous = bars.get(bars.size() - 1).close().doubleValue();
        bars.add(new DailyBar(START.plusDays(count - 1), BigDecimal.valueOf(previous),
                BigDecimal.valueOf(previous - 30), BigDecimal.valueOf(previous - 29), 1_000_000));
        return bars;
    }

    private static List<DailyBar> falling(int count) {
        return bars(count, i -> 300 - 0.5 * i);
    }

    @Test
    void rsiIsFiftyWhenGainsAndLossesBalance() {
        List<DailyBar> bars = bars(15, i -> i % 2 == 0 ? 100.0 : 101.0);
        assertEquals(50.0, CheapZone.rsi(bars, 14), 1e-9);
    }

    @Test
    void rsiIsHundredWithoutLossesAndNullWithoutEnoughBars() {
        assertEquals(100.0, CheapZone.rsi(bars(15, i -> 100.0 + i), 14), 1e-9);
        assertNull(CheapZone.rsi(bars(14, i -> 100.0 + i), 14));
    }

    @Test
    void sharpDropInUptrendIsPullback() {
        CheapZone.Reading reading = CheapZone.read("AMD", risingThenDrop(260), CheapZone.Rules.DEFAULT).orElseThrow();

        assertTrue(reading.belowMa20(), "far below MA20");
        assertTrue(reading.rsiLow(), "RSI after a 29-point drop");
        assertFalse(reading.nearYearLow(), "still in the upper part of the 52-week range");
        assertEquals(2, reading.conditionsMet());
        assertEquals(200, reading.longMaPeriod());
        assertEquals(CheapZone.Zone.PULLBACK, reading.zone());
        assertTrue(reading.longMaLabel().startsWith("MA200 ") && reading.longMaLabel().endsWith(" 之上"),
                reading.longMaLabel());
        assertTrue(reading.allConditions().contains("✓｜RSI"), reading.allConditions());
    }

    @Test
    void steadyDeclineIsOversoldWithAllThreeConditions() {
        CheapZone.Reading reading = CheapZone.read("XYZ", falling(260), CheapZone.Rules.DEFAULT).orElseThrow();

        assertEquals(3, reading.conditionsMet());
        assertEquals(CheapZone.Zone.OVERSOLD, reading.zone());
        assertEquals("超跌（趨勢向下）", reading.zone().label());
        assertEquals("距 MA20 -4.8 ATR、RSI 0、52 週位置 0%", reading.metConditions());
    }

    @Test
    void steadyRiseIsNotInZone() {
        CheapZone.Reading reading = CheapZone.read("UP", bars(260, i -> 100 + 0.5 * i),
                CheapZone.Rules.DEFAULT).orElseThrow();

        assertEquals(0, reading.conditionsMet());
        assertNull(reading.zone());
    }

    @Test
    void usesMa50WhenLessThan200BarsAndSkipsBelow50() {
        CheapZone.Reading reading = CheapZone.read("NEW", risingThenDrop(60), CheapZone.Rules.DEFAULT).orElseThrow();
        assertEquals(50, reading.longMaPeriod());
        assertTrue(reading.longMaLabel().endsWith("（不足 200 日）"), reading.longMaLabel());

        assertTrue(CheapZone.read("NEW", risingThenDrop(49), CheapZone.Rules.DEFAULT).isEmpty());
    }

    @Test
    void entersOnlyOnTheFirstDayInZone() {
        assertTrue(CheapZone.entered("AMD", risingThenDrop(260), CheapZone.Rules.DEFAULT));
        // 已經連續好幾天在便宜區：不算新進入
        assertFalse(CheapZone.entered("XYZ", falling(260), CheapZone.Rules.DEFAULT));
        assertFalse(CheapZone.entered("UP", bars(260, i -> 100 + 0.5 * i), CheapZone.Rules.DEFAULT));
    }

    @Test
    void thresholdsComeFromRules() {
        CheapZone.Rules strict = new CheapZone.Rules(BigDecimal.TEN, 10, new BigDecimal("0.05"), 1, 5);
        CheapZone.Reading reading = CheapZone.read("AMD", risingThenDrop(260), strict).orElseThrow();

        assertFalse(reading.belowMa20(), "about 7.6 ATR below MA20, less than 10");
        assertEquals("收盤低於 MA20 ≥ 1 ATR、RSI ≤ 35、52 週位置 ≤ 25%", CheapZone.Rules.DEFAULT.describe());
    }

    /** 有漲有跌的走勢：漲跌幅都不為 0，RSI 與 ATR 都有意義。 */
    private static List<DailyBar> wavy() {
        return bars(260, i -> 100 + 10 * Math.sin(i * 0.15) + 0.05 * i);
    }

    /** 在 bars 後面加一根收盤 close 的日 K。 */
    private static List<DailyBar> plus(List<DailyBar> bars, BigDecimal close) {
        List<DailyBar> next = new ArrayList<>(bars);
        next.add(new DailyBar(bars.get(bars.size() - 1).date().plusDays(1),
                close.add(new BigDecimal("0.5")), close.subtract(new BigDecimal("0.5")), close, 1_000_000));
        return next;
    }

    @Test
    void conditionPricesHitTheThresholdsOnTheNextClose() {
        List<DailyBar> bars = wavy();
        CheapZone.Reading reading = CheapZone.read("W", bars, TWO_OF_THREE).orElseThrow();
        CheapZone.Prices prices = reading.prices();

        // ① 收盤 = 新的 MA20 − 1×ATR（ATR 用今天的值）
        List<DailyBar> atMa20Price = plus(bars, prices.ma20Price());
        CheapZone.Reading next = CheapZone.read("W", atMa20Price, TWO_OF_THREE).orElseThrow();
        double distance = prices.ma20Price().subtract(next.ma20()).doubleValue() / reading.atr().doubleValue();
        assertEquals(-1.0, distance, 0.01);

        // ② 收盤在這個價格時 RSI 剛好降到 35
        assertEquals(35.0, CheapZone.rsi(plus(bars, prices.rsiPrice()), CheapZone.RSI_PERIOD), 0.05);

        // ③ 52 週最低 + 25% × 區間
        BigDecimal expected = reading.yearLow()
                .add(reading.yearHigh().subtract(reading.yearLow()).multiply(new BigDecimal("0.25")))
                .setScale(2, java.math.RoundingMode.HALF_UP);
        assertEquals(expected, prices.yearPrice());

        // 便宜價 = 三個價格由高到低的第 2 個
        List<BigDecimal> sorted = new ArrayList<>(List.of(prices.ma20Price(), prices.rsiPrice(), prices.yearPrice()));
        sorted.sort(java.util.Comparator.reverseOrder());
        assertEquals(sorted.get(1), prices.cheapPrice());
        assertEquals(sorted.get(1), reading.cheapPrice());
        assertEquals(sorted.get(1).doubleValue() / reading.close().doubleValue() - 1,
                reading.cheapDistance().doubleValue(), 1e-9);
    }

    @Test
    void cheapPriceFollowsMinConditions() {
        List<DailyBar> bars = wavy();
        CheapZone.Prices any = CheapZone.read("W", bars,
                new CheapZone.Rules(BigDecimal.ONE, 35, new BigDecimal("0.25"), 1, 5)).orElseThrow().prices();
        CheapZone.Prices all = CheapZone.read("W", bars,
                new CheapZone.Rules(BigDecimal.ONE, 35, new BigDecimal("0.25"), 3, 5)).orElseThrow().prices();

        BigDecimal highest = any.ma20Price().max(any.rsiPrice()).max(any.yearPrice());
        BigDecimal lowest = any.ma20Price().min(any.rsiPrice()).min(any.yearPrice());
        assertEquals(highest, any.cheapPrice());
        assertEquals(lowest, all.cheapPrice());
    }

    @Test
    void needsAtLeastMinConditions() {
        // 急跌的回檔股符合 2 條（低於 MA20、RSI 偏低）
        List<DailyBar> bars = risingThenDrop(260);
        assertEquals(CheapZone.Zone.PULLBACK, CheapZone.read("AMD", bars, TWO_OF_THREE).orElseThrow().zone());
        CheapZone.Rules allThree = new CheapZone.Rules(BigDecimal.ONE, 35, new BigDecimal("0.25"), 3, 5);
        assertNull(CheapZone.read("AMD", bars, allThree).orElseThrow().zone());
        assertFalse(CheapZone.entered("AMD", bars, allThree));

        assertEquals("至少符合 2 條", TWO_OF_THREE.requirement());
        CheapZone.Rules any = new CheapZone.Rules(BigDecimal.ONE, 35, new BigDecimal("0.25"), 0, 5);
        assertEquals(1, any.minConditions());
        assertEquals("符合任一條", any.requirement());
    }

    @Test
    void strengthStartsFromConditionCountAndUsesStandardAdjustments() {
        List<DailyBar> bars = falling(260);
        CheapZone.Reading reading = CheapZone.read("XYZ", bars, CheapZone.Rules.DEFAULT).orElseThrow();

        SignalStrength.Result result = CheapZone.strength(reading,
                CloseSignalDetector.strengthInputs("XYZ", bars, null));

        assertEquals(SignalStrength.Side.BUY, result.side());
        assertEquals(3, result.base());
        assertEquals("超跌（趨勢向下）", result.rule());
        assertEquals(List.of("趨勢向下 −1"), result.adjustments());
        assertEquals(2, result.level());
    }

    @Test
    void sameDayCloseSellDeductsOnePointOnce() {
        List<DailyBar> bars = falling(260);
        CheapZone.Reading reading = CheapZone.read("XYZ", bars, CheapZone.Rules.DEFAULT).orElseThrow();
        SignalStrength.Inputs inputs = CloseSignalDetector.strengthInputs("XYZ", bars, null);

        SignalStrength.Result one = CheapZone.strength(reading, inputs, List.of("跌破 20 日低點"));
        assertEquals(List.of("趨勢向下 −1", "同日跌破 20 日低點 −1"), one.adjustments());
        assertEquals(1, one.level());

        // 好幾個賣出訊號：以「／」列出，只扣 1 分
        SignalStrength.Result two = CheapZone.strength(reading, inputs,
                List.of("跌破 20 日低點", "跌破 50 日均線"));
        assertEquals("基礎 3、趨勢向下 −1、同日跌破 20 日低點／跌破 50 日均線 −1", two.shortReasons());
        assertEquals(1, two.level());

        // 沒有同日賣出訊號：不扣分
        assertEquals(CheapZone.strength(reading, inputs), CheapZone.strength(reading, inputs, List.of()));
    }
}
