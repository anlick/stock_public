package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MacroEvent;
import idv.anlick.stock.model.VolatilityStats;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.MacroEventLoader;
import idv.anlick.stock.service.VolatilityService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 每日簡報：預設美東平日 03:45（盤前開始前 15 分鐘）更新 ATR 與財報日，並推送一則
 * 「未來財報、總經事件、每檔波動度」的 Telegram 訊息。
 * 程式啟動後也會先在背景更新一次資料（不推送），讓盤前盤後警示馬上能用 ATR 門檻。
 */
@Component
@ConditionalOnProperty(
        name = "stock.briefing.enabled",
        havingValue = "true",
        matchIfMissing = true)
public class DailyBriefingScheduler {

    private static final Logger log = LoggerFactory.getLogger(DailyBriefingScheduler.class);

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM/dd");
    private static final String[] WEEKDAYS = {"一", "二", "三", "四", "五", "六", "日"};
    private static final int URGENT_DAYS = 1;
    private static final int WARNING_DAYS = 3;

    private final Watchlist watchlist;
    private final VolatilityService volatilityService;
    private final EarningsCalendarService earningsCalendar;
    private final MacroEventLoader macroEventLoader;
    private final TelegramApi telegramApi;
    private final Clock clock;
    private final String thresholdNote;

    public DailyBriefingScheduler(
            Watchlist watchlist,
            VolatilityService volatilityService,
            EarningsCalendarService earningsCalendar,
            MacroEventLoader macroEventLoader,
            TelegramApi telegramApi,
            Clock clock,
            @Value("${stock.extended-alert.threshold-mode:atr}") String thresholdMode,
            @Value("${stock.extended-alert.atr-multipliers:1.0,2.0}") String atrMultipliers) {
        this.watchlist = watchlist;
        this.volatilityService = volatilityService;
        this.earningsCalendar = earningsCalendar;
        this.macroEventLoader = macroEventLoader;
        this.telegramApi = telegramApi;
        this.clock = clock;
        this.thresholdNote = "atr".equalsIgnoreCase(thresholdMode.strip())
                ? "盤前盤後警示門檻 = ATR% × " + atrMultipliers.replace(",", " / ")
                : null;
    }

    @Async
    @EventListener(ApplicationReadyEvent.class)
    public void refreshOnStartup() {
        refreshData();
    }

    @Scheduled(
            cron = "${stock.briefing.cron:0 45 3 * * MON-FRI}",
            zone = "${stock.briefing.zone:America/New_York}")
    public void sendBriefing() {
        Set<String> symbols = refreshData();
        if (symbols.isEmpty()) {
            return;
        }
        LocalDate today = today();
        LocalDate until = today.plusDays(earningsCalendar.lookaheadDays());
        List<VolatilityStats> stats = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String symbol : symbols) {
            Optional<VolatilityStats> value = volatilityService.get(symbol);
            if (value.isPresent()) {
                stats.add(value.get());
            } else {
                missing.add(symbol);
            }
        }
        String message = buildBriefing(today, earningsCalendar.lookaheadDays(),
                earningsCalendar.upcoming(today), macroEventLoader.between(today, until),
                stats, missing, thresholdNote);
        telegramApi.sendMessage(message);
        log.info("Daily briefing sent for {} symbols", symbols.size());
    }

    private synchronized Set<String> refreshData() {
        Set<String> symbols = watchlist.load().symbols();
        if (symbols.isEmpty()) {
            log.warn("Watchlist is empty; skipping volatility and earnings refresh");
            return symbols;
        }
        Instant now = clock.instant();
        volatilityService.refresh(symbols, now);
        earningsCalendar.refresh(symbols, today());
        return symbols;
    }

    private LocalDate today() {
        return clock.instant().atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
    }

    static String buildBriefing(LocalDate today,
                                int lookaheadDays,
                                List<EarningsEvent> earnings,
                                List<MacroEvent> macroEvents,
                                List<VolatilityStats> stats,
                                List<String> missingStats,
                                String thresholdNote) {
        String newline = System.lineSeparator();
        StringBuilder text = new StringBuilder("📋 每日簡報｜").append(day(today));

        text.append(newline).append(newline);
        if (earnings.isEmpty()) {
            text.append("📅 未來 ").append(lookaheadDays).append(" 天關注清單沒有財報");
        } else {
            text.append("📅 未來 ").append(lookaheadDays).append(" 天財報");
            for (EarningsEvent event : earnings) {
                long days = ChronoUnit.DAYS.between(today, event.date());
                text.append(newline)
                        .append(marker(days)).append(' ')
                        .append(event.symbol()).append(' ')
                        .append(day(event.date())).append(' ')
                        .append(event.hourLabel()).append("｜")
                        .append(countdown(days));
            }
        }

        if (!macroEvents.isEmpty()) {
            text.append(newline).append(newline).append("🏛 總經事件");
            for (MacroEvent event : macroEvents) {
                long days = ChronoUnit.DAYS.between(today, event.date());
                text.append(newline)
                        .append(marker(days)).append(' ')
                        .append(day(event.date())).append(' ')
                        .append(event.description()).append("｜")
                        .append(countdown(days));
            }
        }

        if (!stats.isEmpty() || !missingStats.isEmpty()) {
            text.append(newline).append(newline).append("📊 波動度｜14 日 ATR%｜10 日高 / 低");
            stats.stream()
                    .sorted(Comparator.comparing(VolatilityStats::atrPercent).reversed()
                            .thenComparing(VolatilityStats::symbol))
                    .forEach(value -> text.append(newline).append(String.format("%-5s %6s｜%s / %s",
                            value.symbol(),
                            percent(value.atrPercent()),
                            price(value.high10()),
                            price(value.low10()))));
            if (!missingStats.isEmpty()) {
                text.append(newline).append("無資料：")
                        .append(String.join(", ", missingStats.stream().sorted().toList()));
            }
            if (thresholdNote != null) {
                text.append(newline).append(thresholdNote);
            }
        }
        return text.toString();
    }

    private static String marker(long days) {
        if (days <= URGENT_DAYS) {
            return "🔴";
        }
        return days <= WARNING_DAYS ? "⚠️" : "・";
    }

    private static String countdown(long days) {
        if (days == 0) {
            return "今天";
        }
        return days == 1 ? "明天" : days + " 天後";
    }

    private static String day(LocalDate date) {
        return DATE.format(date) + "（" + WEEKDAYS[date.getDayOfWeek().getValue() - 1] + "）";
    }

    private static String percent(BigDecimal ratio) {
        return ratio.movePointRight(2).setScale(2, RoundingMode.HALF_UP).toPlainString() + "%";
    }

    private static String price(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }
}
