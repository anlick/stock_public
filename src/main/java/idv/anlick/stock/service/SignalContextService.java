package idv.anlick.stock.service;

import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.VolatilityStats;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** 從日 K 快取與財報行事曆整理出判斷訊號強度用的每日資料。 */
@Component
public class SignalContextService {

    private final VolatilityService volatilityService;
    private final EarningsCalendarService earningsCalendar;

    public SignalContextService(VolatilityService volatilityService,
                                EarningsCalendarService earningsCalendar) {
        this.volatilityService = volatilityService;
        this.earningsCalendar = earningsCalendar;
    }

    /** 大寫代號 → 每日資料；沒有日 K 的代號仍會帶財報資訊。 */
    public Map<String, SignalStrength.Daily> daily(Collection<String> symbols, LocalDate today) {
        Map<String, Long> earningsInDays = new HashMap<>();
        for (EarningsEvent event : earningsCalendar.between(today,
                today.plusDays(SignalStrength.BUY_EARNINGS_DAYS))) {
            earningsInDays.putIfAbsent(event.symbol().toUpperCase(Locale.ROOT),
                    ChronoUnit.DAYS.between(today, event.date()));
        }
        Map<String, SignalStrength.Daily> result = new HashMap<>();
        for (String symbol : symbols) {
            String key = symbol.strip().toUpperCase(Locale.ROOT);
            result.put(key, new SignalStrength.Daily(
                    volatilityService.get(key).map(VolatilityStats::atr).orElse(null),
                    volatilityService.movingAverage(key, 20).orElse(null),
                    volatilityService.movingAverage(key, 50).orElse(null),
                    earningsInDays.get(key)));
        }
        return result;
    }
}
