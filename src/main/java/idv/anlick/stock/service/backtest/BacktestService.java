package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.service.PaperGroup;
import idv.anlick.stock.service.PaperSettings;
import idv.anlick.stock.service.PaperSettingsReader;
import idv.anlick.stock.service.TradeSignal;
import idv.anlick.stock.service.TradingCalendar;
import idv.anlick.stock.service.backtest.BacktestEngine.PeriodRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 回測的流程：檢查參數與設定檔 → 抓日 K（快取）→ 查歷史財報（快取）→ 每段期間跑兩組與兩個對照組 → 寫報表。
 * 只會新增 reports/backtest-&lt;時間&gt;.xlsx 與 cache-dir 底下的快取，不讀寫其他報表，不發 Telegram。
 */
public final class BacktestService {

    private static final Logger log = LoggerFactory.getLogger(BacktestService.class);

    static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    static final LocalTime DAY_COMPLETE = LocalTime.of(16, 30);
    /** 便宜區（CheapZone.FALLBACK_MA）與觀察買點（MA50）的最低需求。 */
    static final int MIN_BARS = 50;
    /** 第一根日 K 比抓取起日晚這麼多天以上，才算「期間中才上市」。 */
    static final int LATE_LISTING_DAYS = 7;
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final BacktestParams params;
    private final SymbolScopes scopes;
    private final BarCache.Source barSource;
    private final EarningsHistory.Source earningsSource;
    private final EarningsHistory.Sleeper sleeper;
    private final Clock clock;

    public BacktestService(BacktestParams params, SymbolScopes scopes, BarCache.Source barSource,
                           EarningsHistory.Source earningsSource, EarningsHistory.Sleeper sleeper, Clock clock) {
        this.params = params;
        this.scopes = scopes;
        this.barSource = barSource;
        this.earningsSource = earningsSource;
        this.sleeper = sleeper;
        this.clock = clock;
    }

    /** 最後一個完整交易日：今天（美東）是交易日而且已過 16:30 → 今天；否則是今天之前最近的交易日。 */
    public static LocalDate lastCompleteTradingDay(Clock clock) {
        ZonedDateTime now = clock.instant().atZone(ExtendedHoursQuote.NEW_YORK);
        LocalDate today = now.toLocalDate();
        return TradingCalendar.isTradingDay(today) && !now.toLocalTime().isBefore(DAY_COMPLETE)
                ? today : TradingCalendar.previous(today);
    }

