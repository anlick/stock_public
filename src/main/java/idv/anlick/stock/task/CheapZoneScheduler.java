package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.service.CheapZone;
import idv.anlick.stock.service.CheapZoneCause;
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
 * 便宜區推播：預設美東平日 16:31（收盤訊號之後）檢查 stock-symbols.txt 與帳本股票清單、持股的標的
 * （依讀取來源 {@code stock.ledger.read-from}，{@link Watchlist}），
 * 今天「新進入」便宜區的股票彙整成一則 🟢 買進訊號（有聲通知），並寫進訊號紀錄。
 * 判斷規則見 {@link CheapZone}；休市日 Yahoo 沒有當日日 K，會自動略過。
 * 同一檔同一天收盤也出現賣出訊號（用收盤訊號的 breakout-days、ma-periods 判斷）時，買進強度扣 1 分。
 */
@Component
@ConditionalOnProperty(
        name = "stock.cheap-zone.enabled",
        havingValue = "true",
        matchIfMissing = true)
public class CheapZoneScheduler {

    private static final Logger log = LoggerFactory.getLogger(CheapZoneScheduler.class);

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM/dd");
    private static final String[] WEEKDAYS = {"一", "二", "三", "四", "五", "六", "日"};

    private final Watchlist watchlist;
    private final YahooChartApi yahooChartApi;
    private final EarningsCalendarService earningsCalendar;
    private final MuteList muteList;
    private final TelegramApi telegramApi;
    private final SignalLog signalLog;
    private final CheapZone.Rules rules;
    private final CheapZoneCause cheapZoneCause;
    private final Clock clock;
    private final int breakoutDays;
    private final List<Integer> maPeriods;

    public CheapZoneScheduler(
            Watchlist watchlist,
            YahooChartApi yahooChartApi,
            EarningsCalendarService earningsCalendar,
            MuteList muteList,
            TelegramApi telegramApi,
            SignalLog signalLog,
            CheapZone.Rules rules,
            CheapZoneCause cheapZoneCause,
            Clock clock,
            @Value("${stock.close-alert.breakout-days:20}") int breakoutDays,
            @Value("${stock.close-alert.ma-periods:20,50}") List<Integer> maPeriods) {
        this.watchlist = watchlist;
        this.yahooChartApi = yahooChartApi;
        this.earningsCalendar = earningsCalendar;
        this.muteList = muteList;
        this.telegramApi = telegramApi;
        this.signalLog = signalLog;
        this.rules = rules;
        this.cheapZoneCause = cheapZoneCause;
        this.clock = clock;
        this.breakoutDays = breakoutDays;
        this.maPeriods = maPeriods.stream().filter(Objects::nonNull).distinct().sorted().toList();
    }

    @Scheduled(
            cron = "${stock.cheap-zone.cron:0 31 16 * * MON-FRI}",
            zone = "${stock.cheap-zone.zone:America/New_York}")
    public void checkClose() {
        Instant now = clock.instant();
        LocalDate today = now.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
        Set<String> symbols = watchlist.coreSymbols();
        MuteList.Rules mutes = muteList.load(today);

        Map<String, Long> earningsInDays = new HashMap<>();
        for (EarningsEvent event : earningsCalendar.between(today,
                today.plusDays(SignalStrength.BUY_EARNINGS_DAYS))) {
            earningsInDays.putIfAbsent(event.symbol().toUpperCase(Locale.ROOT),
                    ChronoUnit.DAYS.between(today, event.date()));
        }

        List<Entry> entries = new ArrayList<>();
        Map<String, List<DailyBar>> barsBySymbol = new HashMap<>();
        int withTodayBar = 0;
        for (String symbol : symbols) {
            List<DailyBar> bars = yahooChartApi.getDailyBars(symbol, now, true);
            if (bars.isEmpty() || !bars.get(bars.size() - 1).date().equals(today)) {
                continue;
            }
            withTodayBar++;
            barsBySymbol.put(symbol.toUpperCase(Locale.ROOT), bars);
            if (mutes.mutes(symbol, MuteList.CHEAP) || !CheapZone.entered(symbol, bars, rules)) {
                continue;
            }
            CheapZone.Reading reading = CheapZone.read(symbol, bars, rules).orElseThrow();
            SignalStrength.Inputs inputs = CloseSignalDetector.strengthInputs(symbol, bars,
                    earningsInDays.get(symbol.toUpperCase(Locale.ROOT)));
            // 和 16:30 收盤訊號同一套判斷：同一天也跌破 20 日低點或均線時，便宜區的買進扣分
            List<String> sameDaySells = CloseSignalDetector.detect(symbol, bars, today, breakoutDays, maPeriods)
                    .stream()
                    .filter(signal -> !signal.type().bullish())
                    .map(signal -> signal.type().title(signal.period()))
                    .toList();
            entries.add(new Entry(reading, CheapZone.strength(reading, inputs, sameDaySells), null));
        }

        if (withTodayBar == 0) {
            log.info("No daily bar for {} (market holiday or data not ready); cheap-zone check skipped", today);
            return;
        }
        if (entries.isEmpty()) {
            log.info("Cheap-zone check for {}: no new entries across {} symbols", today, withTodayBar);
            return;
        }
        Map<String, CheapZoneCause.Result> causes = cheapZoneCause.explain(
                entries.stream().map(Entry::reading).toList(), barsBySymbol, now, true);
        entries = entries.stream()
                .map(entry -> new Entry(entry.reading(), entry.strength(),
                        causes.get(entry.reading().symbol().toUpperCase(Locale.ROOT))))
                .toList();
        telegramApi.sendMessage(buildMessage(today, entries, rules));
        signalLog.record(entries.stream()
                .map(entry -> new TradeSignal(entry.reading().symbol(), entry.strength(),
                        TradeSignal.CHEAP_ZONE, "收盤", entry.reading().close(),
                        entry.cause() == null ? null : entry.cause().category().label()))
                .toList(), now);
        log.info("Cheap-zone check for {}: {} new entr{} sent", today, entries.size(),
                entries.size() == 1 ? "y" : "ies");
    }

