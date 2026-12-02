package idv.anlick.stock.service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Set;

/**
 * NYSE 交易日：週末與全日休市日不算，提早收盤日（例如感恩節隔天、聖誕夜）照常算交易日。
 *
 * <p>模擬交易的成交日、冷卻期、時間停損與財報出場日都要事先知道未來的休市日，所以這裡放一份固定清單。
 * <b>每年要補上新一年的休市日</b>（NYSE 官網 Holidays &amp; Trading Hours），清單外的年份只排除週末。
 */
public final class TradingCalendar {

    /** 清單從哪一年開始涵蓋（回測會用到 2021 年以後的交易日）。 */
    public static final int FIRST_COVERED_YEAR = 2021;
    /** 清單涵蓋到哪一年。 */
    public static final int LAST_COVERED_YEAR = 2028;

    static final Set<LocalDate> HOLIDAYS = Set.of(
            // 2021（六月節還不是休市日；2022 元旦是週六，2021-12-31 照常開盤）
            LocalDate.of(2021, 1, 1),
            LocalDate.of(2021, 1, 18),
            LocalDate.of(2021, 2, 15),
            LocalDate.of(2021, 4, 2),
            LocalDate.of(2021, 5, 31),
            LocalDate.of(2021, 7, 5),   // 獨立紀念日（7/4 週日，延後一天）
            LocalDate.of(2021, 9, 6),
            LocalDate.of(2021, 11, 25),
            LocalDate.of(2021, 12, 24), // 聖誕節（12/25 週六，提前一天）
            // 2022
            LocalDate.of(2022, 1, 17),
            LocalDate.of(2022, 2, 21),
            LocalDate.of(2022, 4, 15),
            LocalDate.of(2022, 5, 30),
            LocalDate.of(2022, 6, 20),  // 六月節（6/19 週日，延後一天）
            LocalDate.of(2022, 7, 4),
            LocalDate.of(2022, 9, 5),
            LocalDate.of(2022, 11, 24),
            LocalDate.of(2022, 12, 26), // 聖誕節（12/25 週日，延後一天）
            // 2023
            LocalDate.of(2023, 1, 2),   // 元旦（1/1 週日，延後一天）
            LocalDate.of(2023, 1, 16),
            LocalDate.of(2023, 2, 20),
            LocalDate.of(2023, 4, 7),
            LocalDate.of(2023, 5, 29),
            LocalDate.of(2023, 6, 19),
            LocalDate.of(2023, 7, 4),
            LocalDate.of(2023, 9, 4),
            LocalDate.of(2023, 11, 23),
            LocalDate.of(2023, 12, 25),
            // 2024
            LocalDate.of(2024, 1, 1),
            LocalDate.of(2024, 1, 15),
            LocalDate.of(2024, 2, 19),
            LocalDate.of(2024, 3, 29),
            LocalDate.of(2024, 5, 27),
            LocalDate.of(2024, 6, 19),
            LocalDate.of(2024, 7, 4),
            LocalDate.of(2024, 9, 2),
            LocalDate.of(2024, 11, 28),
            LocalDate.of(2024, 12, 25),
            // 2025
            LocalDate.of(2025, 1, 1),
            LocalDate.of(2025, 1, 9),   // 卡特總統國殤日
            LocalDate.of(2025, 1, 20),
            LocalDate.of(2025, 2, 17),
            LocalDate.of(2025, 4, 18),
            LocalDate.of(2025, 5, 26),
            LocalDate.of(2025, 6, 19),
            LocalDate.of(2025, 7, 4),
            LocalDate.of(2025, 9, 1),
            LocalDate.of(2025, 11, 27),
            LocalDate.of(2025, 12, 25),
            // 2026
            LocalDate.of(2026, 1, 1),   // 元旦
            LocalDate.of(2026, 1, 19),  // 金恩紀念日
            LocalDate.of(2026, 2, 16),  // 總統日
            LocalDate.of(2026, 4, 3),   // 耶穌受難日
            LocalDate.of(2026, 5, 25),  // 陣亡將士紀念日
            LocalDate.of(2026, 6, 19),  // 六月節
            LocalDate.of(2026, 7, 3),   // 獨立紀念日（7/4 週六，提前一天）
            LocalDate.of(2026, 9, 7),   // 勞動節
            LocalDate.of(2026, 11, 26), // 感恩節
            LocalDate.of(2026, 12, 25), // 聖誕節
            // 2027
            LocalDate.of(2027, 1, 1),
            LocalDate.of(2027, 1, 18),
            LocalDate.of(2027, 2, 15),
            LocalDate.of(2027, 3, 26),
            LocalDate.of(2027, 5, 31),
            LocalDate.of(2027, 6, 18),  // 六月節（6/19 週六，提前一天）
            LocalDate.of(2027, 7, 5),   // 獨立紀念日（7/4 週日，延後一天）
            LocalDate.of(2027, 9, 6),
            LocalDate.of(2027, 11, 25),
            LocalDate.of(2027, 12, 24), // 聖誕節（12/25 週六，提前一天）
            // 2028（元旦 1/1 是週六，NYSE 前一個週五照常開盤）
            LocalDate.of(2028, 1, 17),
            LocalDate.of(2028, 2, 21),
            LocalDate.of(2028, 4, 14),
            LocalDate.of(2028, 5, 29),
            LocalDate.of(2028, 6, 19),
            LocalDate.of(2028, 7, 4),
            LocalDate.of(2028, 9, 4),
            LocalDate.of(2028, 11, 23),
            LocalDate.of(2028, 12, 25));

    private TradingCalendar() {
    }

    public static boolean isTradingDay(LocalDate date) {
        DayOfWeek day = date.getDayOfWeek();
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY && !HOLIDAYS.contains(date);
    }

    /** date 之後（不含 date）的第一個交易日。 */
    public static LocalDate next(LocalDate date) {
        LocalDate next = date.plusDays(1);
        while (!isTradingDay(next)) {
            next = next.plusDays(1);
        }
        return next;
    }

    /** date 之前（不含 date）最近的一個交易日。 */
    public static LocalDate previous(LocalDate date) {
        LocalDate previous = date.minusDays(1);
        while (!isTradingDay(previous)) {
            previous = previous.minusDays(1);
        }
        return previous;
    }

    /** date 是交易日就是 date，否則順延到下一個交易日。 */
    public static LocalDate onOrAfter(LocalDate date) {
        return isTradingDay(date) ? date : next(date);
    }

    /** date 之後第 n 個交易日（n = 0 時就是 date）。 */
    public static LocalDate plusTradingDays(LocalDate date, int n) {
        LocalDate result = date;
        for (int i = 0; i < n; i++) {
            result = next(result);
        }
        return result;
    }

    /** 清單是否涵蓋這一年（{@link #FIRST_COVERED_YEAR}～{@link #LAST_COVERED_YEAR}）；不涵蓋時只排除週末。 */
    public static boolean covers(LocalDate date) {
        return date.getYear() >= FIRST_COVERED_YEAR && date.getYear() <= LAST_COVERED_YEAR;
    }
}