    /**
     * 跑完整個回測並寫出報表。
     *
     * @return 報表檔
     * @throws BacktestException 參數錯、設定檔有誤、抓不到任何日 K（不產生報表）
     */
    public Path run() throws BacktestException, IOException, InterruptedException {
        ZonedDateTime nowNewYork = clock.instant().atZone(ExtendedHoursQuote.NEW_YORK);
        LocalDate lastComplete = lastCompleteTradingDay(clock);
        List<String> notes = new ArrayList<>();
        List<String> dataNotes = new ArrayList<>();

        // ---- 參數 ----
        BigDecimal capital = capital();
        List<Period> periods = new ArrayList<>();
        List<String> endNotes = new ArrayList<>();
        periods.add(period(Period.TUNING, "tuning", params.tuningStart(), params.tuningEnd(), lastComplete,
                endNotes));
        if (!blank(params.validationStart())) {
            periods.add(period(Period.VALIDATION, "validation", params.validationStart(), params.validationEnd(),
                    lastComplete, endNotes));
        }

        // ---- 規則 ----
        Map<PaperGroup, PaperSettings> settings = settings(notes);
        String settingsSource = Files.exists(params.settingsFile())
                ? params.settingsFile().toAbsolutePath().toString() : BacktestReport.BUILT_IN;

        // ---- 日 K ----
        Set<String> list = scopes.all();
        if (list.isEmpty()) {
            throw new BacktestException("觀察清單是空的，沒有可以回測的代號（" + scopes.source() + "）");
        }
        String benchmark = params.benchmark().strip().toUpperCase(Locale.ROOT);
        LocalDate needStart = periods.stream().map(Period::configuredStart).min(LocalDate::compareTo).orElseThrow()
                .minusDays(params.warmupCalendarDays());
        BarCache cache = new BarCache(barSource, params.cacheDir());
        Map<String, BarSeries> series = new LinkedHashMap<>();
        Set<String> toLoad = new TreeSet<>(list);
        toLoad.add(benchmark);
        for (String symbol : toLoad) {
            BarCache.Loaded loaded = cache.load(symbol, needStart, lastComplete);
            if (loaded.note() != null) {
                dataNotes.add(loaded.note());
            }
            if (loaded.failed()) {
                continue;
            }
            BarSeries bars = new BarSeries(symbol, loaded.bars());
            series.put(symbol, bars);
            log.info("Backtest daily bars for {}: {} bar(s), {} ~ {}", symbol, bars.bars().size(), bars.first(),
                    bars.last());
            if (bars.first().isAfter(needStart.plusDays(LATE_LISTING_DAYS))) {
                dataNotes.add(symbol + "：第一根日 K 是 " + bars.first() + "（抓取起日 " + needStart
                        + " 之後才有資料，各規則在資料量夠了之後才會觸發）");
            }
        }
        if (list.stream().noneMatch(series::containsKey)) {
            throw new BacktestException("所有代號都抓不到日 K（" + String.join("、", list) + "），沒有產生報表");
        }
        MarketData market = new MarketData(series);

        // ---- 財報 ----
        List<String> earningsSymbols = list.stream().filter(series::containsKey).toList();
        EarningsBook earnings;
        if (!params.finnhubKey()) {
            earnings = EarningsBook.EMPTY;
            notes.add("沒有設定 FINNHUB_API_KEY（.env.local），不查歷史財報：全部當作沒有財報資料，"
                    + "財報將至、財報前出場、強度的財報扣分都不會發生");
            log.warn("Backtest: FINNHUB_API_KEY is not set; running without earnings dates");
        } else {
            EarningsHistory history = new EarningsHistory(earningsSource, sleeper, params.cacheDir(),
                    params.finnhubPause(), params.finnhubRetryDelay());
            earnings = history.load(earningsSymbols, needStart.getYear(), lastComplete.getYear() + 1,
                    nowNewYork.getYear());
        }

        // ---- 每段期間 ----
        List<Summary> summaries = new ArrayList<>();
        List<TradeRow> trades = new ArrayList<>();
        List<BacktestReport.NavLine> navLines = new ArrayList<>();
        List<BacktestReport.SkipLine> skipLines = new ArrayList<>();
        Map<String, Map<String, String>> skippedBySymbol = new LinkedHashMap<>();
        BigDecimal feeRate = settings.get(PaperGroup.FIRST).feeRate();
        for (Period period : periods) {
            Set<String> active = new TreeSet<>();
            for (String symbol : list) {
                BarSeries bars = series.get(symbol);
                if (bars == null) {
                    skippedBySymbol.computeIfAbsent(symbol, key -> new LinkedHashMap<>())
                            .put(period.name(), "抓不到日 K");
                    continue;
                }
                int count = bars.countOnOrBefore(period.end());
                if (count < MIN_BARS) {
                    String reason = "資料不足（" + count + " 根）";
                    skippedBySymbol.computeIfAbsent(symbol, key -> new LinkedHashMap<>()).put(period.name(), reason);
                    dataNotes.add(symbol + "：" + period.name() + "略過，" + reason);
                    log.warn("Backtest {}: skipping {} ({})", period.name(), symbol, reason);
                    continue;
                }
                active.add(symbol);
            }
            MarketSignals signals = new MarketSignals(market, earnings, params.rules(),
                    restrict(scopes.cheapZone(), active), restrict(scopes.close(), active),
                    restrict(scopes.candidate(), active));
            PeriodRun run = new BacktestEngine(period, capital, settings, market, earnings, signals).run();
            trades.addAll(run.rows());
            for (PaperGroup group : PaperGroup.values()) {
                summaries.add(Summary.ofStrategy(period, group.label(), run.capital(), run.navs().get(group),
                        run.rows().stream().filter(row -> row.group().equals(group.label())).toList()));
                skipLines.add(new BacktestReport.SkipLine(period.name(), group.label(), run.skips().get(group)));
                log.info("Backtest {} {} done", period.name(), group.label());
            }

            BuyAndHold spy = null;
            BarSeries spyBars = series.get(benchmark);
            if (spyBars != null && spyBars.firstBetween(period.start(), period.end()) != null) {
                spy = BuyAndHold.run(period, capital, feeRate, List.of(benchmark), market);
                summaries.add(Summary.ofBenchmark(period, Summary.SPY_GROUP, spy));
                calendarMismatch(period, spyBars, notes);
            } else {
                summaries.add(Summary.empty(period, Summary.SPY_GROUP));
                notes.add(benchmark + " 在" + period.name() + "抓不到日 K，「" + Summary.SPY_GROUP + "」留空");
            }
            BuyAndHold equal = BuyAndHold.run(period, capital, feeRate, List.copyOf(active), market);
            summaries.add(Summary.ofBenchmark(period, Summary.EQUAL_WEIGHT_GROUP, equal));
            for (int i = 0; i < period.days().size(); i++) {
                navLines.add(new BacktestReport.NavLine(period.days().get(i), period.name(), capital,
                        run.navs().get(PaperGroup.FIRST).get(i), run.navs().get(PaperGroup.SECOND).get(i),
                        spy == null ? null : spy.navs().get(i), equal.navs().get(i)));
            }
            calendarCoverage(period, notes);
            log.info("Backtest {} {} ~ {} finished: {} symbol(s)", period.name(), period.start(), period.end(),
                    active.size());
        }

        for (Summary summary : summaries) {
            if (summary.capital() != null && !summary.balanced()) {
                log.warn("Backtest {} {}: the books do not balance", summary.period(), summary.group());
            }
        }

        // ---- 說明 ----
        List<String> explanation = new ArrayList<>(BacktestReport.approximationNotes());
        explanation.addAll(BacktestReport.dataNotes());
        explanation.addAll(dataNotes);
        explanation.add(BacktestReport.EARNINGS_HINDSIGHT);
        if (params.finnhubKey()) {
            LocalDate from = periods.stream().map(Period::start).min(LocalDate::compareTo).orElseThrow();
            LocalDate to = periods.stream().map(Period::end).max(LocalDate::compareTo).orElseThrow();
            for (String symbol : earningsSymbols) {
                explanation.addAll(earnings.gaps(symbol, from, to));
            }
        }
        explanation.addAll(notes);
        explanation.addAll(endNotes);
        explanation.addAll(BacktestReport.closingNotes());
        if (!settings.get(PaperGroup.FIRST).feeRate().equals(settings.get(PaperGroup.SECOND).feeRate())) {
            explanation.add("兩組的手續費率不同，對照組用第一組的手續費率 "
                    + settings.get(PaperGroup.FIRST).feeRate().movePointRight(2).stripTrailingZeros().toPlainString()
                    + "%");
        }

        // ---- 報表 ----
        List<BacktestReport.SymbolLine> symbolLines = new ArrayList<>();
        for (String symbol : list) {
            BarSeries bars = series.get(symbol);
            Map<String, String> skipped = skippedBySymbol.getOrDefault(symbol, Map.of());
            symbolLines.add(new BacktestReport.SymbolLine(symbol, scopes.sourcesOf(symbol),
                    bars == null ? null : bars.first(), bars == null ? null : bars.last(),
                    skipped.isEmpty() ? null : String.join("；", skipped.entrySet().stream()
                            .map(entry -> entry.getKey() + "：" + entry.getValue()).toList())));
        }
        BacktestReport.Content content = new BacktestReport.Content(summaries, trades, navLines, skipLines,
                settings, settingsSource, capital, periods, params, benchmark,
                nowNewYork.toLocalDateTime(), nowNewYork.withZoneSameInstant(TAIPEI).toLocalDateTime(),
                scopes.source(), symbolLines, explanation);
        Path file = reportFile(nowNewYork);
        BacktestReport.write(file, content);
        return file;
    }

