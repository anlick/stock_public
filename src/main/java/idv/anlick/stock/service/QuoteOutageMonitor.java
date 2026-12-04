package idv.anlick.stock.service;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.model.ExtendedHoursQuote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;

/**
 * 報價中斷通知：全部代號都抓不到報價時推播一則，恢復時再推播一則（TRADING_GUIDE.md §1）。
 *
 * <p>由 {@code YahooChartApi}、{@code FinnhubApi} 在每次 HTTP 請求結束時回報，這裡只看結果，不會自己抓報價。
 * 兩個來源各算各的；狀態只放記憶體，重啟後重新計算。可以同時被多個排程執行緒呼叫，而且不會丟例外給呼叫端。
 */
@Service
public class QuoteOutageMonitor {

    /** 報價來源。 */
    public enum Source {
        YAHOO("Yahoo",
                "全部代號都抓不到報價，這些提醒目前沒有檢查：",
                "・持股賣點（停損、停利、跌破 20 日低點）、觀察買點、持股財報提醒",
                "・盤前盤後警示、盤前盤後買入 / 賣出告警、時段摘要",
                "・🧪 模擬交易的成交與出場",
                "停損停利請自己看券商報價，恢復時會再通知"),
        FINNHUB("Finnhub",
                "全部代號都抓不到現價，這些提醒目前沒有檢查：",
                "・盤中買入 / 賣出告警（portfolio.xlsx）",
                PRICES_LINE,
                "你設的價位請自己看券商報價，恢復時會再通知");

        private final String label;
        private final String[] impact;

        Source(String label, String... impact) {
            this.label = label;
            this.impact = impact;
        }
    }

    /** Finnhub 影響清單裡現價那一行的位置（依 stock.portfolio-now.csv-export-enabled 換文字）。 */
    private static final String PRICES_LINE = "\0prices";
    private static final String PRICES_WITH_CSV = "・帳本網頁與 portfolio-now-prices.csv 的現價也不會更新";
    private static final String PRICES_WITHOUT_CSV = "・帳本網頁的現價也不會更新";

    private static final Logger log = LoggerFactory.getLogger(QuoteOutageMonitor.class);

    /** 至少失敗幾輪才通知。 */
    private static final int MIN_ROUNDS = 5;
    /** 距離這一輪的開始多久，下一次失敗就算下一輪。 */
    private static final Duration ROUND = Duration.ofSeconds(60);
    /** 還沒恢復時，隔多久再提醒。 */
    private static final Duration REMIND_AFTER = Duration.ofMinutes(60);
    /** 相鄰兩次請求結束的時間超過這麼久就是停頓（電腦睡眠、收盤、休市）。 */
    private static final Duration MAX_IDLE = Duration.ofMinutes(3);

    /** Yahoo 的監控時段（美東）：盤前開始～盤後結束。 */
    private static final LocalTime YAHOO_START = LocalTime.of(4, 0);
    private static final LocalTime YAHOO_END = LocalTime.of(20, 0);

    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM/dd HH:mm");
    private static final String IDLE_NOTE = "，不含電腦睡眠或沒有檢查的時間";

    private final Clock clock;
    private final MarketHoursService marketHours;
    private final TelegramApi telegramApi;
    private final boolean enabled;
    private final boolean csvExportEnabled;
    private final Map<Source, State> states = new EnumMap<>(Source.class);

    /** 現價照樣寫 portfolio-now-prices.csv（csv-export-enabled=true）。 */
    public QuoteOutageMonitor(
            Clock clock,
            MarketHoursService marketHours,
            TelegramApi telegramApi,
            boolean enabled,
            int yahooMinutes,
            int finnhubMinutes) {
        this(clock, marketHours, telegramApi, enabled, yahooMinutes, finnhubMinutes, true);
    }

