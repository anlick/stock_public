package idv.anlick.stock.service;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.CheapZoneCause.Category;
import idv.anlick.stock.service.VolatilityService.CorrelationGroup;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CheapZoneCauseTest {

    private static final LocalDate START = LocalDate.of(2026, 10, 1);
    private static final BigDecimal ATR = new BigDecimal("2");

    /** 30 根日 K，收盤 100 持平、量 1,000,000；最後 5 根依 lastCloses / lastVolumes。 */
    private static List<DailyBar> bars(double[] lastCloses, long[] lastVolumes) {
        List<DailyBar> bars = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            int tail = i - 25;
            double close = tail >= 0 ? lastCloses[tail] : 100;
            long volume = tail >= 0 ? lastVolumes[tail] : 1_000_000;
            bars.add(new DailyBar(START.plusDays(i), BigDecimal.valueOf(close + 1),
                    BigDecimal.valueOf(close - 1), BigDecimal.valueOf(close), volume));
        }
        return bars;
    }

    private static final long[] NORMAL = {1_000_000, 1_000_000, 1_000_000, 1_000_000, 1_000_000};

    /** 第 3 天急跌 6（= 3 ATR）。 */
    private static final double[] SHARP_DROP = {100, 99, 93, 92, 91};

    /** 每天跌一點，沒有單日急跌。 */
    private static final double[] SLIDE = {99, 98, 97, 96, 95};

    private static LocalDate day(int tail) {
        return START.plusDays(25 + tail);
    }

    @Test
    void sharpDropOnHeavyVolumeIsCompanyNews() {
        List<DailyBar> stock = bars(SHARP_DROP, new long[]{1_000_000, 1_000_000, 3_000_000, 1_500_000, 1_000_000});
        List<DailyBar> qqq = bars(new double[]{100, 100, 99.5, 99.5, 99}, NORMAL);

        CheapZoneCause.Result result = CheapZoneCause.classify(stock, ATR, "QQQ", qqq, List.of(), List.of())
                .orElseThrow();

        assertEquals(Category.NEWS, result.category());
        assertEquals(day(2), result.dropDate());
        assertEquals(-3.0, result.dropAtr().doubleValue(), 1e-9);
        assertEquals(3.0, result.volumeRatio(), 1e-9);
        assertNull(result.peerChange());
        assertEquals("疑似個股消息｜5 日 -9.0%（QQQ -1.0%）、" + format(day(2)) + " 單日 -3.0 ATR（量 3.0×）",
                result.text());
    }

    @Test
    void sharpDropRightAfterEarningsIsCompanyNewsEvenOnNormalVolume() {
        CheapZoneCause.Result result = CheapZoneCause.classify(bars(SHARP_DROP, NORMAL), ATR, "QQQ", List.of(),
                List.of(), List.of(day(1), START)).orElseThrow();

        assertEquals(Category.NEWS, result.category());
        assertEquals(day(1), result.earningsDate(), "earnings before the window are ignored");
        assertTrue(result.text().endsWith("、財報 " + format(day(1))), result.text());
    }

    @Test
    void sameDropWithTheGroupIsMarketOrSector() {
        List<DailyBar> stock = bars(SHARP_DROP, new long[]{1_000_000, 1_000_000, 3_000_000, 1_000_000, 1_000_000});
        List<DailyBar> peer = bars(new double[]{100, 98, 94, 94, 95}, NORMAL);     // 同組 -5%，超過個股 -9% 的一半

        CheapZoneCause.Result result = CheapZoneCause.classify(stock, ATR, "QQQ", List.of(), List.of(peer),
                List.of()).orElseThrow();

        assertEquals(Category.MARKET, result.category());
        assertEquals(-0.05, result.peerChange().doubleValue(), 1e-9);
        assertTrue(result.text().startsWith("大盤 / 產業連動｜5 日 -9.0%（同組 -5.0%）"), result.text());
    }

    @Test
    void slowSlideWithoutEventsIsTechnical() {
        CheapZoneCause.Result result = CheapZoneCause.classify(bars(SLIDE, NORMAL), ATR, "QQQ",
                bars(new double[]{100, 100, 100, 100, 99}, NORMAL), List.of(), List.of()).orElseThrow();

        assertEquals(Category.TECHNICAL, result.category());
        // 單日跌幅只有 0.5 ATR：說明裡不列
        assertEquals("技術性回落｜5 日 -5.0%（QQQ -1.0%）", result.text());
    }

    @Test
    void needsEnoughBarsAnAtrAndMatchingDates() {
        List<DailyBar> stock = bars(SLIDE, NORMAL);
        assertTrue(CheapZoneCause.classify(stock.subList(0, 5), ATR, "QQQ", List.of(), List.of(), List.of()).isEmpty());
        assertTrue(CheapZoneCause.classify(stock, null, "QQQ", List.of(), List.of(), List.of()).isEmpty());

        // 基準少了最後一天：不比較
        List<DailyBar> qqq = bars(SLIDE, NORMAL).subList(0, 29);
        assertNull(CheapZoneCause.classify(stock, ATR, "QQQ", qqq, List.of(), List.of())
                .orElseThrow().benchmarkChange());
    }

    @Test
    void peersComeFromTheSymbolsCorrelationGroup() {
        List<CorrelationGroup> groups = List.of(new CorrelationGroup(List.of("AMD", "NVDA", "SMCI"), 0.8),
                new CorrelationGroup(List.of("COST", "WMT"), 0.75));

        assertEquals(List.of("AMD", "SMCI"), CheapZoneCause.peersOf("NVDA", groups));
        assertEquals(List.of(), CheapZoneCause.peersOf("UNH", groups));
    }

    private static String format(LocalDate date) {
        return String.format("%02d/%02d", date.getMonthValue(), date.getDayOfMonth());
    }
}
