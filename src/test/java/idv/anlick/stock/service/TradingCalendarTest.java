package idv.anlick.stock.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TradingCalendarTest {

    @Test
    void holidaysAndWeekendsAreNotTradingDaysButEarlyClosesAre() {
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 11, 26))); // 感恩節
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2026, 11, 27)));  // 提早收盤日照常算
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 12, 25))); // 聖誕節
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2026, 12, 24)));  // 聖誕夜提早收盤
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 12, 5)));  // 週六
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 12, 6)));  // 週日
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2026, 12, 1)));
    }

    @Test
    void coversTwentySixToTwentyEight() {
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 7, 3)));   // 獨立紀念日提前
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2027, 3, 26)));  // 耶穌受難日
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2027, 12, 24))); // 聖誕節提前
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2027, 12, 31)));  // 2028 元旦是週六，前一天照常開盤
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2028, 11, 23))); // 感恩節
        assertTrue(TradingCalendar.covers(LocalDate.of(2028, 12, 31)));
        assertFalse(TradingCalendar.covers(LocalDate.of(2029, 1, 2)));
        assertEquals(29, TradingCalendar.HOLIDAYS.size());
    }

    @Test
    void nextAndPreviousSkipWeekendsAndHolidays() {
        // AC-9：週五收盤 → 下週一；11/25（三）盤後 → 11/27（五）
        assertEquals(LocalDate.of(2026, 12, 7), TradingCalendar.next(LocalDate.of(2026, 12, 4)));
        assertEquals(LocalDate.of(2026, 11, 27), TradingCalendar.next(LocalDate.of(2026, 11, 25)));
        assertEquals(LocalDate.of(2026, 12, 2), TradingCalendar.next(LocalDate.of(2026, 12, 1)));
        // AC-27：財報 11/27 盤前 → 前一個交易日 11/25；財報 12/21（一）→ 12/18（五）
        assertEquals(LocalDate.of(2026, 11, 25), TradingCalendar.previous(LocalDate.of(2026, 11, 27)));
        assertEquals(LocalDate.of(2026, 12, 18), TradingCalendar.previous(LocalDate.of(2026, 12, 21)));
    }

    @Test
    void onOrAfterRollsForwardAndPlusTradingDaysCountsTradingDays() {
        // AC-26：11/27 + 28 天 = 12/25 休市 → 12/28（一）
        assertEquals(LocalDate.of(2026, 12, 28), TradingCalendar.onOrAfter(LocalDate.of(2026, 12, 25)));
        assertEquals(LocalDate.of(2026, 12, 30), TradingCalendar.onOrAfter(LocalDate.of(2026, 12, 30)));
        // AC-18：週一賣出 + 3 個交易日 = 週四；11/25 + 3 = 12/01
        assertEquals(LocalDate.of(2026, 12, 10), TradingCalendar.plusTradingDays(LocalDate.of(2026, 12, 7), 3));
        assertEquals(LocalDate.of(2026, 12, 1), TradingCalendar.plusTradingDays(LocalDate.of(2026, 11, 25), 3));
        assertEquals(LocalDate.of(2026, 12, 7), TradingCalendar.plusTradingDays(LocalDate.of(2026, 12, 7), 0));
    }
}