    /**
     * @param yahooMinutes     Yahoo 連續失敗幾分鐘才通知；小於 1 當作 1
     * @param finnhubMinutes   Finnhub，同上
     * @param csvExportEnabled 現價排程是否還寫 portfolio-now-prices.csv（決定 Finnhub 訊息裡現價那一行）
     */
    @Autowired
    public QuoteOutageMonitor(
            Clock clock,
            MarketHoursService marketHours,
            TelegramApi telegramApi,
            @Value("${stock.quote-outage.enabled:true}") boolean enabled,
            @Value("${stock.quote-outage.yahoo-minutes:5}") int yahooMinutes,
            @Value("${stock.quote-outage.finnhub-minutes:10}") int finnhubMinutes,
            @Value("${stock.portfolio-now.csv-export-enabled:true}") boolean csvExportEnabled) {
        this.clock = clock;
        this.marketHours = marketHours;
        this.telegramApi = telegramApi;
        this.enabled = enabled;
        this.csvExportEnabled = csvExportEnabled;
        states.put(Source.YAHOO, new State(yahooMinutes));
        states.put(Source.FINNHUB, new State(finnhubMinutes));
    }

    /** 一次請求結束了，不管成功失敗，也不管是不是報價（日 K、財報也算）；只用來判斷停頓。 */
    public void requestEnded(Source source) {
        update(source, (state, now) -> {
            if (isMonitored(source, now)) {
                state.touch(now);
            }
        });
    }

    /** 抓報價的結果。快取命中、執行緒被中斷時不要呼叫。 */
    public void quoteResult(Source source, boolean success) {
        update(source, (state, now) -> {
            if (success) {
                onSuccess(source, state, now);
            } else {
                onFailure(source, state, now);
            }
        });
    }

    private interface Change {
        void apply(State state, Instant now);
    }

    private void update(Source source, Change change) {
        if (!enabled) {
            return;
        }
        try {
            State state = states.get(source);
            // 時間在鎖裡面取，多個執行緒同時回報時才不會前後顛倒；訊息也在鎖裡面送，中斷與恢復的順序才固定
            // （sendMessage 只是進佇列，不會等待送出）
            synchronized (state) {
                change.apply(state, clock.instant());
            }
        } catch (Throwable e) {
            // 監控出錯不能影響報價；不附例外物件，避免例外訊息帶出機密
            log.warn("報價中斷監控發生錯誤（{}），不影響報價：{}", source, e.getClass().getName());
        }
    }

    private void onSuccess(Source source, State state, Instant now) {
        boolean outage = state.outageStart != null;
        // 恢復的那次成功不管在不在監控時段內，都算最後一次請求
        if (outage || isMonitored(source, now)) {
            state.touch(now);
        }
        Instant start = state.outageStart;
        Duration idle = state.idle;
        state.reset();
        if (outage) {
            telegramApi.sendMessage(recoveryMessage(source, start, now, idle));
        }
    }

    private void onFailure(Source source, State state, Instant now) {
        if (!isMonitored(source, now)) {
            return;
        }
        state.touch(now);
        state.addFailure(now);
        if (!state.reachedThreshold(now)) {
            return;
        }
        boolean first = state.outageStart == null;
        if (!first && Duration.between(state.lastNotice, now).compareTo(REMIND_AFTER) < 0) {
            return;
        }
        if (first) {
            state.outageStart = state.runStart;
        }
        // 先記下已經通知，送出時出錯才不會每次失敗都再送一次
        state.lastNotice = now;
        telegramApi.sendMessage(outageMessage(source, first, state.outageStart, now, state.idle, csvExportEnabled));
    }

    private boolean isMonitored(Source source, Instant now) {
        ZonedDateTime newYork = now.atZone(ExtendedHoursQuote.NEW_YORK);
        if (!TradingCalendar.isTradingDay(newYork.toLocalDate())) {
            return false;
        }
        LocalTime time = newYork.toLocalTime();
        return switch (source) {
            case YAHOO -> !time.isBefore(YAHOO_START) && time.isBefore(YAHOO_END);
            case FINNHUB -> marketHours.isRegularSession(now);
        };
    }

