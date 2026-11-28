package idv.anlick.stock.api;

import idv.anlick.stock.model.EarningsEvent;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FinnhubApiTest {

    @Test
    void parsesEarningsSortedByDate() {
        // 與 Finnhub /calendar/earnings 實際回應同格式
        String body = """
                {"earningsCalendar":[
                  {"symbol":"CRWD","date":"2027-03-01","hour":"amc","quarter":4,"year":2027,"epsEstimate":0.3639},
                  {"symbol":"CRWD","date":"2026-12-01","hour":"","quarter":3,"year":2027,"epsEstimate":null},
                  {"symbol":"OTHER","date":"2026-12-02","hour":"bmo"},
                  {"symbol":"CRWD","date":"not-a-date","hour":"bmo"}
                ]}""";

        List<EarningsEvent> events = FinnhubApi.parseEarnings("crwd", body);

        assertEquals(2, events.size());
        assertEquals(LocalDate.of(2026, 12, 1), events.get(0).date());
        assertEquals("CRWD", events.get(0).symbol());
        assertEquals("時段未定", events.get(0).hourLabel());
        assertEquals("盤後", events.get(1).hourLabel());
    }

    @Test
    void missingCalendarIsEmpty() {
        assertTrue(FinnhubApi.parseEarnings("CRWD", "{}").isEmpty());
    }
}
