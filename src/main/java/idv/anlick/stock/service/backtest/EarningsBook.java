package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.service.PaperAccount;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 回測用的歷史財報日：每一檔的財報清單，以及「哪些日曆季有財報資料」。
 *
 * <p>某一檔某一季查不到任何財報，就當作這一季沒有財報資料：在這一季裡，財報將至的略過、財報前出場、
 * 強度的財報扣分都不會發生（查詢日期所在的季沒有資料時，下列方法一律回傳 null）。
 */
public final class EarningsBook {

    /** 完全沒有財報資料（例如沒有 API key）。 */
    public static final EarningsBook EMPTY = new EarningsBook(Map.of());

    private final Map<String, List<EarningsEvent>> events = new HashMap<>();
    private final Map<String, Set<Integer>> coveredQuarters = new HashMap<>();

    /** @param events 大寫代號 → 財報（任何順序） */
    public EarningsBook(Map<String, List<EarningsEvent>> events) {
        events.forEach((symbol, list) -> {
            List<EarningsEvent> sorted = new ArrayList<>(list);
            sorted.sort(Comparator.comparing(EarningsEvent::date));
            this.events.put(symbol, List.copyOf(sorted));
            Set<Integer> quarters = new HashSet<>();
            sorted.forEach(event -> quarters.add(quarter(event.date())));
            coveredQuarters.put(symbol, quarters);
        });
    }

    /** 這一檔的全部財報，依日期排序。 */
    public List<EarningsEvent> events(String symbol) {
        return events.getOrDefault(symbol, List.of());
    }

    /** date 所在的日曆季有沒有這一檔的財報資料。 */
    public boolean covered(String symbol, LocalDate date) {
        return coveredQuarters.getOrDefault(symbol, Set.of()).contains(quarter(date));
    }

    /** 成交前檢查用：date 當天或之後最近的財報日；沒有，或 date 這一季沒有財報資料時為 null。 */
    public LocalDate nextOnOrAfter(String symbol, LocalDate date) {
        if (!covered(symbol, date)) {
            return null;
        }
        return events(symbol).stream()
                .map(EarningsEvent::date)
                .filter(day -> !day.isBefore(date))
                .findFirst()
                .orElse(null);
    }

    /** 財報前出場用：{@link PaperAccount#nextUnpublished}；date 這一季沒有財報資料時為 null。 */
    public EarningsEvent nextUnpublished(String symbol, LocalDate date) {
        return covered(symbol, date) ? PaperAccount.nextUnpublished(events(symbol), date) : null;
    }

    /** 強度用：date 當天到之後 days 天內最近的財報距離幾天；沒有，或 date 這一季沒有財報資料時為 null。 */
    public Long daysUntilWithin(String symbol, LocalDate date, int days) {
        if (!covered(symbol, date)) {
            return null;
        }
        return events(symbol).stream()
                .map(EarningsEvent::date)
                .filter(day -> !day.isBefore(date) && !day.isAfter(date.plusDays(days)))
                .findFirst()
                .map(day -> ChronoUnit.DAYS.between(date, day))
                .orElse(null);
    }

    /**
     * [from, to] 涵蓋的日曆季中沒有財報資料的期間，相鄰的季合併，例如
     * 「AAA：2022-01-01～2022-09-30 無財報資料」。
     */
    public List<String> gaps(String symbol, LocalDate from, LocalDate to) {
        List<String> lines = new ArrayList<>();
        Set<Integer> covered = coveredQuarters.getOrDefault(symbol, Set.of());
        Integer runStart = null;
        int last = quarter(to);
        for (int q = quarter(from); q <= last + 1; q++) {
            boolean missing = q <= last && !covered.contains(q);
            if (missing && runStart == null) {
                runStart = q;
            } else if (!missing && runStart != null) {
                lines.add(symbol + "：" + quarterStart(runStart) + "～" + quarterStart(q).minusDays(1) + " 無財報資料");
                runStart = null;
            }
        }
        return lines;
    }

    static int quarter(LocalDate date) {
        return date.getYear() * 4 + (date.getMonthValue() - 1) / 3;
    }

    static LocalDate quarterStart(int quarter) {
        return LocalDate.of(Math.floorDiv(quarter, 4), Math.floorMod(quarter, 4) * 3 + 1, 1);
    }
}
