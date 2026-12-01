package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MacroEvent;
import idv.anlick.stock.model.VolatilityStats;
import idv.anlick.stock.service.CheapZone;
import idv.anlick.stock.service.CheapZoneCause;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.MacroEventLoader;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.TrackedSymbolSource;
import idv.anlick.stock.service.VolatilityService;
import idv.anlick.stock.service.VolatilityService.CorrelationGroup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 每日簡報：預設美東平日 03:45（盤前開始前 15 分鐘）更新 ATR 與財報日，並推送一則
 * 「未來財報、總經事件、每檔波動度與流動性、高度相關組合」的 Telegram 訊息。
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
    private static final int URGENT_DAYS = 2;
    private static final int WARNING_DAYS = 7;
    static final int EXPANDING_PERCENTILE = 80;
    static final int CONTRACTING_PERCENTILE = 20;

    private final Watchlist watchlist;
    private final VolatilityService volatilityService;
    private final EarningsCalendarService earningsCalendar;
    private final MacroEventLoader macroEventLoader;
    private final MuteList muteList;
    private final TelegramApi telegramApi;
    private final ReportExporter reportExporter;
    private final CheapZone.Rules cheapZoneRules;
    private final CheapZoneCause cheapZoneCause;
    private final Clock clock;
    private final String thresholdNote;
    private final double correlationThreshold;
    private final int correlationWindow;
    private final BigDecimal minDollarVolume;
    private volatile List<TrackedSymbolSource> trackedSources = List.of();

    public DailyBriefingScheduler(
            Watchlist watchlist,
            VolatilityService volatilityService,
            EarningsCalendarService earningsCalendar,
            MacroEventLoader macroEventLoader,
            MuteList muteList,
            TelegramApi telegramApi,
            ReportExporter reportExporter,
            CheapZone.Rules cheapZoneRules,
            CheapZoneCause cheapZoneCause,
            Clock clock,
            @Value("${stock.extended-alert.threshold-mode:atr}") String thresholdMode,
            @Value("${stock.extended-alert.atr-multipliers:1.0,2.0}") String atrMultipliers,
            @Value("${stock.briefing.correlation-threshold:0.7}") double correlationThreshold,
            @Value("${stock.briefing.correlation-window-days:60}") int correlationWindow,
            @Value("${stock.briefing.min-dollar-volume:20000000}") BigDecimal minDollarVolume) {
        this.correlationThreshold = correlationThreshold;
        this.correlationWindow = correlationWindow;
        this.minDollarVolume = minDollarVolume;
        this.watchlist = watchlist;
        this.volatilityService = volatilityService;
        this.earningsCalendar = earningsCalendar;
        this.macroEventLoader = macroEventLoader;
        this.muteList = muteList;
        this.telegramApi = telegramApi;
        this.reportExporter = reportExporter;
        this.cheapZoneRules = cheapZoneRules;
        this.cheapZoneCause = cheapZoneCause;
        this.clock = clock;
        this.thresholdNote = "atr".equalsIgnoreCase(thresholdMode.strip())
                ? "盤前盤後警示門檻 = ATR% × " + atrMultipliers.replace(",", " / ")
                : null;
    }

    /** 觀察清單以外也要更新 ATR、財報日的代號來源（模擬交易的持倉）。 */
    @Autowired(required = false)
    public void setTrackedSources(List<TrackedSymbolSource> sources) {
        this.trackedSources = List.copyOf(sources);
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
        publish(true);
    }

    /**
     * 立即重新抓資料並產生今天的簡報 Excel，不發 Telegram（BriefingExportRunner 使用）。
     *
     * @return 寫入的檔案；關注清單為空時為 null
     */
    public Path exportBriefingNow() {
        return publish(false);
    }

    private Path publish(boolean sendTelegram) {
        Set<String> symbols = refreshData();
        if (symbols.isEmpty()) {
            return null;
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
        Screening screening = new Screening(
                volatilityService.correlationGroups(correlationThreshold, correlationWindow),
                correlationThreshold, correlationWindow, minDollarVolume);
        List<EarningsEvent> earnings = earningsCalendar.upcoming(today);
        List<MacroEvent> macroEvents = macroEventLoader.between(today, until);
        List<CheapZone.Reading> cheapZone = new ArrayList<>();
        Map<String, List<DailyBar>> coreBars = new HashMap<>();
        for (String symbol : watchlist.coreSymbols()) {
            List<DailyBar> bars = volatilityService.bars(symbol);
            coreBars.put(symbol.toUpperCase(Locale.ROOT), bars);
            CheapZone.read(symbol, bars, cheapZoneRules).ifPresent(cheapZone::add);
        }
        Map<String, String> causes = new HashMap<>();
        cheapZoneCause.explain(cheapZone.stream().filter(CheapZone.Reading::inZone).toList(),
                        coreBars, clock.instant(), false)
                .forEach((symbol, cause) -> causes.put(symbol, cause.category().label()));
        MuteList.Rules mutes = muteList.load(today);
        String message = buildBriefing(today, earningsCalendar.lookaheadDays(),
                earnings, macroEvents, stats, missing, thresholdNote, screening)
                + cheapZoneNote(cheapZone, cheapZoneRules, causes)
                + muteNote(mutes);
        if (sendTelegram) {
            telegramApi.sendMessage(message);
            log.info("Daily briefing sent for {} symbols", symbols.size());
        }

        Map<String, BigDecimal[]> movingAverages = new HashMap<>();
        for (VolatilityStats value : stats) {
            movingAverages.put(value.symbol(), new BigDecimal[]{
                    volatilityService.movingAverage(value.symbol(), 20).orElse(null),
                    volatilityService.movingAverage(value.symbol(), 50).orElse(null)});
        }
        return reportExporter.exportBriefing(new ReportExporter.Briefing(today, earnings, macroEvents, stats,
                missing, movingAverages, screening.correlationGroups(), minDollarVolume, cheapZone, causes,
                watchlist.heldSymbols()));
    }

    /**
     * 目前在便宜區的標的（以上一個交易日收盤判斷；回檔便宜在前，再依符合條件數、代號排序），
     * 以及其他標的的便宜價（離便宜價越近的排越前面）：
     * <pre>
     * 💰 便宜區（收盤低於 MA20 ≥ 1 ATR、RSI ≤ 35、52 週位置 ≤ 25%，至少符合 2 條）
     * ・AMD 回檔便宜 2/3｜距 MA20 -1.3 ATR、RSI 32｜疑似個股消息
     *
     * 📉 便宜價（收盤跌到這裡以下就至少符合 2 條，估計）
     * ・TSM 338.20（-4.3%）
     * </pre>
     *
     * @param causes 大寫代號 → 成因分類（見 {@link CheapZoneCause}）；沒有的代號不列
     */
    static String cheapZoneNote(List<CheapZone.Reading> readings, CheapZone.Rules rules,
                                Map<String, String> causes) {
        String newline = System.lineSeparator();
        List<CheapZone.Reading> inZone = readings.stream()
                .filter(CheapZone.Reading::inZone)
                .sorted(Comparator.comparing(CheapZone.Reading::zone)
                        .thenComparing(Comparator.comparingInt(CheapZone.Reading::conditionsMet).reversed())
                        .thenComparing(CheapZone.Reading::symbol))
                .toList();
        StringBuilder text = new StringBuilder(newline).append(newline)
                .append("💰 便宜區（").append(rules.describe()).append("，").append(rules.requirement()).append("）");
        if (inZone.isEmpty()) {
            text.append(newline).append("目前沒有標的在便宜區");
        }
        for (CheapZone.Reading reading : inZone) {
            text.append(newline).append(String.format("・%s %s %d/%d｜%s",
                    reading.symbol(), reading.zone().label(), reading.conditionsMet(), CheapZone.CONDITIONS,
                    reading.metConditions()));
            String cause = causes.get(reading.symbol().toUpperCase(Locale.ROOT));
            if (cause != null) {
                text.append("｜").append(cause);
            }
        }

        List<CheapZone.Reading> others = readings.stream()
                .filter(reading -> !reading.inZone() && reading.cheapPrice() != null)
                .sorted(Comparator.comparing(CheapZone.Reading::cheapDistance).reversed()
                        .thenComparing(CheapZone.Reading::symbol))
                .toList();
        if (!others.isEmpty()) {
            text.append(newline).append(newline)
                    .append("📉 便宜價（收盤跌到這裡以下就").append(rules.requirement()).append("，估計）");
            for (CheapZone.Reading reading : others) {
                text.append(newline).append(String.format("・%s %s（%+.1f%%）", reading.symbol(),
                        price(reading.cheapPrice()), reading.cheapDistance().movePointRight(2).doubleValue()));
            }
        }
        return text.toString();
    }

    /**
     * 更新觀察清單與模擬交易持倉的 ATR、財報日（更新清單外的代號會被丟掉，所以持倉要一起更新）。
     *
     * @return 觀察清單（簡報只列這些代號的波動度）
     */
    private synchronized Set<String> refreshData() {
        Set<String> symbols = watchlist.load().symbols();
        Set<String> refresh = new LinkedHashSet<>(symbols);
        for (TrackedSymbolSource source : trackedSources) {
            try {
                refresh.addAll(source.trackedSymbols());
            } catch (Exception e) {
                log.warn("Cannot get tracked symbols from {}: {}", source.getClass().getSimpleName(), e.toString());
            }
        }
        if (refresh.isEmpty()) {
            log.warn("Watchlist is empty; skipping volatility and earnings refresh");
            return symbols;
        }
        Instant now = clock.instant();
        volatilityService.refresh(refresh, now);
        earningsCalendar.refresh(refresh, today());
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
                                String thresholdNote,
                                Screening screening) {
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
            text.append(newline).append(newline)
                    .append("📊 波動度｜ATR%・年百分位｜20 日均成交額｜20 日低–高");
            stats.stream()
                    .sorted(Comparator.comparing(VolatilityStats::atrPercent).reversed()
                            .thenComparing(VolatilityStats::symbol))
                    .forEach(value -> text.append(newline).append(String.format("%-5s %6s %s｜%s｜%s–%s%s",
                            value.symbol(),
                            percent(value.atrPercent()),
                            percentileLabel(value.atrPercentile()),
                            dollars(value.avgDollarVolume20()),
                            price(value.rangeLow()),
                            price(value.rangeHigh()),
                            isIlliquid(value, screening.minDollarVolume()) ? "｜⚠️流動性低" : "")));
            if (!missingStats.isEmpty()) {
                text.append(newline).append("無資料：")
                        .append(String.join(", ", missingStats.stream().sorted().toList()));
            }
            text.append(newline).append("P = ATR% 在近一年的百分位；⬆ ≥ P")
                    .append(EXPANDING_PERCENTILE).append(" 波動擴大、⬇ ≤ P")
                    .append(CONTRACTING_PERCENTILE).append(" 波動收縮");
            if (thresholdNote != null) {
                text.append(newline).append(thresholdNote);
            }
        }

        if (screening.correlationGroups() != null) {
            text.append(newline).append(newline).append(String.format(
                    "🔗 高度相關（近 %d 日報酬相關 ≥ %.2f）", screening.correlationWindow(),
                    screening.correlationThreshold()));
            if (screening.correlationGroups().isEmpty()) {
                text.append(newline).append("清單內沒有高度相關的組合");
            } else {
                for (CorrelationGroup group : screening.correlationGroups()) {
                    text.append(newline).append("・").append(String.join("、", group.symbols()))
                            .append(String.format("（平均 %.2f）", group.averageCorrelation()));
                }
                text.append(newline).append("同組股票常同漲同跌，同時持有等於加碼同一個方向");
            }
        }
        return text.toString();
    }

    /** 提醒自己哪些股票正在靜音，避免忘記解除。 */
    static String muteNote(MuteList.Rules mutes) {
        List<String> lines = mutes.describe();
        if (lines.isEmpty()) {
            return "";
        }
        return System.lineSeparator() + System.lineSeparator()
                + "🔕 靜音中（muted-symbols.txt）：" + String.join("、", lines);
    }

    private static String percentileLabel(BigDecimal percentile) {
        if (percentile == null) {
            return "P--  ";
        }
        int value = percentile.movePointRight(2).setScale(0, RoundingMode.HALF_UP).intValue();
        String arrow = value >= EXPANDING_PERCENTILE ? "⬆"
                : value <= CONTRACTING_PERCENTILE ? "⬇" : " ";
        return String.format("P%-3d%s", value, arrow);
    }

    private static boolean isIlliquid(VolatilityStats stats, BigDecimal minDollarVolume) {
        return minDollarVolume != null && stats.avgDollarVolume20() != null
                && stats.avgDollarVolume20().compareTo(minDollarVolume) < 0;
    }

    /** $25.3B / $350M / $12.5M / $800K */
    static String dollars(BigDecimal value) {
        if (value == null) {
            return "$--";
        }
        double amount = value.doubleValue();
        if (amount >= 1e9) {
            return String.format("$%.1fB", amount / 1e9);
        }
        if (amount >= 1e8) {
            return String.format("$%.0fM", amount / 1e6);
        }
        if (amount >= 1e6) {
            return String.format("$%.1fM", amount / 1e6);
        }
        return String.format("$%.0fK", amount / 1e3);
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

    /**
     * 簡報中的篩選資訊。
     *
     * @param correlationGroups 高度相關的組；null 代表不顯示這一段
     * @param minDollarVolume   20 日均成交額低於此值時標示流動性低；null 代表不檢查
     */
    record Screening(
            List<CorrelationGroup> correlationGroups,
            double correlationThreshold,
            int correlationWindow,
            BigDecimal minDollarVolume) {

        static final Screening NONE = new Screening(null, 0, 0, null);
    }
}
