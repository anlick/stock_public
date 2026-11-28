package idv.anlick.stock.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketHoursServiceTest {

    private final MarketHoursService service = new MarketHoursService();

    @Test
    void fallsBackToClockWithoutYahooData() {
        // 2026-11-30 週一，美東 = UTC-5
        assertFalse(service.isRegularSession(Instant.parse("2026-11-30T14:29:00Z"))); // 09:29 ET
        assertTrue(service.isRegularSession(Instant.parse("2026-11-30T14:30:00Z")));  // 09:30 ET
        assertTrue(service.isRegularSession(Instant.parse("2026-11-30T20:59:00Z")));  // 15:59 ET
        assertFalse(service.isRegularSession(Instant.parse("2026-11-30T21:00:00Z"))); // 16:00 ET
        assertFalse(service.isRegularSession(Instant.parse("2026-11-29T15:00:00Z"))); // 週日
    }

    @Test
    void earlyCloseFromYahooEndsRegularSessionEarly() {
        // 2026-11-27 感恩節隔天：09:30–13:00 ET
        Instant start = Instant.parse("2026-11-27T14:30:00Z");
        Instant end = Instant.parse("2026-11-27T18:00:00Z");
        service.recordRegularWindow(start, end, Instant.parse("2026-11-27T10:00:00Z"));

        assertTrue(service.isRegularSession(Instant.parse("2026-11-27T17:59:00Z")));  // 12:59 ET
        assertFalse(service.isRegularSession(Instant.parse("2026-11-27T18:30:00Z"))); // 13:30 ET
    }

    @Test
    void holidayWhenTodaysYahooDataPointsToAnotherDay() {
        // 2026-11-26 感恩節休市：當天 Yahoo 回的是前一個交易日 11/25 的時段
        service.recordRegularWindow(
                Instant.parse("2026-11-25T14:30:00Z"), Instant.parse("2026-11-25T21:00:00Z"),
                Instant.parse("2026-11-26T12:00:00Z"));

        assertFalse(service.isRegularSession(Instant.parse("2026-11-26T16:00:00Z"))); // 11:00 ET
    }

    @Test
    void staleYahooDataFromAnotherDayIsIgnored() {
        service.recordRegularWindow(
                Instant.parse("2026-11-27T14:30:00Z"), Instant.parse("2026-11-27T18:00:00Z"),
                Instant.parse("2026-11-27T10:00:00Z"));

        // 週一還沒拿到新資料：退回時鐘判斷，不沿用上週五的提早收盤
        assertTrue(service.isRegularSession(Instant.parse("2026-11-30T19:00:00Z"))); // 14:00 ET
    }
}
