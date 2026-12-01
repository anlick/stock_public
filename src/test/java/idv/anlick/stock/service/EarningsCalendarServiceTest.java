package idv.anlick.stock.service;

import idv.anlick.stock.api.FinnhubApi;
import idv.anlick.stock.model.EarningsEvent;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EarningsCalendarServiceTest {

    // 2026-12-04 是週五
    private static final LocalDate FRIDAY = LocalDate.of(2026, 12, 4);

    @Test
    void refreshesAndKeepsOldDataWhenAQueryFails() {
        FinnhubApi finnhub = mock(FinnhubApi.class);
        when(finnhub.getEarnings(eq("CRWD"), any(), any())).thenReturn(Optional.of(List.of(
                event("CRWD", FRIDAY, "amc"))));
        when(finnhub.getEarnings(eq("COST"), any(), any())).thenReturn(Optional.of(List.of(
                event("COST", FRIDAY.plusDays(6), "amc"))));
        EarningsCalendarService service = new EarningsCalendarService(finnhub, 10, Duration.ZERO);
        service.refresh(Set.of("CRWD", "COST"), FRIDAY);

        when(finnhub.getEarnings(eq("COST"), any(), any())).thenReturn(Optional.empty());
        service.refresh(Set.of("CRWD", "COST"), FRIDAY);

        List<EarningsEvent> upcoming = service.upcoming(FRIDAY);
        assertEquals(2, upcoming.size());
        assertEquals("CRWD", upcoming.get(0).symbol());
        assertEquals("COST", upcoming.get(1).symbol());
    }

    @Test
    void alsoFetchesTheLastWeekButUpcomingStartsToday() {
        FinnhubApi finnhub = mock(FinnhubApi.class);
        when(finnhub.getEarnings(eq("CRWD"), any(), any())).thenReturn(Optional.of(List.of(
                event("CRWD", FRIDAY.minusDays(2), "amc"))));
        EarningsCalendarService service = new EarningsCalendarService(finnhub, 10, Duration.ZERO);

        service.refresh(Set.of("CRWD"), FRIDAY);

        // 便宜區判斷成因用得到 2 天前的財報；即將到來的財報清單不受影響
        verify(finnhub).getEarnings("CRWD", FRIDAY.minusDays(7), FRIDAY.plusDays(10));
        assertEquals(1, service.between(FRIDAY.minusDays(5), FRIDAY).size());
        assertTrue(service.upcoming(FRIDAY).isEmpty());
    }

    @Test
    void sessionNotesCoverTodayAndNextWeekday() {
        FinnhubApi finnhub = mock(FinnhubApi.class);
        when(finnhub.getEarnings(eq("CRWD"), any(), any())).thenReturn(Optional.of(List.of(
                event("CRWD", FRIDAY, "amc"))));
        when(finnhub.getEarnings(eq("AMD"), any(), any())).thenReturn(Optional.of(List.of(
                event("AMD", LocalDate.of(2026, 12, 7), "bmo")))); // 下週一
        EarningsCalendarService service = new EarningsCalendarService(finnhub, 10, Duration.ZERO);
        service.refresh(Set.of("CRWD", "AMD"), FRIDAY);

        List<String> notes = service.sessionNotes(FRIDAY);

        assertEquals(List.of("📅 今日財報：CRWD（盤後）", "📅 下一交易日財報：AMD（盤前）"), notes);
        assertTrue(service.sessionNotes(FRIDAY.plusDays(4)).isEmpty());
    }

    private static EarningsEvent event(String symbol, LocalDate date, String hour) {
        return new EarningsEvent(symbol, date, hour, null);
    }
}
