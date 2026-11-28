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
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        assertEquals(0, new BigDecimal("111").compareTo(stats.high10()));
        assertEquals(0, new BigDecimal("99").compareTo(stats.low10()));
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

    private static DailyBar bar(LocalDate date, String high, String low, String close) {
        return new DailyBar(date, new BigDecimal(high), new BigDecimal(low), new BigDecimal(close));
    }
}
