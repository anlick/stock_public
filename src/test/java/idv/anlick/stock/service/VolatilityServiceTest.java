package idv.anlick.stock.service;

import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.VolatilityStats;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VolatilityServiceTest {

    @Test
    void computesAtrAndTenDayRange() {
        // 15 根：第一根只當前收；之後每天高低差 2，並有一天跳空
        List<DailyBar> bars = new ArrayList<>();
        LocalDate date = LocalDate.of(2026, 11, 1);
        bars.add(bar(date, "101", "99", "100"));
        for (int i = 1; i <= 14; i++) {
            bars.add(bar(date.plusDays(i), "101", "99", "100"));
        }
        // 最後一天跳空到 110：TR = max(111-109, |111-100|, |109-100|) = 11
        bars.set(14, bar(date.plusDays(14), "111", "109", "110"));

        VolatilityStats stats = VolatilityService.compute("NVDA", bars).orElseThrow();

        // (13 × 2 + 11) / 14 = 37 / 14 ≈ 2.642857
        assertEquals(0, new BigDecimal("2.6429").compareTo(stats.atr()));
        assertEquals(0, new BigDecimal("0.024026").compareTo(stats.atrPercent()));
        assertEquals(0, new BigDecimal("111").compareTo(stats.rangeHigh()));
        assertEquals(0, new BigDecimal("99").compareTo(stats.rangeLow()));
        assertEquals(date.plusDays(14), stats.asOf());
    }

    @Test
    void needsAtLeastFifteenBars() {
        List<DailyBar> bars = new ArrayList<>();
        for (int i = 0; i < 14; i++) {
            bars.add(bar(LocalDate.of(2026, 11, 1).plusDays(i), "101", "99", "100"));
        }

        assertTrue(VolatilityService.compute("NVDA", bars).isEmpty());
    }

    @Test
    void refreshKeepsPreviousValueWhenFetchFails() {
        YahooChartApi yahoo = mock(YahooChartApi.class);
        List<DailyBar> bars = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            bars.add(bar(LocalDate.of(2026, 11, 1).plusDays(i), "101", "99", "100"));
        }
        when(yahoo.getDailyBars(any(), any())).thenReturn(bars);
        VolatilityService service = new VolatilityService(yahoo);
        service.refresh(Set.of("NVDA"), Instant.now());

        when(yahoo.getDailyBars(any(), any())).thenReturn(List.of());
        service.refresh(Set.of("NVDA"), Instant.now());

        assertEquals(0, new BigDecimal("0.02").compareTo(
                service.atrPercentBySymbol().get("NVDA")));
    }

    @Test
    void percentileShowsExpandingVolatilityAndDollarVolumeAveragesTwentyDays() {
        // 80 根平靜日（TR = 2），最後 14 根放大（TR = 6）→ 目前 ATR% 是一年最高
        List<DailyBar> bars = new ArrayList<>();
        LocalDate date = LocalDate.of(2026, 1, 1);
        for (int i = 0; i < 80; i++) {
            bars.add(bar(date.plusDays(i), "101", "99", "100", 1_000_000));
        }
        for (int i = 80; i < 94; i++) {
            bars.add(bar(date.plusDays(i), "103", "97", "100", 3_000_000));
        }

        VolatilityStats stats = VolatilityService.compute("SMCI", bars).orElseThrow();

        assertEquals(0, BigDecimal.ONE.compareTo(stats.atrPercentile()));
        // 最後 20 天：14 天 × 3 億 + 6 天 × 1 億 → 平均 2.4 億
        assertEquals(0, new BigDecimal("240000000").compareTo(stats.avgDollarVolume20()));
    }

    @Test
    void percentileNeedsAboutThreeMonthsOfHistory() {
        List<DailyBar> bars = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            bars.add(bar(LocalDate.of(2026, 1, 1).plusDays(i), "101", "99", "100", 0));
        }

        VolatilityStats stats = VolatilityService.compute("NOK", bars).orElseThrow();

        assertNull(stats.atrPercentile());
        assertNull(stats.avgDollarVolume20());
    }

    @Test
    void groupsSymbolsWhoseReturnsMoveTogether() {
        // AMD 與 NVDA 同方向（NVDA 幅度加倍）、TSM 跟著 NVDA；COST 與 AMD 反向交錯
        LocalDate start = LocalDate.of(2026, 1, 1);
        List<DailyBar> amd = new ArrayList<>();
        List<DailyBar> nvda = new ArrayList<>();
        List<DailyBar> tsm = new ArrayList<>();
        List<DailyBar> cost = new ArrayList<>();
        double a = 100;
        double n = 100;
        double t = 100;
        double c = 100;
        for (int i = 0; i < 70; i++) {
            double move = (i % 3 == 0 ? 0.02 : -0.01) * (1 + (i % 5) * 0.1);
            a *= 1 + move;
            n *= 1 + move * 2;
            t *= 1 + move * 1.5 + (i % 2 == 0 ? 0.001 : -0.001);
            c *= 1 + (i % 2 == 0 ? 0.01 : -0.01);
            LocalDate date = start.plusDays(i);
            amd.add(closeOnly(date, a));
            nvda.add(closeOnly(date, n));
            tsm.add(closeOnly(date, t));
            cost.add(closeOnly(date, c));
        }

        List<VolatilityService.CorrelationGroup> groups = VolatilityService.correlationGroups(
                Map.of("AMD", amd, "NVDA", nvda, "TSM", tsm, "COST", cost), 0.7, 60);

        assertEquals(1, groups.size());
        assertEquals(List.of("AMD", "NVDA", "TSM"), groups.get(0).symbols());
        assertTrue(groups.get(0).averageCorrelation() > 0.9);
    }

    @Test
    void doesNotChainWeaklyRelatedSymbolsIntoOneGroup() {
        // B = A 與 C 各半：A~B、B~C 都高，但 A 與 C 彼此獨立 → 不可併成 A、B、C 一組
        LocalDate start = LocalDate.of(2026, 1, 1);
        java.util.Random random = new java.util.Random(42);
        List<DailyBar> a = new ArrayList<>();
        List<DailyBar> b = new ArrayList<>();
        List<DailyBar> c = new ArrayList<>();
        double pa = 100;
        double pb = 100;
        double pc = 100;
        for (int i = 0; i < 70; i++) {
            double ra = random.nextGaussian() * 0.02;
            double rc = random.nextGaussian() * 0.02;
            pa *= 1 + ra;
            pb *= 1 + (ra + rc) / 2;
            pc *= 1 + rc;
            a.add(closeOnly(start.plusDays(i), pa));
            b.add(closeOnly(start.plusDays(i), pb));
            c.add(closeOnly(start.plusDays(i), pc));
        }

        List<VolatilityService.CorrelationGroup> groups = VolatilityService.correlationGroups(
                Map.of("A", a, "B", b, "C", c), 0.5, 60);

        assertEquals(1, groups.size());
        assertEquals(2, groups.get(0).symbols().size());
        assertTrue(groups.get(0).symbols().contains("B"));
        assertTrue(groups.get(0).averageCorrelation() >= 0.5);
    }

    @Test
    void correlationNeedsEnoughCommonDays() {
        LocalDate start = LocalDate.of(2026, 1, 1);
        List<DailyBar> a = new ArrayList<>();
        List<DailyBar> b = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            a.add(closeOnly(start.plusDays(i), 100 + i));
            b.add(closeOnly(start.plusDays(i), 100 + i));
        }

        assertTrue(VolatilityService.correlationGroups(Map.of("A", a, "B", b), 0.7, 60).isEmpty());
    }

    private static DailyBar closeOnly(LocalDate date, double close) {
        BigDecimal value = BigDecimal.valueOf(close);
        return new DailyBar(date, value, value, value, 0);
    }

    private static DailyBar bar(LocalDate date, String high, String low, String close) {
        return bar(date, high, low, close, 0);
    }

    private static DailyBar bar(LocalDate date, String high, String low, String close, long volume) {
        return new DailyBar(date, new BigDecimal(high), new BigDecimal(low), new BigDecimal(close), volume);
    }
}