    // ---- 參數 ----

    private BigDecimal capital() throws BacktestException {
        try {
            BigDecimal capital = new BigDecimal(params.initialCapital().strip());
            if (capital.signum() > 0) {
                return capital;
            }
        } catch (RuntimeException ignored) {
            // 下面統一回報
        }
        throw new BacktestException("參數 stock.backtest.initial-capital 有誤（" + params.initialCapital()
                + "），要填大於 0 的金額");
    }

    private static Period period(String name, String key, String startText, String endText, LocalDate lastComplete,
                                 List<String> endNotes) throws BacktestException {
        LocalDate start = date(key + "-start", startText);
        if (start == null) {
            throw new BacktestException("參數 stock.backtest." + key + "-start 不能空白");
        }
        LocalDate configuredEnd = date(key + "-end", endText);
        LocalDate end = configuredEnd == null ? lastComplete : configuredEnd;
        if (start.isAfter(end)) {
            throw new BacktestException(name + "的起日 " + start + " 晚於迄日 " + end + "（參數 stock.backtest."
                    + key + "-start / " + key + "-end）");
        }
        if (end.isAfter(lastComplete)) {
            endNotes.add(name + "的迄日設定是 " + end + "，晚於最後一個完整交易日，改用 " + lastComplete);
            log.info("Backtest {}: end {} is after the last complete trading day; using {}", name, end, lastComplete);
            end = lastComplete;
        }
        if (start.isAfter(end)) {
            throw new BacktestException(name + "的起日 " + start + " 晚於最後一個完整交易日 " + lastComplete
                    + "（參數 stock.backtest." + key + "-start）");
        }
        Period period = Period.of(name, start, end);
        if (period.days().isEmpty()) {
            throw new BacktestException(name + " " + start + "～" + end + " 之間沒有交易日");
        }
        return period;
    }

