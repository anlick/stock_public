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

    @Test
    void needsAtLeastMinConditions() {
        // 急跌的回檔股符合 2 條（低於 MA20、RSI 偏低）
        List<DailyBar> bars = risingThenDrop(260);
        assertEquals(CheapZone.Zone.PULLBACK,
                CheapZone.read("AMD", bars, CheapZone.Rules.DEFAULT).orElseThrow().zone());
        CheapZone.Rules allThree = new CheapZone.Rules(BigDecimal.ONE, 35, new BigDecimal("0.25"), 3, 5);
        assertNull(CheapZone.read("AMD", bars, allThree).orElseThrow().zone());
        assertFalse(CheapZone.entered("AMD", bars, allThree));

        assertEquals("至少符合 2 條", CheapZone.Rules.DEFAULT.requirement());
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
}