    /** 今天新進入便宜區的股票、它的買進強度與成因（資料不足時為 null）。 */
    record Entry(CheapZone.Reading reading, SignalStrength.Result strength, CheapZoneCause.Result cause) {
    }

    /**
     * 回檔便宜在前、超跌在後，各自依強度由強到弱、再依代號排序：
     * <pre>
     * 💰 便宜區｜12/01（二）今天新進入
     *
     * 🟢 買進訊號
     * ・AMD ★★☆ 中｜回檔便宜（符合 2/3）
     * 　150.20（-2.10%）｜MA200 138.50 之上
     * 　距 MA20 -1.3 ATR ✓｜RSI 32 ✓｜52 週位置 41%
     * 　成因：疑似個股消息｜5 日 -9.8%（QQQ -1.0%）、11/28 單日 -2.6 ATR（量 3.1×）、財報 11/27
     * 　依據：基礎 2、趨勢向上 +1、3 天後財報 −1
     * </pre>
     */
    static String buildMessage(LocalDate today, List<Entry> entries, CheapZone.Rules rules) {
        String newline = System.lineSeparator();
        StringBuilder text = new StringBuilder("💰 便宜區｜")
                .append(DATE.format(today))
                .append("（").append(WEEKDAYS[today.getDayOfWeek().getValue() - 1]).append("）今天新進入")
                .append(newline).append(newline)
                .append(SignalStrength.Side.BUY.title());

        entries.stream()
                .sorted(Comparator.comparing((Entry entry) -> entry.reading().zone())
                        .thenComparing(Comparator.comparingInt((Entry entry) -> entry.strength().level()).reversed())
                        .thenComparing(entry -> entry.reading().symbol()))
                .forEach(entry -> {
                    CheapZone.Reading reading = entry.reading();
                    SignalStrength.Result strength = entry.strength();
                    text.append(newline).append(String.format("・%s %s %s｜%s（符合 %d/%d）",
                                    reading.symbol(), strength.stars(), strength.levelLabel(),
                                    reading.zone().label(), reading.conditionsMet(), CheapZone.CONDITIONS))
                            .append(newline).append("　").append(price(reading.close()))
                            .append(reading.changeRatio() == null ? "" : "（" + percent(reading.changeRatio()) + "）")
                            .append("｜").append(reading.longMaLabel())
                            .append(newline).append("　").append(reading.allConditions());
                    if (entry.cause() != null) {
                        text.append(newline).append("　成因：").append(entry.cause().text());
                    }
                    text.append(newline).append("　依據：").append(strength.shortReasons());
                });

        text.append(newline).append(newline)
                .append("條件（").append(rules.requirement()).append("）：").append(rules.describe());
        if (entries.stream().anyMatch(entry -> entry.reading().zone() == CheapZone.Zone.OVERSOLD)) {
            text.append(newline).append("超跌 = 收盤在長期均線之下，跌深但可能繼續跌");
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