    private static LocalDate date(String key, String text) throws BacktestException {
        if (blank(text)) {
            return null;
        }
        try {
            return LocalDate.parse(text.strip());
        } catch (DateTimeParseException e) {
            throw new BacktestException("參數 stock.backtest." + key + " 的日期格式有誤（" + text
                    + "），要寫成 YYYY-MM-DD");
        }
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    /** 讀設定檔（只讀）：不存在 → 內建預設值；任一組無效 → 不能跑。 */
    private Map<PaperGroup, PaperSettings> settings(List<String> notes) throws BacktestException {
        Map<PaperGroup, PaperSettings> settings = new EnumMap<>(PaperGroup.class);
        Path file = params.settingsFile();
        if (!Files.exists(file)) {
            log.warn("Backtest: settings file {} not found; using the built-in defaults", file.toAbsolutePath());
            notes.add("找不到設定檔 " + file.toAbsolutePath() + "，兩組都用內建預設值");
            for (PaperGroup group : PaperGroup.values()) {
                settings.put(group, PaperSettings.defaults(group));
            }
        } else {
            PaperSettingsReader.Result result;
            try {
                result = PaperSettingsReader.read(file);
            } catch (Exception e) {
                throw new BacktestException("讀不到設定檔 " + file.toAbsolutePath() + "（" + e.getMessage() + "）");
            }
            for (PaperGroup group : PaperGroup.values()) {
                PaperSettingsReader.Parsed parsed = result.groups().get(group);
                if (!parsed.valid()) {
                    throw new BacktestException("設定檔" + group.label() + "有誤（" + parsed.error() + "）："
                            + file.toAbsolutePath());
                }
                settings.put(group, parsed.settings());
            }
            result.warnings().forEach(warning -> notes.add("設定檔提醒：" + warning));
        }
        for (PaperGroup group : PaperGroup.values()) {
            if (settings.get(group).sources().contains(TradeSignal.PRICE_TARGET)) {
                notes.add(group.label() + "的訊號來源有「" + TradeSignal.PRICE_TARGET
                        + "」：價位是現在填的，沒有歷史資料，這個來源不回測");
            }
        }
        return settings;
    }

    private static Set<String> restrict(Set<String> scope, Set<String> active) {
        Set<String> result = new LinkedHashSet<>(scope);
        result.retainAll(active);
        return result;
    }

    // ---- 交易日曆 ----

    /** 期間內 TradingCalendar 的交易日和 SPY 日 K 的日期不一致時，列出多出的日期。 */
    private static void calendarMismatch(Period period, BarSeries spy, List<String> notes) {
        Set<LocalDate> calendar = new TreeSet<>(period.days());
        Set<LocalDate> bars = new TreeSet<>(spy.datesBetween(period.start(), period.end()));
        Set<LocalDate> missingBars = new TreeSet<>(calendar);
        missingBars.removeAll(bars);
        Set<LocalDate> extraBars = new TreeSet<>(bars);
        extraBars.removeAll(calendar);
        if (!missingBars.isEmpty()) {
            notes.add(period.name() + "：交易日曆是交易日、但 " + spy.symbol() + " 沒有日 K 的日期："
                    + join(missingBars));
            log.warn("Backtest {}: trading days without {} bars: {}", period.name(), spy.symbol(), missingBars);
        }
        if (!extraBars.isEmpty()) {
            notes.add(period.name() + "：" + spy.symbol() + " 有日 K、但交易日曆不是交易日的日期：" + join(extraBars));
            log.warn("Backtest {}: {} bars on non-trading days: {}", period.name(), spy.symbol(), extraBars);
        }
    }

    /** 期間超出 TradingCalendar 涵蓋的年份時，寫出哪一段只排除週末。 */
    private static void calendarCoverage(Period period, List<String> notes) {
        LocalDate start = period.start();
        LocalDate end = period.end();
        if (start.getYear() < TradingCalendar.FIRST_COVERED_YEAR) {
            LocalDate to = end.getYear() < TradingCalendar.FIRST_COVERED_YEAR ? end
                    : LocalDate.of(TradingCalendar.FIRST_COVERED_YEAR - 1, 12, 31);
            notes.add(period.name() + " " + start + "～" + to + "：這段期間的休市日沒有涵蓋，只排除週末（交易日曆只有 "
                    + TradingCalendar.FIRST_COVERED_YEAR + "～" + TradingCalendar.LAST_COVERED_YEAR + " 年）");
        }
        if (end.getYear() > TradingCalendar.LAST_COVERED_YEAR) {
            LocalDate from = start.getYear() > TradingCalendar.LAST_COVERED_YEAR ? start
                    : LocalDate.of(TradingCalendar.LAST_COVERED_YEAR + 1, 1, 1);
            notes.add(period.name() + " " + from + "～" + end + "：這段期間的休市日沒有涵蓋，只排除週末（交易日曆只有 "
                    + TradingCalendar.FIRST_COVERED_YEAR + "～" + TradingCalendar.LAST_COVERED_YEAR + " 年）");
        }
    }

    private static String join(Set<LocalDate> dates) {
        return String.join("、", dates.stream().map(LocalDate::toString).toList());
    }

    // ---- 報表檔名 ----

    /** reports/backtest-&lt;台北時間 yyyyMMdd-HHmmss&gt;.xlsx；同名檔已存在時加 -2、-3。 */
    private Path reportFile(ZonedDateTime now) throws IOException {
        Files.createDirectories(params.reportDir());
        String base = "backtest-" + FILE_TIME.format(now.withZoneSameInstant(TAIPEI));
        Path file = params.reportDir().resolve(base + ".xlsx");
        for (int n = 2; Files.exists(file); n++) {
            file = params.reportDir().resolve(base + "-" + n + ".xlsx");
        }
        return file;
    }
}