    private static String outageMessage(Source source, boolean first, Instant start, Instant now, Duration idle,
                                        boolean csvExportEnabled) {
        String newline = System.lineSeparator();
        String prices = csvExportEnabled ? PRICES_WITH_CSV : PRICES_WITHOUT_CSV;
        return (first ? "⚠️ 報價中斷｜" : "⚠️ 報價仍中斷｜") + source.label + newline
                + "開始：" + time(start) + "（已 " + length(start, now, idle) + "）" + newline
                + String.join(newline, Arrays.stream(source.impact)
                .map(line -> PRICES_LINE.equals(line) ? prices : line).toList());
    }

    private static String recoveryMessage(Source source, Instant start, Instant now, Duration idle) {
        return String.join(System.lineSeparator(),
                "✅ 報價恢復｜" + source.label,
                "開始：" + time(start),
                "恢復：" + time(now),
                "長度：" + length(start, now, idle),
                "中斷期間的訊號沒有檢查，碰到又彈回的價位不會補發，請自己看這段期間的價格");
    }

    private static String time(Instant instant) {
        return "美東 " + TIME.format(instant.atZone(ExtendedHoursQuote.NEW_YORK))
                + "／台北 " + TIME.format(instant.atZone(TAIPEI));
    }

    /** 中斷長度：現在 − 開始 − 停頓，捨去到分鐘。 */
    private static String length(Instant start, Instant now, Duration idle) {
        // 系統時鐘往回調時不顯示負數
        long minutes = Math.max(0, Duration.between(start, now).minus(idle).toMinutes());
        return (minutes < 60 ? minutes + " 分鐘" : minutes / 60 + " 小時 " + minutes % 60 + " 分鐘")
                + (idle.isZero() ? "" : IDLE_NOTE);
    }

    /** 一個來源的狀態；由自己的鎖保護。 */
    private static final class State {
        private final Duration threshold;

        /** 監控時段內最後一次請求結束的時間；還沒有時為 null。 */
        private Instant lastRequestEnd;
        /** 上一次報價結果之後有停頓。 */
        private boolean idleSinceResult;

        /** 目前這段連續失敗的第一次失敗；沒有連續失敗時為 null。 */
        private Instant runStart;
        private Instant roundStart;
        private int rounds;

        /** 已經通知過的中斷的開始時間；沒有通知過時為 null。 */
        private Instant outageStart;
        private Instant lastNotice;
        /** 已經通知過的中斷期間，所有停頓的時間。 */
        private Duration idle = Duration.ZERO;

        State(int minutes) {
            threshold = Duration.ofMinutes(Math.max(1, minutes));
        }

        void touch(Instant now) {
            if (lastRequestEnd != null) {
                Duration gap = Duration.between(lastRequestEnd, now);
                if (gap.compareTo(MAX_IDLE) > 0) {
                    idleSinceResult = true;
                    if (outageStart != null) {
                        idle = idle.plus(gap);
                    }
                }
            }
            lastRequestEnd = now;
        }

        void addFailure(Instant now) {
            if (runStart == null || idleSinceResult) {
                runStart = now;
                roundStart = now;
                rounds = 1;
            } else if (Duration.between(roundStart, now).compareTo(ROUND) >= 0) {
                roundStart = now;
                rounds++;
            }
            idleSinceResult = false;
        }

        boolean reachedThreshold(Instant now) {
            return rounds >= MIN_ROUNDS && Duration.between(runStart, now).compareTo(threshold) >= 0;
        }

        /** 有一檔成功：連續失敗與中斷都結束。 */
        void reset() {
            idleSinceResult = false;
            runStart = null;
            roundStart = null;
            rounds = 0;
            outageStart = null;
            lastNotice = null;
            idle = Duration.ZERO;
        }
    }
}
