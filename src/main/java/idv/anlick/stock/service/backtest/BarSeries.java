package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.DailyBar;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 一檔股票的全部日 K（舊到新，日期不重複），可以依日期快速取「當天」「到某天為止的一年視窗」。
 */
public final class BarSeries {

    private final String symbol;
    private final List<DailyBar> bars;
    private final LocalDate[] dates;

    /** bars 會依日期排序；同一天有好幾根時留最後一根。 */
    public BarSeries(String symbol, List<DailyBar> bars) {
        this.symbol = symbol;
        Map<LocalDate, DailyBar> byDate = new TreeMap<>();
        for (DailyBar bar : bars) {
            byDate.put(bar.date(), bar);
        }
        this.bars = List.copyOf(new ArrayList<>(byDate.values()));
        this.dates = this.bars.stream().map(DailyBar::date).toArray(LocalDate[]::new);
    }

    public String symbol() {
        return symbol;
    }

    public List<DailyBar> bars() {
        return bars;
    }

    public boolean isEmpty() {
        return bars.isEmpty();
    }

    /** 第一根的日期；沒有資料時為 null。 */
    public LocalDate first() {
        return bars.isEmpty() ? null : dates[0];
    }

    /** 最後一根的日期；沒有資料時為 null。 */
    public LocalDate last() {
        return bars.isEmpty() ? null : dates[dates.length - 1];
    }

    /** date 當天的日 K；沒有時為 null。 */
    public DailyBar on(LocalDate date) {
        int index = Arrays.binarySearch(dates, date);
        return index >= 0 ? bars.get(index) : null;
    }

    /** 日期 ≤ date 的最後一根；沒有時為 null。 */
    public DailyBar lastOnOrBefore(LocalDate date) {
        int count = countOnOrBefore(date);
        return count == 0 ? null : bars.get(count - 1);
    }

    /** 日期在 [from, to] 之間的第一根；沒有時為 null。 */
    public DailyBar firstBetween(LocalDate from, LocalDate to) {
        int index = countOnOrBefore(from.minusDays(1));
        return index < bars.size() && !dates[index].isAfter(to) ? bars.get(index) : null;
    }

    /** 日期 ≤ date 的根數。 */
    public int countOnOrBefore(LocalDate date) {
        int index = Arrays.binarySearch(dates, date);
        return index >= 0 ? index + 1 : -index - 1;
    }

    /** 第 D 天收盤判斷用的視窗：日期在 (D − 1 年, D] 之間的日 K。 */
    public List<DailyBar> window(LocalDate date) {
        return bars.subList(countOnOrBefore(date.minusYears(1)), countOnOrBefore(date));
    }

    /** 第 D 天盤中判斷用的視窗：日期在 (D − 1 年, D) 之間的日 K（不含 D）。 */
    public List<DailyBar> windowBefore(LocalDate date) {
        return bars.subList(countOnOrBefore(date.minusYears(1)), countOnOrBefore(date.minusDays(1)));
    }

    /** 日期在 [from, to] 之間的日期，依日期排序。 */
    public List<LocalDate> datesBetween(LocalDate from, LocalDate to) {
        return Arrays.asList(dates).subList(countOnOrBefore(from.minusDays(1)), countOnOrBefore(to));
    }
}
