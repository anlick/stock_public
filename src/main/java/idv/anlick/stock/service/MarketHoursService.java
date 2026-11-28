package idv.anlick.stock.service;

import idv.anlick.stock.model.ExtendedHoursQuote;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;

/**
 * 判斷現在是不是美股正常交易時段。
 * <p>
 * 優先使用 Yahoo 回傳的當日交易時段（由 {@code YahooChartApi} 每次抓價時記錄），
 * 因此提早收盤日與休市日都會正確判斷；今天還沒拿到 Yahoo 的資料時，
 * 退回以時鐘判斷：美東平日 09:30–16:00。
 */
@Service
public class MarketHoursService {

    private static final LocalTime OPEN = LocalTime.of(9, 30);
    private static final LocalTime CLOSE = LocalTime.of(16, 0);

    private volatile KnownWindow known;

    /**
     * @param observedAt 取得這份時段資料的時間；用來確認資料是不是「今天」拿到的
     */
    public void recordRegularWindow(Instant start, Instant end, Instant observedAt) {
        if (start == null || end == null || observedAt == null || !end.isAfter(start)) {
            return;
        }
        known = new KnownWindow(dateOf(observedAt), start, end);
    }

    public boolean isRegularSession(Instant now) {
        LocalDate today = dateOf(now);
        KnownWindow window = known;
        if (window != null && window.observedOn().equals(today)) {
            // 今天拿到的時段若不是今天的（例如回傳前一個交易日），代表今天休市
            return dateOf(window.start()).equals(today)
                    && !now.isBefore(window.start())
                    && now.isBefore(window.end());
        }
        return byClock(now);
    }

    static boolean byClock(Instant now) {
        ZonedDateTime newYork = now.atZone(ExtendedHoursQuote.NEW_YORK);
        DayOfWeek day = newYork.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) {
            return false;
        }
        LocalTime time = newYork.toLocalTime();
        return !time.isBefore(OPEN) && time.isBefore(CLOSE);
    }

    private static LocalDate dateOf(Instant instant) {
        return instant.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
    }

    private record KnownWindow(LocalDate observedOn, Instant start, Instant end) {
    }
}
