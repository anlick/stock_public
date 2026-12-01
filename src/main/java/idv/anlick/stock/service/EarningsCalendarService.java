package idv.anlick.stock.service;

import idv.anlick.stock.api.FinnhubApi;
import idv.anlick.stock.model.EarningsEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 每天向 Finnhub 查詢關注清單未來一段時間的財報日並快取。
 * 免費方案每分鐘 60 次，與每 30 秒的報價刷新共用額度，所以逐檔查詢之間會稍微停頓。
 */
@Service
public class EarningsCalendarService {

    private static final Logger log = LoggerFactory.getLogger(EarningsCalendarService.class);

    /** 也查過去幾天的財報：便宜區判斷成因時要知道最近是否剛公布財報。 */
    public static final int RECENT_DAYS = 7;

    private final FinnhubApi finnhubApi;
    private final int lookaheadDays;
    private final Duration pauseBetweenCalls;
    private final Map<String, List<EarningsEvent>> eventsBySymbol = new ConcurrentHashMap<>();

    public EarningsCalendarService(
            FinnhubApi finnhubApi,
            @Value("${stock.briefing.earnings-lookahead-days:30}") int lookaheadDays,
            @Value("${stock.briefing.finnhub-pause:1s}") Duration pauseBetweenCalls) {
        this.finnhubApi = finnhubApi;
        this.lookaheadDays = lookaheadDays;
        this.pauseBetweenCalls = pauseBetweenCalls;
    }

    public int lookaheadDays() {
        return lookaheadDays;
    }

    /**
     * 重新查詢 today − {@link #RECENT_DAYS} ~ today + lookaheadDays 的財報；某檔查詢失敗時保留舊資料。
     * 回傳成功更新的檔數。
     */
    public int refresh(Collection<String> symbols, LocalDate today) {
        LocalDate from = today.minusDays(RECENT_DAYS);
        LocalDate to = today.plusDays(lookaheadDays);
        int updated = 0;
        boolean first = true;
        for (String symbol : symbols) {
            if (!first && !pause()) {
                break;
            }
            first = false;
            String key = symbol.toUpperCase(Locale.ROOT);
            Optional<List<EarningsEvent>> events = finnhubApi.getEarnings(key, from, to);
            if (events.isPresent()) {
                eventsBySymbol.put(key, List.copyOf(events.get()));
                updated++;
            }
        }
        eventsBySymbol.keySet().retainAll(symbols.stream()
                .map(symbol -> symbol.toUpperCase(Locale.ROOT)).toList());
        log.info("Earnings calendar refreshed: {}/{} symbols", updated, symbols.size());
        return updated;
    }

    /** from ~ from + lookaheadDays（含）之間的財報，依日期排序。 */
    public List<EarningsEvent> upcoming(LocalDate from) {
        return between(from, from.plusDays(lookaheadDays));
    }

    public List<EarningsEvent> between(LocalDate from, LocalDate to) {
        List<EarningsEvent> result = new ArrayList<>();
        eventsBySymbol.values().forEach(events -> events.stream()
                .filter(event -> !event.date().isBefore(from) && !event.date().isAfter(to))
                .forEach(result::add));
        result.sort(Comparator.comparing(EarningsEvent::date)
                .thenComparing(EarningsEvent::symbol));
        return result;
    }

    /**
     * 盤前 / 盤後摘要附註：當天與下一個平日的財報，例如「📅 今日財報：CRWD（盤後）」。
     */
    public List<String> sessionNotes(LocalDate sessionDate) {
        LocalDate next = nextWeekday(sessionDate);
        List<String> notes = new ArrayList<>();
        note("今日財報", between(sessionDate, sessionDate)).ifPresent(notes::add);
        note("下一交易日財報", between(next, next)).ifPresent(notes::add);
        return notes;
    }

    private static Optional<String> note(String title, List<EarningsEvent> events) {
        if (events.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of("📅 " + title + "：" + String.join("、", events.stream()
                .map(event -> event.symbol() + "（" + event.hourLabel() + "）")
                .toList()));
    }

    static LocalDate nextWeekday(LocalDate date) {
        LocalDate next = date.plusDays(1);
        while (next.getDayOfWeek() == DayOfWeek.SATURDAY || next.getDayOfWeek() == DayOfWeek.SUNDAY) {
            next = next.plusDays(1);
        }
        return next;
    }

    private boolean pause() {
        if (pauseBetweenCalls.isZero() || pauseBetweenCalls.isNegative()) {
            return true;
        }
        try {
            Thread.sleep(pauseBetweenCalls.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
