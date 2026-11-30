package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.CloseSignal;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.service.CloseSignalDetector;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.TradeSignal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 日線收盤警示：預設美東平日 16:30（收盤後 30 分鐘，日 K 已定案）檢查關注清單，
 * 若有股票收盤突破 / 跌破前 20 日高低點，或穿過 20 日、50 日均線，就推送一則彙整訊息。
 * 適合持有 1～4 週的操作；休市日 Yahoo 沒有當日日 K，會自動略過。
 */
@Component
@ConditionalOnProperty(
        name = "stock.close-alert.enabled",
        havingValue = "true",
        matchIfMissing = true)
public class DailyCloseAlertScheduler {

    private static final Logger log = LoggerFactory.getLogger(DailyCloseAlertScheduler.class);

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM/dd");
    private static final String[] WEEKDAYS = {"一", "二", "三", "四", "五", "六", "日"};

    private final Watchlist watchlist;
    private final YahooChartApi yahooChartApi;
    private final EarningsCalendarService earningsCalendar;
    private final MuteList muteList;
    private final TelegramApi telegramApi;
    private final SignalLog signalLog;
    private final Clock clock;
    private final int breakoutDays;
    private final List<Integer> maPeriods;

    public DailyCloseAlertScheduler(
            Watchlist watchlist,
            YahooChartApi yahooChartApi,
            EarningsCalendarService earningsCalendar,
            MuteList muteList,
            TelegramApi telegramApi,
            SignalLog signalLog,
            Clock clock,
            @Value("${stock.close-alert.breakout-days:20}") int breakoutDays,
            @Value("${stock.close-alert.ma-periods:20,50}") List<Integer> maPeriods) {
        this.watchlist = watchlist;
        this.yahooChartApi = yahooChartApi;
        this.earningsCalendar = earningsCalendar;
        this.muteList = muteList;
        this.telegramApi = telegramApi;
        this.signalLog = signalLog;
        this.clock = clock;
        this.breakoutDays = breakoutDays;
        this.maPeriods = maPeriods.stream().filter(Objects::nonNull).distinct().sorted().toList();
    }

    @Scheduled(
            cron = "${stock.close-alert.cron:0 30 16 * * MON-FRI}",
            zone = "${stock.close-alert.zone:America/New_York}")
    public void checkClose() {
        Instant now = clock.instant();
        LocalDate today = now.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
        Set<String> symbols = watchlist.load().symbols();
        MuteList.Rules mutes = muteList.load(today);

        Map<String, Long> earningsInDays = new HashMap<>();
        for (EarningsEvent event : earningsCalendar.between(today,
                today.plusDays(SignalStrength.BUY_EARNINGS_DAYS))) {
            earningsInDays.putIfAbsent(event.symbol().toUpperCase(Locale.ROOT),
                    ChronoUnit.DAYS.between(today, event.date()));
        }

        List<Scored> signals = new ArrayList<>();
        int withTodayBar = 0;
        for (String symbol : symbols) {
            List<DailyBar> bars = yahooChartApi.getDailyBars(symbol, now, true);
            if (!bars.isEmpty() && bars.get(bars.size() - 1).date().equals(today)) {
                withTodayBar++;
            }
            if (mutes.mutesAll(symbol)) {
                continue;
            }
            List<CloseSignal> detected = CloseSignalDetector.detect(symbol, bars, today, breakoutDays, maPeriods);
            if (detected.isEmpty()) {
                continue;
            }
            SignalStrength.Inputs inputs = CloseSignalDetector.strengthInputs(symbol, bars,
                    earningsInDays.get(symbol.toUpperCase(Locale.ROOT)));
            detected.forEach(signal -> signals.add(
                    new Scored(signal, CloseSignalDetector.strength(signal, inputs))));
        }

        if (withTodayBar == 0) {
            log.info("No daily bar for {} (market holiday or data not ready); close check skipped", today);
            return;
        }
        if (signals.isEmpty()) {
            log.info("Close check for {}: no signals across {} symbols", today, withTodayBar);
            return;
        }
        telegramApi.sendMessage(buildMessage(today, signals, earningsCalendar.sessionNotes(today)));
        signalLog.record(signals.stream()
                .map(scored -> new TradeSignal(scored.signal().symbol(), scored.strength(),
                        TradeSignal.CLOSE, "收盤", scored.signal().close()))
                .toList(), now);
        log.info("Close check for {}: {} signal(s) sent", today, signals.size());
    }

    /** 收盤訊號與它的買進 / 賣出強度。 */
    record Scored(CloseSignal signal, SignalStrength.Result strength) {
    }

    /**
     * 分成「買進訊號」「賣出訊號」兩段，各段依強度由強到弱、再依代號排序：
     * <pre>
     * 🟢 買進訊號
     * ・AMD ★★★ 強｜⬆ 突破 20 日高點
     * 　580.00（+3.50%）｜前高 571.14
     * 　依據：基礎 2、趨勢向上 +1、量 1.8 倍 +1
     * </pre>
     */
    static String buildMessage(LocalDate today, List<Scored> signals, List<String> notes) {
        String newline = System.lineSeparator();
        StringBuilder text = new StringBuilder("🔔 收盤訊號｜")
                .append(DATE.format(today))
                .append("（").append(WEEKDAYS[today.getDayOfWeek().getValue() - 1]).append("）");

        for (SignalStrength.Side side : SignalStrength.Side.values()) {
            List<Scored> ofSide = signals.stream()
                    .filter(scored -> scored.strength().side() == side)
                    .sorted(Comparator.comparingInt((Scored scored) -> scored.strength().level()).reversed()
                            .thenComparing(scored -> scored.signal().symbol())
                            .thenComparing(scored -> scored.signal().type())
                            .thenComparingInt(scored -> scored.signal().period()))
                    .toList();
            if (ofSide.isEmpty()) {
                continue;
            }
            text.append(newline).append(newline)
                    .append(side.title());
            for (Scored scored : ofSide) {
                CloseSignal signal = scored.signal();
                CloseSignal.Type type = signal.type();
                SignalStrength.Result strength = scored.strength();
                text.append(newline).append(String.format("・%s %s %s｜%s %s",
                                signal.symbol(), strength.stars(), strength.levelLabel(),
                                type.icon(), type.title(signal.period())))
                        .append(newline).append(String.format("　%s（%s）｜%s %s",
                                price(signal.close()),
                                percent(signal.changeRatio()),
                                type.levelLabel(signal.period()),
                                price(signal.level())))
                        .append(newline).append("　依據：").append(strength.shortReasons());
            }
        }
        if (!notes.isEmpty()) {
            text.append(newline);
            notes.forEach(note -> text.append(newline).append(note));
        }
        return text.toString();
    }

    private static String price(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String percent(BigDecimal ratio) {
        return String.format("%+.2f%%", ratio.movePointRight(2));
    }
}
