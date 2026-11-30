package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.ExtendedHoursAlertEvaluator;
import idv.anlick.stock.service.ExtendedHoursAlertEvaluator.AlertContext;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.SignalContextService;
import idv.anlick.stock.service.VolatilityService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 盤前（美東 04:00–09:30）與盤後（美東 16:00–20:00，提早收盤日會跟著提前）
 * 定時抓關注清單所有標的的延長時段價格，依 {@link ExtendedHoursAlertEvaluator}
 * 的規則透過 Telegram 通知。
 */
@Component
@ConditionalOnProperty(
        name = "stock.extended-alert.enabled",
        havingValue = "true",
        matchIfMissing = true)
public class ExtendedHoursAlertScheduler {

    private static final Logger log = LoggerFactory.getLogger(ExtendedHoursAlertScheduler.class);

    private static final LocalTime EARLIEST_PRE_MARKET = LocalTime.of(4, 0);
    private static final LocalTime LATEST_POST_MARKET = LocalTime.of(20, 0);

    private final Watchlist watchlist;
    private final YahooChartApi yahooChartApi;
    private final ExtendedHoursAlertEvaluator evaluator;
    private final VolatilityService volatilityService;
    private final EarningsCalendarService earningsCalendar;
    private final MuteList muteList;
    private final SignalContextService signalContext;
    private final TelegramApi telegramApi;
    private final SignalLog signalLog;
    private final ReportExporter reportExporter;
    private final Clock clock;

    /** 正常交易時段不需要輪詢，記住盤中結束時間，在那之前直接略過。 */
    private Instant skipUntil = Instant.MIN;

    public ExtendedHoursAlertScheduler(
            Watchlist watchlist,
            YahooChartApi yahooChartApi,
            ExtendedHoursAlertEvaluator evaluator,
            VolatilityService volatilityService,
            EarningsCalendarService earningsCalendar,
            MuteList muteList,
            SignalContextService signalContext,
            TelegramApi telegramApi,
            SignalLog signalLog,
            ReportExporter reportExporter,
            Clock clock) {
        this.watchlist = watchlist;
        this.yahooChartApi = yahooChartApi;
        this.evaluator = evaluator;
        this.volatilityService = volatilityService;
        this.earningsCalendar = earningsCalendar;
        this.muteList = muteList;
        this.signalContext = signalContext;
        this.telegramApi = telegramApi;
        this.signalLog = signalLog;
        this.reportExporter = reportExporter;
        this.clock = clock;
    }

    @Scheduled(
            fixedDelayString = "${stock.extended-alert.poll-delay-ms:60000}",
            initialDelayString = "${stock.extended-alert.initial-delay-ms:10000}")
    public void poll() {
        Instant now = clock.instant();
        if (now.isBefore(skipUntil) || !mayBeExtendedHours(now)) {
            return;
        }

        // 每輪重讀，改了 stock-symbols.txt 或 portfolio.xlsx 存檔後下一輪就生效
        Watchlist.Snapshot snapshot = watchlist.load();
        if (snapshot.symbols().isEmpty()) {
            return;
        }

        List<ExtendedHoursQuote> quotes = new ArrayList<>();
        for (String symbol : snapshot.symbols()) {
            yahooChartApi.getQuote(symbol, now).ifPresent(quotes::add);
        }
        if (quotes.isEmpty()) {
            log.warn("No extended-hours quotes fetched for {} symbols", snapshot.symbols().size());
            return;
        }

        if (quotes.stream().allMatch(quote -> quote.session() == MarketSession.REGULAR)) {
            skipUntil = quotes.get(0).sessionEnd();
            log.info("Regular session in progress; extended-hours polling paused until {}",
                    skipUntil);
            return;
        }

        ExtendedHoursQuote sample = quotes.stream()
                .filter(quote -> quote.session().isExtendedHours())
                .findFirst()
                .orElse(null);
        List<String> notes = sample == null
                ? List.of()
                : earningsCalendar.sessionNotes(sample.sessionDate());
        LocalDate today = now.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
        AlertContext context = new AlertContext(snapshot.targets(),
                volatilityService.atrPercentBySymbol(), notes,
                muteList.load(today).fullyMutedSymbols(),
                signalContext.daily(snapshot.targets().keySet(), today));

        ExtendedHoursAlertEvaluator.Evaluation evaluation = evaluator.evaluateWithSummary(quotes, context, now);
        List<String> messages = evaluation.messages();
        messages.forEach(telegramApi::sendMessage);
        evaluation.summary().ifPresent(summary ->
                reportExporter.exportSessionSummary(summary, watchlist.heldSymbols()));
        signalLog.record(evaluation.signals(), now);
        if (!messages.isEmpty()) {
            log.info("Sent {} extended-hours alert(s) for {} symbols",
                    messages.size(), quotes.size());
        }
    }

    /** 粗略的時鐘過濾：只在美東平日 04:00–20:00 之間才呼叫 Yahoo，精確時段由回應決定。 */
    static boolean mayBeExtendedHours(Instant now) {
        ZonedDateTime newYork = now.atZone(ExtendedHoursQuote.NEW_YORK);
        DayOfWeek day = newYork.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) {
            return false;
        }
        LocalTime time = newYork.toLocalTime();
        return !time.isBefore(EARLIEST_PRE_MARKET) && time.isBefore(LATEST_POST_MARKET);
    }
}
