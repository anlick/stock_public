package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.model.VolatilityStats;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.PaperAccount;
import idv.anlick.stock.service.PaperAccount.Decision;
import idv.anlick.stock.service.PaperAccount.ExitReason;
import idv.anlick.stock.service.PaperAccount.NavRow;
import idv.anlick.stock.service.PaperAccount.Pending;
import idv.anlick.stock.service.PaperAccount.Position;
import idv.anlick.stock.service.PaperAccount.SettingsSnapshot;
import idv.anlick.stock.service.PaperAccount.SignalInfo;
import idv.anlick.stock.service.PaperAccount.SkipReason;
import idv.anlick.stock.service.PaperAccount.Trade;
import idv.anlick.stock.service.PaperGroup;
import idv.anlick.stock.service.PaperSettings;
import idv.anlick.stock.service.PaperSettingsReader;
import idv.anlick.stock.service.PaperTradingMessages;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.TrackedSymbolSource;
import idv.anlick.stock.service.TradeSignal;
import idv.anlick.stock.service.TradeSignalListener;
import idv.anlick.stock.service.TradingCalendar;
import idv.anlick.stock.service.VolatilityService;
import idv.anlick.stock.service.ledger.LedgerDatabaseException;
import idv.anlick.stock.service.ledger.LedgerProblemLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 🧪 模擬交易：對系統實際送出的 🟢 買進訊號照固定規則模擬買賣，兩組只差在停利停損（規則在
 * paper-trading-settings.xlsx），帳戶存在 reports/paper-trading.xlsx。不下真單，也不改 portfolio-now.xlsx。
 *
 * <ul>
 *   <li>訊號：由 {@link SignalLog#record} 轉交（{@link #onSignals}）。盤中、盤前的訊號立即以訊號價成交；
 *       收盤、盤後的訊號排入待成交，下一個交易日以第一根有成交價的 1 分鐘 K 成交。</li>
 *   <li>每一輪（預設 60 秒）：重讀設定檔、還沒開戶就開戶（開戶資金是帳本的總資產 (USD)，依讀取來源
 *       {@code stock.ledger.read-from}）、作廢過期的待成交、處理今天的待成交（從盤前開始）、
 *       用盤中報價檢查出場（停損 &gt; 停利 &gt; 財報前出場 &gt; 時間停損）。</li>
 *   <li>收盤後（預設美東 16:36）：寫每日淨值、發收盤摘要；休市日不做。</li>
 *   <li>重開：從報表還原，補算關機期間的停利停損與每日淨值。</li>
 * </ul>
 * 所有 🧪 訊息一律靜音，不建立 {@link TradeSignal}、不寫訊號紀錄，也不受 muted-symbols.txt 影響。
 * 訊號來自不同排程的執行緒，所有狀態都在同一把鎖底下存取。
 */
@Component
@ConditionalOnProperty(
        name = "stock.paper-trading.enabled",
        havingValue = "true",
        matchIfMissing = true)
public class PaperTradingScheduler implements TradeSignalListener, TrackedSymbolSource {

    private static final Logger log = LoggerFactory.getLogger(PaperTradingScheduler.class);

    static final String BACKFILL = "補算";
    static final String REWRITTEN = "補寫";
    private static final LocalTime REGULAR_OPEN = LocalTime.of(9, 30);
    private static final LocalTime REGULAR_CLOSE = LocalTime.of(16, 0);
    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MM/dd");
    private static final Set<String> IMMEDIATE_SESSIONS = Set.of(
            MarketSession.REGULAR.label(), MarketSession.PRE.label());
    private static final Set<String> NEXT_DAY_SESSIONS = Set.of("收盤", MarketSession.POST.label());

    private final YahooChartApi yahooChartApi;
    private final VolatilityService volatilityService;
    private final EarningsCalendarService earningsCalendar;
    private final TelegramApi telegramApi;
    private final ExcelReportWriter writer;
    private final Clock clock;
    private final Path settingsFile;
    private final Path reportFile;
    private final Path portfolioNowFile;
    private final LedgerHoldingsSource source;
    private final LedgerProblemLog capitalProblems = new LedgerProblemLog(log, "Paper trading account opening");

    private final Object lock = new Object();
    /** 已經從報表還原（或確定沒有報表）。 */
    private boolean restored;
    private boolean backfilled;
    /** null = 還沒開戶。 */
    private PaperAccount account;
    private Map<PaperGroup, PaperSettings> effective = defaults();
    /** 最近一次讀到的設定檔中，無效的組與原因。 */
    private final Map<PaperGroup, String> invalid = new EnumMap<>(PaperGroup.class);
    private Set<String> loggedWarnings = Set.of();
    private boolean settingsMissingWarned;
    private boolean settingsReadWarned;
    private boolean dashboardWarned;
    private boolean restoreWarned;
    private boolean calendarWarned;
    private LocalDate skipDate;
    private final Map<PaperGroup, Map<SkipReason, Integer>> skips = new EnumMap<>(PaperGroup.class);

    /** 開戶讀 portfolio-now.xlsx 的 Dashboard（舊做法；測試用）。 */
    public PaperTradingScheduler(
            YahooChartApi yahooChartApi,
            VolatilityService volatilityService,
            EarningsCalendarService earningsCalendar,
            TelegramApi telegramApi,
            ExcelReportWriter writer,
            Clock clock,
            String settingsFile,
            String reportDir,
            String reportFile,
            String portfolioNowFile) {
        this(yahooChartApi, volatilityService, earningsCalendar, telegramApi, writer, clock, settingsFile, reportDir,
                reportFile, portfolioNowFile, LedgerHoldingsSource.xlsx());
    }

    @Autowired
    public PaperTradingScheduler(
            YahooChartApi yahooChartApi,
            VolatilityService volatilityService,
            EarningsCalendarService earningsCalendar,
            TelegramApi telegramApi,
            ExcelReportWriter writer,
            Clock clock,
            @Value("${stock.paper-trading.settings-file:./paper-trading-settings.xlsx}") String settingsFile,
            @Value("${stock.report.dir:./reports}") String reportDir,
            @Value("${stock.paper-trading.report-file:paper-trading.xlsx}") String reportFile,
            @Value("${stock.portfolio-now.file-path:./portfolio-now.xlsx}") String portfolioNowFile,
            LedgerHoldingsSource source) {
        this.yahooChartApi = yahooChartApi;
        this.volatilityService = volatilityService;
        this.earningsCalendar = earningsCalendar;
        this.telegramApi = telegramApi;
        this.writer = writer;
        this.clock = clock;
        this.settingsFile = Path.of(settingsFile);
        this.reportFile = Path.of(reportDir).resolve(reportFile);
        this.portfolioNowFile = Path.of(portfolioNowFile);
        this.source = source;
    }

    // ---- 排程 ----

    @Scheduled(
            fixedDelayString = "${stock.paper-trading.poll-delay-ms:60000}",
            initialDelayString = "${stock.paper-trading.initial-delay-ms:20000}")
    public void poll() {
        synchronized (lock) {
            try {
                Instant now = clock.instant();
                start(now);
                if (account == null) {
                    return;
                }
                LocalDate today = today(now);
                voidExpired(today);
                if (!ExtendedHoursAlertScheduler.mayBeExtendedHours(now) || !TradingCalendar.isTradingDay(today)) {
                    return;
                }
                volatilityService.ensure(heldSymbols(), now);
                processPending(today, now);
                checkExits(today, now);
            } catch (Exception e) {
                log.error("Paper trading round failed; the next round will retry", e);
            }
        }
    }

    /** 收盤後寫每日淨值、更新目前持倉的收盤數字，並發一則收盤摘要；休市日不做。 */
    @Scheduled(
            cron = "${stock.paper-trading.after-close-cron:0 36 16 * * MON-FRI}",
            zone = "${stock.paper-trading.zone:America/New_York}")
    public void afterClose() {
        synchronized (lock) {
            try {
                Instant now = clock.instant();
                start(now);
                if (account == null) {
                    return;
                }
                LocalDate today = today(now);
                if (!TradingCalendar.isTradingDay(today)) {
                    log.info("Paper trading: {} is a market holiday; no daily NAV or summary", today);
                    return;
                }
                List<PaperTradingMessages.GroupSummary> summaries = new ArrayList<>();
                Map<String, List<DailyBar>> bars = new HashMap<>();
                for (PaperGroup group : PaperGroup.values()) {
                    NavRow row = account.closeDay(group, today, closes(group, today, now, bars), null);
                    summaries.add(new PaperTradingMessages.GroupSummary(group, row,
                            List.copyOf(account.positions(group)), effective.get(group).maxHoldings(),
                            skipsOf(group, today)));
                }
                writeReport(today);
                telegramApi.sendSilentMessage(PaperTradingMessages.summary(today, summaries, settingsWarnings()));
                log.info("Paper trading: daily NAV for {} written", today);
            } catch (Exception e) {
                log.error("Paper trading after-close update failed", e);
            }
        }
    }

    /** 實際送出的訊號：盤中、盤前立即成交；收盤、盤後排入待成交。還沒開戶時一律不處理。 */
    @Override
    public void onSignals(List<TradeSignal> signals, Instant sentAt) {
        synchronized (lock) {
            try {
                Instant now = clock.instant();
                start(now);
                if (account == null) {
                    return;
                }
                LocalDate signalDate = today(sentAt);
                LocalDateTime signalTime = newYork(sentAt);
                boolean changed = false;
                for (TradeSignal signal : signals) {
                    if (signal.strength() == null || signal.strength().side() != SignalStrength.Side.BUY
                            || signal.price() == null || signal.symbol() == null) {
                        continue;
                    }
                    SignalInfo info = new SignalInfo(signal.source(), signal.strength().level(), signal.session(),
                            signalTime, PaperAccount.money(signal.price()));
                    List<PaperGroup> groups = candidateGroups(info);
                    if (groups.isEmpty()) {
                        continue;
                    }
                    String symbol = signal.symbol().strip().toUpperCase(Locale.ROOT);
                    if (IMMEDIATE_SESSIONS.contains(signal.session())) {
                        for (PaperGroup group : groups) {
                            changed |= tryBuy(group, symbol, signalDate, info.price(), now, info);
                        }
                    } else if (NEXT_DAY_SESSIONS.contains(signal.session())) {
                        Pending order = new Pending(signalDate, symbol, info, TradingCalendar.next(signalDate));
                        account.addPending(order);
                        changed = true;
                        log.info("Paper trading: {} {} signal queued for {}", symbol, signal.source(),
                                order.fillDate());
                    } else {
                        log.info("Paper trading: ignoring {} signal for {} in session {}", signal.source(), symbol,
                                signal.session());
                    }
                }
                if (changed) {
                    writeReport(today(now));
                }
            } catch (Exception e) {
                log.error("Paper trading cannot handle {} signal(s)", signals.size(), e);
            }
        }
    }

    /** 兩組持倉的代號：觀察清單移除後仍要每天更新 ATR 與財報日，賣出後就不再追蹤。 */
    @Override
    public Set<String> trackedSymbols() {
        synchronized (lock) {
            if (!restored) {
                restore();
            }
            return heldSymbols();
        }
    }

    // ---- 啟動：還原、設定、開戶、補算 ----

    private void start(Instant now) {
        if (!restored) {
            restore();
        }
        if (!restored) {
            // 報表存在但讀不到：不能開新帳戶蓋掉它，下一輪再試
            return;
        }
        reloadSettings(now);
        if (account == null) {
            openAccount(now);
        } else if (!backfilled) {
            backfilled = true;
            backfill(now);
        }
        if (!calendarWarned && !TradingCalendar.covers(today(now))) {
            calendarWarned = true;
            log.warn("TradingCalendar only lists NYSE holidays through {}; add {} holidays",
                    TradingCalendar.LAST_COVERED_YEAR, today(now).getYear());
        }
    }

    /** 從 paper-trading.xlsx 與帶日期的備用檔中，修改時間最新的那份還原。 */
    private void restore() {
        Path source;
        try {
            source = newestReport();
        } catch (IOException e) {
            log.warn("Cannot list {}: {}", reportFile.toAbsolutePath().getParent(), e.toString());
            return;
        }
        if (source == null) {
            restored = true;
            return;
        }
        try {
            account = PaperTradingReport.read(source);
            restored = true;
            if (account == null) {
                return;
            }
            Map<PaperGroup, PaperSettings> latest = account.latestSettings();
            if (latest != null) {
                effective = new EnumMap<>(latest);
            }
            log.info("Paper trading restored from {}: capital {}, opened {}, {} trade(s), {} pending",
                    source.getFileName(), account.initialCapital(), account.openDate(), account.trades().size(),
                    account.pending().size());
        } catch (Exception e) {
            account = null;
            if (!restoreWarned) {
                restoreWarned = true;
                log.error("Cannot restore paper trading from {}; not opening a new account, will retry: {}",
                        source, e.toString());
            }
        }
    }

    Path newestReport() throws IOException {
        Path dir = reportFile.toAbsolutePath().getParent();
        if (!Files.isDirectory(dir)) {
            return null;
        }
        String base = reportFile.getFileName().toString().replaceFirst("\\.xlsx$", "");
        Pattern pattern = Pattern.compile(Pattern.quote(base) + "(-\\d{4}-\\d{2}-\\d{2})?\\.xlsx");
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(file -> pattern.matcher(file.getFileName().toString()).matches())
                    .max(Comparator.comparing(file -> {
                        try {
                            return Files.getLastModifiedTime(file);
                        } catch (IOException e) {
                            return java.nio.file.attribute.FileTime.fromMillis(0);
                        }
                    }))
                    .orElse(null);
        }
    }

    /**
     * 每一輪重讀設定檔：讀不到時沿用上一次；缺檔時用內建預設值；某一組無效時那一組沿用上一版有效設定。
     * 有效值有變（開戶後）就新增一份「設定變更」快照。
     */
    private void reloadSettings(Instant now) {
        Map<PaperGroup, PaperSettings> next = new EnumMap<>(effective);
        if (!Files.exists(settingsFile)) {
            if (!settingsMissingWarned) {
                settingsMissingWarned = true;
                log.warn("Paper trading settings {} not found; using built-in defaults", settingsFile);
            }
            next.putAll(defaults());
            invalid.clear();
        } else {
            settingsMissingWarned = false;
            PaperSettingsReader.Result result;
            try {
                result = PaperSettingsReader.read(settingsFile);
                settingsReadWarned = false;
            } catch (Exception e) {
                if (!settingsReadWarned) {
                    settingsReadWarned = true;
                    log.warn("Cannot read {}; keeping the last settings: {}", settingsFile, e.toString());
                }
                return;
            }
            if (!Set.copyOf(result.warnings()).equals(loggedWarnings)) {
                loggedWarnings = Set.copyOf(result.warnings());
                result.warnings().forEach(warning -> log.warn("Paper trading settings: {}", warning));
            }
            for (PaperGroup group : PaperGroup.values()) {
                PaperSettingsReader.Parsed parsed = result.groups().get(group);
                if (parsed.valid()) {
                    next.put(group, parsed.settings());
                    invalid.remove(group);
                } else {
                    if (!parsed.error().equals(invalid.get(group))) {
                        log.warn("Paper trading settings for {} are invalid ({}); keeping the previous ones",
                                group.label(), parsed.error());
                    }
                    invalid.put(group, parsed.error());
                }
            }
        }
        if (next.equals(effective)) {
            return;
        }
        effective = next;
        if (account != null) {
            account.addSnapshot(new SettingsSnapshot(today(now), newYork(now), effective, PaperTradingReport.CHANGED));
            writeReport(today(now));
            log.info("Paper trading settings changed; new snapshot written");
        }
    }

    /**
     * 用帳本的總資產 (USD) 開戶；讀不到時 log 警告一次，下一輪再試。
     * xlsx：portfolio-now.xlsx Dashboard 的「總資產 (USD)」；sqlite：網頁帳本總覽的總資產 (USD)（prices 表的現價）。
     */
    private void openAccount(Instant now) {
        BigDecimal capital;
        if (source.sqlite()) {
            capital = ledgerCapital();
            if (capital == null) {
                return;
            }
        } else {
            try {
                capital = PortfolioSheetReader.readTotalAssetsUsd(portfolioNowFile);
            } catch (Exception e) {
                if (!dashboardWarned) {
                    dashboardWarned = true;
                    log.warn("Paper trading not opened: cannot read the USD total assets from {}: {}",
                            portfolioNowFile, e.toString());
                }
                return;
            }
        }
        LocalDate today = today(now);
        account = PaperAccount.open(capital, today);
        account.addSnapshot(new SettingsSnapshot(today, newYork(now), effective, PaperTradingReport.OPENED));
        backfilled = true;
        writeReport(today);
        log.info("Paper trading account opened on {} with {} per group", today, account.initialCapital());
    }

    /**
     * 網頁帳本的總資產 (USD)；讀不到、算不出來（持有中的股票沒有現價）或 ≤ 0 時回 null。
     * 同一個原因只記一次 log（資料庫不存在 INFO，其他 WARN），不印金額。
     */
    BigDecimal ledgerCapital() {
        try {
            BigDecimal capital = source.read().totalAssetsUsd();
            if (capital == null) {
                capitalProblems.failed("the USD total assets of the ledger database are unknown (a holding has no "
                        + "price) or not positive; paper trading not opened, the next round will retry");
                return null;
            }
            capitalProblems.succeeded(source.databaseFile());
            return capital;
        } catch (LedgerDatabaseException e) {
            if (e.isMissing()) {
                capitalProblems.missing(e.getMessage() + "; paper trading not opened");
            } else {
                capitalProblems.failed(e.getMessage() + "; paper trading not opened, the next round will retry");
            }
        } catch (RuntimeException e) {
            capitalProblems.failed("unexpected " + e.getClass().getName() + "; paper trading not opened");
        }
        return null;
    }

    /**
     * 補算關機期間的停利、停損與每日淨值：從每日淨值最後一列的下一個交易日，到啟動前最後一個日 K 已收完的交易日。
     * 部位最後一次買進那天（含）以前的日 K 不檢查；同一天兩條線都碰到記停損；成交價是線價。
     */
    private void backfill(Instant now) {
        LocalDate today = today(now);
        LocalDate last = account.lastNavDate();
        LocalDate from = TradingCalendar.onOrAfter(last == null ? account.openDate() : TradingCalendar.next(last));
        boolean afterClose = TradingCalendar.isTradingDay(today) && !newYork(now).toLocalTime().isBefore(REGULAR_CLOSE);
        Map<String, List<DailyBar>> bars = new HashMap<>();
        for (String symbol : heldSymbols()) {
            bars.put(symbol, yahooChartApi.getDailyBars(symbol, now, afterClose));
        }
        // 今天只有在收盤後啟動、而且今天的日 K 已經有了才算進去
        boolean todayReady = afterClose && bars.values().stream()
                .allMatch(list -> !list.isEmpty() && list.get(list.size() - 1).date().equals(today));
        LocalDate to = todayReady ? today : TradingCalendar.previous(today);
        if (from.isAfter(to)) {
            return;
        }
        log.info("Paper trading backfill: {} ~ {}", from, to);
        for (LocalDate day = from; !day.isAfter(to); day = TradingCalendar.next(day)) {
            for (PaperGroup group : PaperGroup.values()) {
                PaperSettings settings = effective.get(group);
                for (Position position : List.copyOf(account.positions(group))) {
                    if (!day.isAfter(position.lastBuyDate())) {
                        continue;
                    }
                    List<DailyBar> history = bars.getOrDefault(position.symbol(), List.of());
                    DailyBar bar = barOn(history, day);
                    if (bar == null) {
                        continue;
                    }
                    BigDecimal atr = VolatilityService.atrBefore(position.symbol(), history, day).orElse(null);
                    Optional<BigDecimal> stop = settings.stopLine(position.averageCost(), atr);
                    Optional<BigDecimal> takeProfit = settings.takeProfitLine(position.averageCost(), atr);
                    boolean hitStop = stop.isPresent() && bar.low().compareTo(stop.get()) <= 0;
                    boolean hitTakeProfit = takeProfit.isPresent() && bar.high().compareTo(takeProfit.get()) >= 0;
                    if (!hitStop && !hitTakeProfit) {
                        continue;
                    }
                    BigDecimal line = hitStop ? stop.get() : takeProfit.get();
                    Trade trade = account.sell(group, position.symbol(), PaperAccount.money(line),
                            settings.feeRate(), day, null, hitStop ? ExitReason.STOP : ExitReason.TAKE_PROFIT,
                            BACKFILL);
                    telegramApi.sendSilentMessage(PaperTradingMessages.sell(trade, bar, line));
                    log.info("Paper trading backfill: {} sold {} on {} ({})", group.label(), position.symbol(),
                            day, trade.exitReason());
                }
                Map<String, BigDecimal> closes = new HashMap<>();
                for (Position position : account.positions(group)) {
                    DailyBar bar = lastBarOnOrBefore(bars.getOrDefault(position.symbol(), List.of()), day);
                    if (bar != null) {
                        closes.put(position.symbol(), bar.close());
                    }
                }
                account.closeDay(group, day, closes, REWRITTEN);
            }
        }
        writeReport(today);
    }

    // ---- 進場 ----

    private List<PaperGroup> candidateGroups(SignalInfo signal) {
        List<PaperGroup> groups = new ArrayList<>();
        for (PaperGroup group : PaperGroup.values()) {
            PaperSettings settings = effective.get(group);
            if (settings.sources().contains(signal.source()) && signal.strength() >= settings.minStrength()) {
                groups.add(group);
            }
        }
        return groups;
    }

    /**
     * 成交前檢查，通過就成交並發 🧪 訊息；略過只寫 log 並計入收盤摘要。
     *
     * @return 有成交
     */
    private boolean tryBuy(PaperGroup group, String symbol, LocalDate fillDate, BigDecimal price, Instant now,
                           SignalInfo signal) {
        PaperSettings settings = effective.get(group);
        BigDecimal nav = intradayNav(group, fillDate, now);
        BigDecimal atr = atr(symbol);
        Decision decision = account.decide(group, settings, symbol, fillDate, price, nav,
                nextEarningsOnOrAfter(symbol, fillDate), atr);
        if (decision.skip() != null) {
            log.info("Paper trading {} skipped {}: {}", group.label(), symbol, decision.skip().label());
            countSkip(group, decision.skip(), fillDate);
            return false;
        }
        Trade trade = account.buy(group, symbol, decision, price, fillDate, newYork(now), signal);
        telegramApi.sendSilentMessage(PaperTradingMessages.buy(trade, account.position(group, symbol), settings,
                nav, atr));
        log.info("Paper trading {} {} {} {} @ {}", group.label(), trade.action().label(), symbol, trade.shares(),
                price);
        return true;
    }

    /** 預定成交日已經過了的待成交一律作廢。 */
    private void voidExpired(LocalDate today) {
        boolean changed = false;
        for (Pending order : account.pending()) {
            if (order.fillDate().isBefore(today)) {
                account.removePending(order);
                changed = true;
                log.warn("Paper trading: pending {} {} for {} was never processed; voided", order.symbol(),
                        order.signal().source(), order.fillDate());
            }
        }
        if (changed) {
            writeReport(today);
        }
    }

    /**
     * 今天的待成交：依訊號時間、強度、代號的順序，以今天第一根有成交價的 1 分鐘 K 成交。
     * 盤前還沒有成交的那一筆先等，後面的也不先處理，以免順序顛倒；開盤後還沒有成交的就先跳過、下一輪再試。
     */
    private void processPending(LocalDate today, Instant now) {
        boolean beforeOpen = newYork(now).toLocalTime().isBefore(REGULAR_OPEN);
        boolean changed = false;
        for (Pending order : account.pending()) {
            if (!order.fillDate().equals(today)) {
                continue;
            }
            Optional<YahooChartApi.FirstTrade> first = yahooChartApi.getFirstTrade(order.symbol(), today, now);
            if (first.isEmpty()) {
                if (beforeOpen) {
                    break;
                }
                continue;
            }
            BigDecimal price = PaperAccount.money(first.get().price());
            for (PaperGroup group : candidateGroups(order.signal())) {
                tryBuy(group, order.symbol(), today, price, now, order.signal());
            }
            account.removePending(order);
            changed = true;
        }
        if (changed) {
            writeReport(today);
        }
    }

    /** 盤中淨值：最新成交（任何時段）→ 當天才買進的用成交價 → 前一交易日收盤 → 平均成本。 */
    private BigDecimal intradayNav(PaperGroup group, LocalDate today, Instant now) {
        Map<String, BigDecimal> prices = new HashMap<>();
        for (Position position : account.positions(group)) {
            BigDecimal price = yahooChartApi.getQuote(position.symbol(), now)
                    .filter(quote -> quote.session() != MarketSession.CLOSED)
                    .map(ExtendedHoursQuote::lastPrice)
                    .map(PaperAccount::money)
                    .orElse(null);
            if (price == null && today.equals(position.lastBuyDate())) {
                price = position.lastFillPrice();
            }
            if (price == null) {
                price = volatilityService.get(position.symbol()).map(VolatilityStats::lastClose).orElse(null);
            }
            if (price != null) {
                prices.put(position.symbol(), price);
            }
        }
        return account.nav(group, prices);
    }

    // ---- 出場 ----

    /** 只用盤中的報價判斷；盤前、盤後的報價一律不觸發。 */
    private void checkExits(LocalDate today, Instant now) {
        LocalTime time = newYork(now).toLocalTime();
        if (time.isBefore(REGULAR_OPEN) || !time.isBefore(REGULAR_CLOSE)) {
            return;
        }
        Map<String, Optional<ExtendedHoursQuote>> quotes = new HashMap<>();
        boolean changed = false;
        for (PaperGroup group : PaperGroup.values()) {
            PaperSettings settings = effective.get(group);
            for (Position position : List.copyOf(account.positions(group))) {
                Optional<ExtendedHoursQuote> quote = quotes.computeIfAbsent(position.symbol(),
                        symbol -> yahooChartApi.getQuote(symbol, now)
                                .filter(value -> value.session() == MarketSession.REGULAR)
                                .filter(value -> value.lastPrice() != null)
                                .filter(value -> today.equals(value.sessionDate())));
                if (quote.isEmpty()) {
                    continue;
                }
                BigDecimal price = PaperAccount.money(quote.get().lastPrice());
                Optional<ExitReason> reason = PaperAccount.exitReason(position, settings, price,
                        atr(position.symbol()), today, nextUnpublished(position.symbol(), today));
                if (reason.isPresent()) {
                    Trade trade = account.sell(group, position.symbol(), price, settings.feeRate(), today,
                            newYork(now), reason.get(), null);
                    telegramApi.sendSilentMessage(PaperTradingMessages.sell(trade, null, null));
                    log.info("Paper trading {} sold {} {} @ {} ({})", group.label(), position.symbol(),
                            trade.shares(), price, trade.exitReason());
                    changed = true;
                } else if (PaperAccount.timeStopDue(position, settings, today)) {
                    account.markTimeStopChecked(group, position.symbol());
                    log.info("Paper trading {} time-stop check for {}: not losing, keep holding", group.label(),
                            position.symbol());
                    changed = true;
                }
            }
        }
        if (changed) {
            writeReport(today);
        }
    }

    // ---- 收盤 ----

    /**
     * 當日收盤：日 K → 盤後報價的基準（當日正常時段收盤）→ 前一交易日收盤；都沒有時 closeDay 用平均成本。
     *
     * @param bars 這一次收盤處理抓過的日 K（兩組持有同一檔時只抓一次）
     */
    private Map<String, BigDecimal> closes(PaperGroup group, LocalDate today, Instant now,
                                           Map<String, List<DailyBar>> bars) {
        Map<String, BigDecimal> closes = new HashMap<>();
        for (Position position : account.positions(group)) {
            String symbol = position.symbol();
            List<DailyBar> daily = bars.computeIfAbsent(symbol, key -> yahooChartApi.getDailyBars(key, now, true));
            BigDecimal close = Optional.ofNullable(barOn(daily, today))
                    .map(DailyBar::close)
                    .or(() -> yahooChartApi.getQuote(symbol, now)
                            .filter(quote -> quote.session() == MarketSession.POST)
                            .filter(quote -> today.equals(quote.sessionDate()))
                            .map(ExtendedHoursQuote::referencePrice))
                    .or(() -> volatilityService.get(symbol).map(VolatilityStats::lastClose))
                    .orElse(null);
            if (close == null) {
                log.warn("Paper trading: no close for {} on {}; using the average cost", symbol, today);
            } else {
                closes.put(symbol, close);
            }
        }
        return closes;
    }

    private void countSkip(PaperGroup group, SkipReason reason, LocalDate date) {
        if (!date.equals(skipDate)) {
            skipDate = date;
            skips.clear();
        }
        skips.computeIfAbsent(group, ignored -> new EnumMap<>(SkipReason.class)).merge(reason, 1, Integer::sum);
    }

    /** 今天各原因的略過次數，依檢查順序。 */
    private Map<SkipReason, Integer> skipsOf(PaperGroup group, LocalDate date) {
        Map<SkipReason, Integer> counts = new EnumMap<>(SkipReason.class);
        if (date.equals(skipDate)) {
            counts.putAll(skips.getOrDefault(group, Map.of()));
        }
        return counts;
    }

    /** 「⚠️ 設定檔第一組有誤（停利 % 與停利 ×ATR 都有填），沿用 12/01 的設定」 */
    private List<String> settingsWarnings() {
        List<String> warnings = new ArrayList<>();
        for (PaperGroup group : PaperGroup.values()) {
            String error = invalid.get(group);
            if (error == null) {
                continue;
            }
            LocalDate since = null;
            List<SettingsSnapshot> snapshots = account.snapshots();
            for (int i = snapshots.size() - 1; i >= 0; i--) {
                if (!snapshots.get(i).settings().get(group).equals(effective.get(group))) {
                    break;
                }
                since = snapshots.get(i).date();
            }
            warnings.add("⚠️ 設定檔" + group.label() + "有誤（" + error + "），沿用 "
                    + (since == null ? "內建預設值" : MONTH_DAY.format(since) + " 的設定"));
        }
        return warnings;
    }

    // ---- 報表 ----

    /** 用記憶體中的完整帳戶重寫報表的所有工作表；寫入失敗只記 log。 */
    private void writeReport(LocalDate today) {
        try {
            writer.update(reportFile, today, PaperTradingReport.updates(account, today, effective,
                    new PaperTradingReport.Market() {
                        @Override
                        public BigDecimal atr(String symbol) {
                            return PaperTradingScheduler.this.atr(symbol);
                        }

                        @Override
                        public EarningsEvent nextEarnings(String symbol) {
                            return nextUnpublished(symbol, today);
                        }
                    }));
        } catch (Exception e) {
            log.warn("Cannot write paper trading report {}: {}", reportFile.toAbsolutePath(), e.toString());
        }
    }

    // ---- 資料 ----

    private Set<String> heldSymbols() {
        Set<String> symbols = new LinkedHashSet<>();
        if (account != null) {
            for (PaperGroup group : PaperGroup.values()) {
                account.positions(group).forEach(position -> symbols.add(position.symbol()));
            }
        }
        return Set.copyOf(symbols);
    }

    private BigDecimal atr(String symbol) {
        return volatilityService.get(symbol).map(VolatilityStats::atr).orElse(null);
    }

    private List<EarningsEvent> earningsOf(String symbol, LocalDate from) {
        return earningsCalendar.between(from, from.plusYears(1)).stream()
                .filter(event -> event.symbol().equalsIgnoreCase(symbol))
                .toList();
    }

    /** 成交日當天或之後最近的財報日；查不到時為 null（當作沒有財報）。 */
    private LocalDate nextEarningsOnOrAfter(String symbol, LocalDate date) {
        return earningsOf(symbol, date).stream()
                .map(EarningsEvent::date)
                .filter(day -> !day.isBefore(date))
                .min(Comparator.naturalOrder())
                .orElse(null);
    }

    private EarningsEvent nextUnpublished(String symbol, LocalDate today) {
        return PaperAccount.nextUnpublished(earningsOf(symbol, today), today);
    }

    private static DailyBar barOn(List<DailyBar> bars, LocalDate date) {
        return bars.stream().filter(bar -> bar.date().equals(date)).findFirst().orElse(null);
    }

    private static DailyBar lastBarOnOrBefore(List<DailyBar> bars, LocalDate date) {
        DailyBar result = null;
        for (DailyBar bar : bars) {
            if (!bar.date().isAfter(date)) {
                result = bar;
            }
        }
        return result;
    }

    private static Map<PaperGroup, PaperSettings> defaults() {
        Map<PaperGroup, PaperSettings> defaults = new EnumMap<>(PaperGroup.class);
        for (PaperGroup group : PaperGroup.values()) {
            defaults.put(group, PaperSettings.defaults(group));
        }
        return defaults;
    }

    private static LocalDate today(Instant now) {
        return now.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
    }

    private static LocalDateTime newYork(Instant instant) {
        return instant.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDateTime().truncatedTo(ChronoUnit.SECONDS);
    }

    // ---- 測試用 ----

    /** 目前的帳戶；還沒開戶時為 null。 */
    PaperAccount account() {
        synchronized (lock) {
            return account;
        }
    }

    /** 目前生效的設定。 */
    Map<PaperGroup, PaperSettings> effectiveSettings() {
        synchronized (lock) {
            return new EnumMap<>(effective);
        }
    }

    Path reportFile() {
        return reportFile;
    }
}
