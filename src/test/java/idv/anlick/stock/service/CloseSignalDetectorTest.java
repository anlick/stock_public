package idv.anlick.stock.service;

import idv.anlick.stock.model.CloseSignal;
import idv.anlick.stock.model.CloseSignal.Type;
import idv.anlick.stock.model.DailyBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloseSignalDetectorTest {

    private static final LocalDate START = LocalDate.of(2026, 9, 1);

    @Test
    void breakoutAboveTwentyDayHighAndCrossAboveMovingAverages() {
        // 60 天在 99～101 間橫盤、收 100；昨天收 99（在均線下），今天收 103 突破
        List<DailyBar> bars = flat(60, "99");
        LocalDate today = START.plusDays(60);
        bars.add(bar(today, "103.5", "99", "103"));

        List<CloseSignal> signals = CloseSignalDetector.detect("NVDA", bars, today, 20, List.of(20, 50));

        assertEquals(3, signals.size());
        CloseSignal breakout = signals.get(0);
        assertEquals(Type.BREAKOUT_HIGH, breakout.type());
        assertEquals(0, new BigDecimal("101").compareTo(breakout.level()));
        assertEquals(Type.CROSS_ABOVE_MA, signals.get(1).type());
        assertEquals(20, signals.get(1).period());
        assertEquals(Type.CROSS_ABOVE_MA, signals.get(2).type());
        assertEquals(50, signals.get(2).period());
        // (103 - 99) / 99
        assertEquals(0, new BigDecimal("0.040404").compareTo(breakout.changeRatio()));
    }

    @Test
    void breakdownBelowTwentyDayLowAndCrossBelowMovingAverage() {
        List<DailyBar> bars = flat(60, "101");
        LocalDate today = START.plusDays(60);
        bars.add(bar(today, "101", "96", "97"));

        List<CloseSignal> signals = CloseSignalDetector.detect("COST", bars, today, 20, List.of(20));

        assertEquals(2, signals.size());
        assertEquals(Type.BREAKDOWN_LOW, signals.get(0).type());
        assertEquals(0, new BigDecimal("99").compareTo(signals.get(0).level()));
        assertEquals(Type.CROSS_BELOW_MA, signals.get(1).type());
    }

    @Test
    void noSignalWhenStayingAboveAverageInsideRange() {
        List<DailyBar> bars = flat(60, "100.5");
        LocalDate today = START.plusDays(60);
        bars.add(bar(today, "101", "100", "100.8"));

        assertTrue(CloseSignalDetector.detect("IBM", bars, today, 20, List.of(20, 50)).isEmpty());
    }

    @Test
    void skipsWhenLatestBarIsNotToday() {
        List<DailyBar> bars = flat(60, "99");
        bars.add(bar(START.plusDays(60), "103.5", "99", "103"));

        // 例如休市日：最後一根是前一個交易日
        assertTrue(CloseSignalDetector.detect("NVDA", bars, START.plusDays(61), 20, List.of(20)).isEmpty());
    }

    @Test
    void skipsMovingAverageWithoutEnoughHistory() {
        List<DailyBar> bars = flat(30, "99");
        LocalDate today = START.plusDays(30);
        bars.add(bar(today, "103.5", "99", "103"));

        List<CloseSignal> signals = CloseSignalDetector.detect("NVDA", bars, today, 20, List.of(20, 50));

        assertTrue(signals.stream().noneMatch(signal -> signal.period() == 50));
    }

    /** count 根橫盤日 K（高 101、低 99、收 100），最後一根收盤改為 lastClose。 */
    private static List<DailyBar> flat(int count, String lastClose) {
        List<DailyBar> bars = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String close = i == count - 1 ? lastClose : "100";
            bars.add(bar(START.plusDays(i), "101", "99", close));
        }
        return bars;
    }

    private static DailyBar bar(LocalDate date, String high, String low, String close) {
        return new DailyBar(date, new BigDecimal(high), new BigDecimal(low), new BigDecimal(close), 0);
    }
}
