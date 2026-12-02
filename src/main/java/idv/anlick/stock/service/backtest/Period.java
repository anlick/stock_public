package idv.anlick.stock.service.backtest;

import idv.anlick.stock.service.TradingCalendar;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 一段回測期間。兩段期間各自從起始資金重新開始，互不延續。
 *
 * @param name            「調參數期」或「驗證期」
 * @param configuredStart 設定的起日
 * @param configuredEnd   設定的迄日（空白時為最後一個完整交易日；晚於它時已經改成它）
 * @param days            [configuredStart, configuredEnd] 之間 {@link TradingCalendar} 的交易日
 */
public record Period(String name, LocalDate configuredStart, LocalDate configuredEnd, List<LocalDate> days) {

    public static final String TUNING = "調參數期";
    public static final String VALIDATION = "驗證期";

    public Period {
        days = List.copyOf(days);
    }

    public static Period of(String name, LocalDate start, LocalDate end) {
        List<LocalDate> days = new ArrayList<>();
        for (LocalDate day = TradingCalendar.onOrAfter(start); !day.isAfter(end); day = TradingCalendar.next(day)) {
            days.add(day);
        }
        return new Period(name, start, end, days);
    }

    /** 實際的第一個交易日。 */
    public LocalDate start() {
        return days.get(0);
    }

    /** 實際的最後一個交易日。 */
    public LocalDate end() {
        return days.get(days.size() - 1);
    }
}
