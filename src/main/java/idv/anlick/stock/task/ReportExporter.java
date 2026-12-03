package idv.anlick.stock.task;

import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MacroEvent;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.model.SessionSummary;
import idv.anlick.stock.model.VolatilityStats;
import idv.anlick.stock.service.CheapZone;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.ExcelReportWriter.CellHighlight;
import idv.anlick.stock.service.ExcelReportWriter.Column;
import idv.anlick.stock.service.ExcelReportWriter.HeaderNote;
import idv.anlick.stock.service.ExcelReportWriter.Highlight;
import idv.anlick.stock.service.ExcelReportWriter.SheetData;
import idv.anlick.stock.service.ExcelReportWriter.SheetUpdate;
import idv.anlick.stock.service.ExcelReportWriter.Type;
import idv.anlick.stock.service.VolatilityService.CorrelationGroup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 每日簡報、盤前 / 盤後摘要、收盤後持股快照除了 Telegram，也累積寫進 Excel（預設 reports/ 資料夾），方便事後篩選、比較。
 * 同一天重跑會取代當天的資料；寫入失敗只記 log，不影響 Telegram 訊息。
 */
@Component
public class ReportExporter {

    private static final Logger log = LoggerFactory.getLogger(ReportExporter.class);

    static final String VOLATILITY_SHEET = "波動度";
    static final String EARNINGS_SHEET = "財報";
    static final String MACRO_SHEET = "總經";
    static final String CORRELATION_SHEET = "相關性";
    static final String CHEAP_ZONE_SHEET = "便宜區";
    static final String PRE_MARKET_SHEET = "盤前摘要";
    static final String POST_MARKET_SHEET = "盤後摘要";
    static final String HOLDINGS_SHEET = "持股";
    static final String TOTAL_SHEET = "合計";

    /** 持有中的標的：「持有」欄打勾，整列塗草綠色。 */
    static final String HELD_MARK = "✓";
    static final String HELD_COLOR = "92D050";

    /** 便宜區的 MA20 < MA50（均線偏空）：只有 MA20 那一格塗淺綠色。只是顯示上的提示，不是買賣訊號。 */
    static final String BEARISH_MA_COLOR = "C6EFCE";
    static final String BEARISH_MA_NOTE = """
            綠色 = MA20 < MA50（均線偏空，可能繼續跌），不是買進訊號。
            現價若也低於 MA20，就是 現價 < MA20 < MA50。
            買進價位請參考同一列的「便宜價」。""";

    /** 欄號：「代號」在波動度、便宜區兩個工作表的位置相同。 */
    private static final int SYMBOL = 1;
    private static final int VOLATILITY_MA50 = 13;
    private static final int CHEAP_ZONE_MA20 = 9;
    private static final int CHEAP_ZONE_MA50 = 10;

    private final ExcelReportWriter writer;
    private final boolean enabled;
    private final Path briefingFile;
    private final Path preMarketFile;
    private final Path postMarketFile;
    private final Path holdingsFile;

    @org.springframework.beans.factory.annotation.Autowired
    public ReportExporter(
            ExcelReportWriter writer,
            @Value("${stock.report.enabled:true}") boolean enabled,
            @Value("${stock.report.dir:./reports}") String dir,
            @Value("${stock.report.briefing-file:daily-briefing.xlsx}") String briefingFile,
            @Value("${stock.report.premarket-file:premarket-summary.xlsx}") String preMarketFile,
            @Value("${stock.report.postmarket-file:postmarket-summary.xlsx}") String postMarketFile,
            @Value("${stock.report.holdings-file:holdings-snapshot.xlsx}") String holdingsFile) {
        this.writer = writer;
        this.enabled = enabled;
        this.briefingFile = Path.of(dir).resolve(briefingFile);
        this.preMarketFile = Path.of(dir).resolve(preMarketFile);
        this.postMarketFile = Path.of(dir).resolve(postMarketFile);
        this.holdingsFile = Path.of(dir).resolve(holdingsFile);
    }

    /** 測試用：其餘檔名用預設值。 */
    ReportExporter(ExcelReportWriter writer, boolean enabled, String dir,
                   String briefingFile, String preMarketFile) {
        this(writer, enabled, dir, briefingFile, preMarketFile,
                "postmarket-summary.xlsx", "holdings-snapshot.xlsx");
    }

    /**
     * 每日簡報的資料；movingAverages 為大寫代號 → [MA20, MA50]（缺資料的元素為 null；便宜區的 MA50 也用這一份），
     * cheapZone 為 stock-symbols.txt 與 portfolio-now.xlsx 標的的便宜區讀數（不論是否在便宜區），
     * cheapZoneCauses 為在便宜區的大寫代號 → 成因分類，held 為 portfolio-now.xlsx 持有中的大寫代號（波動度工作表上色用）。
     */
    record Briefing(LocalDate date,
                    List<EarningsEvent> earnings,
                    List<MacroEvent> macroEvents,
                    List<VolatilityStats> stats,
                    List<String> missingStats,
                    Map<String, BigDecimal[]> movingAverages,
                    List<CorrelationGroup> correlationGroups,
                    BigDecimal minDollarVolume,
                    List<CheapZone.Reading> cheapZone,
                    Map<String, String> cheapZoneCauses,
                    Set<String> held) {
    }

    /** @return 實際寫入的檔案；停用或寫入失敗時為 null */
    Path exportBriefing(Briefing briefing) {
        if (!enabled) {
            return null;
        }
        try {
            Path written = writer.update(briefingFile, briefing.date(), briefingUpdates(briefing));
            log.info("Daily briefing for {} written to {}", briefing.date(), written.toAbsolutePath());
            return written;
        } catch (Exception e) {
            log.warn("Cannot write daily briefing to {}: {}", briefingFile.toAbsolutePath(), e.toString());
            return null;
        }
    }

    /**
     * 盤前摘要寫進 premarket-summary.xlsx，盤後摘要寫進 postmarket-summary.xlsx。
     *
     * @param held portfolio-now.xlsx 持有中的大寫代號，這些列塗草綠色
     */
    void exportSessionSummary(SessionSummary summary, Set<String> held) {
        if (!enabled || !summary.session().isExtendedHours()) {
            return;
        }
        Path file = summary.session() == MarketSession.PRE ? preMarketFile : postMarketFile;
        try {
            Path written = writer.write(file, summary.sessionDate(), List.of(sessionSheet(summary, held)));
            log.info("{} summary for {} written to {}", summary.session(), summary.sessionDate(),
                    written.toAbsolutePath());
        } catch (Exception e) {
            log.warn("Cannot write {} summary to {}: {}", summary.session(), file.toAbsolutePath(), e.toString());
        }
    }

    /** 每日收盤後的持股快照（持股、合計兩個工作表）。 */
    void exportHoldings(LocalDate date, List<HoldingSnapshot> holdings) {
        if (!enabled || holdings.isEmpty()) {
            return;
        }
        try {
            Path written = writer.write(holdingsFile, date, holdingsSheets(date, holdings));
            log.info("Holdings snapshot for {} written to {}", date, written.toAbsolutePath());
        } catch (Exception e) {
            log.warn("Cannot write holdings snapshot to {}: {}", holdingsFile.toAbsolutePath(), e.toString());
        }
    }

    /**
     * 一檔持股在收盤時的狀況；收盤價或 ATR 缺資料時對應欄位為 null。
     *
     * @param stopLine       平均成本 − stop-atr × ATR（與持股停損提醒相同的算法）
     * @param takeProfitLine 平均成本 + take-profit-atr × ATR
     */
    record HoldingSnapshot(String symbol, BigDecimal shares, BigDecimal averageCost,
                           BigDecimal close, BigDecimal previousClose, BigDecimal atr,
                           BigDecimal stopLine, BigDecimal takeProfitLine,
                           BigDecimal ma20, BigDecimal ma50, EarningsEvent nextEarnings) {

        BigDecimal marketValue() {
            return close == null ? null : close.multiply(shares);
        }

        BigDecimal costBasis() {
            return averageCost.multiply(shares);
        }
    }

    static List<SheetData> holdingsSheets(LocalDate date, List<HoldingSnapshot> holdings) {
        BigDecimal totalValue = BigDecimal.ZERO;
        BigDecimal totalCost = BigDecimal.ZERO;
        BigDecimal dayChange = BigDecimal.ZERO;
        boolean complete = true;
        for (HoldingSnapshot holding : holdings) {
            if (holding.marketValue() == null) {
                complete = false;
                continue;
            }
            totalValue = totalValue.add(holding.marketValue());
            totalCost = totalCost.add(holding.costBasis());
            if (holding.previousClose() != null) {
                dayChange = dayChange.add(holding.close().subtract(holding.previousClose())
                        .multiply(holding.shares()));
            }
        }

        List<List<Object>> rows = new ArrayList<>();
        for (HoldingSnapshot h : holdings.stream().sorted(Comparator.comparing(HoldingSnapshot::symbol)).toList()) {
            BigDecimal value = h.marketValue();
            BigDecimal pnl = value == null ? null : value.subtract(h.costBasis());
            boolean hasAtr = h.atr() != null && h.atr().signum() > 0;
            rows.add(row(date, h.symbol(), h.shares(), h.averageCost(), h.close(),
                    ratio(h.close(), h.previousClose()),
                    value, h.costBasis(), pnl, ratio(h.close(), h.averageCost()),
                    value == null || totalValue.signum() == 0 ? null
                            : value.divide(totalValue, MathContext.DECIMAL64),
                    h.atr(), h.stopLine(),
                    hasAtr && h.close() != null && h.stopLine() != null
                            ? h.close().subtract(h.stopLine()).divide(h.atr(), MathContext.DECIMAL64) : null,
                    h.takeProfitLine(),
                    hasAtr && h.close() != null && h.takeProfitLine() != null
                            ? h.takeProfitLine().subtract(h.close()).divide(h.atr(), MathContext.DECIMAL64) : null,
                    h.ma20(), h.ma50(), trend(h.close(), h.ma20(), h.ma50()),
                    h.nextEarnings() == null ? null : h.nextEarnings().date(),
                    h.nextEarnings() == null ? null : ChronoUnit.DAYS.between(date, h.nextEarnings().date()),
                    h.close() == null ? "無今日收盤" : null));
        }

        List<List<Object>> total = List.of(row(date, holdings.size(), totalValue, totalCost,
                totalValue.subtract(totalCost),
                totalCost.signum() == 0 ? null
                        : totalValue.subtract(totalCost).divide(totalCost, MathContext.DECIMAL64),
                dayChange, complete ? null : "部分持股沒有今日收盤，未計入"));

        return List.of(
                new SheetData(HOLDINGS_SHEET, List.of(
                        new Column("日期", Type.DATE), new Column("代號", Type.TEXT, 8),
                        new Column("持有股數", Type.DECIMAL, 10), new Column("平均成本", Type.DECIMAL),
                        new Column("收盤", Type.DECIMAL), new Column("當日漲跌", Type.PERCENT),
                        new Column("市值", Type.MONEY, 14), new Column("成本", Type.MONEY, 14),
                        new Column("未實現損益", Type.MONEY, 14), new Column("報酬率", Type.PERCENT),
                        new Column("權重", Type.PERCENT, 9), new Column("ATR", Type.DECIMAL),
                        new Column("停損線", Type.DECIMAL), new Column("距停損（×ATR）", Type.DECIMAL1, 14),
                        new Column("停利線", Type.DECIMAL), new Column("距停利（×ATR）", Type.DECIMAL1, 14),
                        new Column("MA20", Type.DECIMAL), new Column("MA50", Type.DECIMAL),
                        new Column("趨勢", Type.TEXT, 8), new Column("下次財報", Type.DATE),
                        new Column("財報剩餘天數", Type.INTEGER, 12), new Column("備註", Type.TEXT, 12)), rows),
                new SheetData(TOTAL_SHEET, List.of(
                        new Column("日期", Type.DATE), new Column("持股檔數", Type.INTEGER, 10),
                        new Column("總市值", Type.MONEY, 14), new Column("總成本", Type.MONEY, 14),
                        new Column("未實現損益", Type.MONEY, 14), new Column("報酬率", Type.PERCENT),
                        new Column("當日損益", Type.MONEY, 14), new Column("備註", Type.TEXT, 24)), total));
    }

    /** a ÷ b − 1；缺資料時為 null。 */
    private static BigDecimal ratio(BigDecimal a, BigDecimal b) {
        if (a == null || b == null || b.signum() <= 0) {
            return null;
        }
        return a.divide(b, MathContext.DECIMAL64).subtract(BigDecimal.ONE);
    }

    /**
     * 每個工作表以當天的資料取代同一天的列；便宜區舊列空白的 MA50 另外用波動度「同日期、同代號」的 MA50 補上
     * （便宜區後來才加 MA50 欄）。波動度排在便宜區前面，兩者在同一次寫入讀到，所以一定是同一個來源檔
     * （包括原檔被鎖住而改存的備用檔）。
     */
    static List<SheetUpdate> briefingUpdates(Briefing briefing) {
        Map<String, Number> volatilityMa50 = new HashMap<>();
        List<SheetUpdate> updates = new ArrayList<>();
        for (SheetData data : briefingSheets(briefing)) {
            SheetUpdate update = SheetUpdate.replaceDay(briefing.date(), data);
            updates.add(switch (data.name()) {
                case VOLATILITY_SHEET -> update.preparedBy(existing -> {
                    for (List<Object> row : existing) {
                        if (row.get(VOLATILITY_MA50) instanceof Number ma50) {
                            volatilityMa50.put(daySymbol(row), ma50);
                        }
                    }
                    return existing;
                });
                case CHEAP_ZONE_SHEET -> update.preparedBy(existing -> {
                    for (List<Object> row : existing) {
                        Object ma50 = row.get(CHEAP_ZONE_MA50);
                        if (ma50 == null || ma50.toString().isBlank()) {
                            row.set(CHEAP_ZONE_MA50, volatilityMa50.get(daySymbol(row)));
                        }
                    }
                    return existing;
                });
                default -> update;
            });
        }
        return updates;
    }

    private static String daySymbol(List<Object> row) {
        return row.get(0) + "|" + String.valueOf(row.get(SYMBOL)).toUpperCase(Locale.ROOT);
    }

    /** MA20 < MA50；任一個缺資料（空白或不是數值）時為 false。用儲存格實際存的 double 比較，不先四捨五入。 */
    private static boolean bearishMa(List<Object> row) {
        return row.get(CHEAP_ZONE_MA20) instanceof Number ma20 && row.get(CHEAP_ZONE_MA50) instanceof Number ma50
                && ma20.doubleValue() < ma50.doubleValue();
    }

    static List<SheetData> briefingSheets(Briefing briefing) {
        LocalDate date = briefing.date();
        Set<String> held = briefing.held() == null ? Set.of() : briefing.held();

        List<List<Object>> volatility = new ArrayList<>();
        briefing.stats().stream()
                .sorted(Comparator.comparing(VolatilityStats::atrPercent).reversed()
                        .thenComparing(VolatilityStats::symbol))
                .forEach(stats -> {
                    BigDecimal[] ma = briefing.movingAverages().getOrDefault(stats.symbol(), new BigDecimal[2]);
                    volatility.add(row(date, stats.symbol(), stats.lastClose(), stats.atr(), stats.atrPercent(),
                            stats.atrPercentile(), volatilityState(stats.atrPercentile()),
                            stats.avgDollarVolume20(), illiquid(stats, briefing.minDollarVolume()),
                            stats.rangeLow(), stats.rangeHigh(),
                            rangePosition(stats.lastClose(), stats.rangeLow(), stats.rangeHigh()),
                            ma[0], ma[1], trend(stats.lastClose(), ma[0], ma[1]), stats.asOf(), null,
                            heldMark(held, stats.symbol())));
                });
        briefing.missingStats().stream().sorted().forEach(symbol -> volatility.add(row(date, symbol,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, "無日 K 資料",
                heldMark(held, symbol))));

        List<List<Object>> earnings = new ArrayList<>();
        for (EarningsEvent event : briefing.earnings()) {
            earnings.add(row(date, event.symbol(), event.date(), event.hourLabel(),
                    ChronoUnit.DAYS.between(date, event.date())));
        }

        List<List<Object>> macro = new ArrayList<>();
        for (MacroEvent event : briefing.macroEvents()) {
            macro.add(row(date, event.date(), event.description(), ChronoUnit.DAYS.between(date, event.date())));
        }

        List<List<Object>> cheapZone = new ArrayList<>();
        List<CheapZone.Reading> readings = briefing.cheapZone() == null ? List.of() : briefing.cheapZone();
        Map<String, String> causes = briefing.cheapZoneCauses() == null ? Map.of() : briefing.cheapZoneCauses();
        readings.stream()
                .sorted(Comparator.comparing((CheapZone.Reading reading) -> reading.zone(),
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Comparator.comparingInt(CheapZone.Reading::conditionsMet).reversed())
                        .thenComparing(CheapZone.Reading::symbol))
                .forEach(r -> {
                    CheapZone.Prices prices = r.prices() == null
                            ? new CheapZone.Prices(null, null, null, null) : r.prices();
                    // 和波動度同一份 MA50
                    BigDecimal ma50 = briefing.movingAverages()
                            .getOrDefault(r.symbol().toUpperCase(Locale.ROOT), new BigDecimal[2])[1];
                    cheapZone.add(row(date, r.symbol(), r.zone() == null ? null : r.zone().label(),
                            causes.get(r.symbol()), r.conditionsMet(), r.close(), r.changeRatio(), r.cheapPrice(), r.cheapDistance(),
                            r.ma20(), ma50, r.atr(), r.ma20Distance(), r.belowMa20() ? "✓" : null, prices.ma20Price(),
                            r.rsi(), r.rsiLow() ? "✓" : null, prices.rsiPrice(),
                            r.yearLow(), r.yearHigh(), r.yearPosition(), r.nearYearLow() ? "✓" : null,
                            prices.yearPrice(), "MA" + r.longMaPeriod(), r.longMa(), r.date()));
                });

        List<List<Object>> correlation = new ArrayList<>();
        List<CorrelationGroup> groups = briefing.correlationGroups() == null ? List.of() : briefing.correlationGroups();
        for (int i = 0; i < groups.size(); i++) {
            CorrelationGroup group = groups.get(i);
            for (String symbol : group.symbols()) {
                correlation.add(row(date, i + 1, symbol, group.averageCorrelation()));
            }
        }

        return List.of(
                new SheetData(VOLATILITY_SHEET, List.of(
                        new Column("日期", Type.DATE), new Column("代號", Type.TEXT, 8),
                        new Column("收盤", Type.DECIMAL), new Column("ATR", Type.DECIMAL),
                        new Column("ATR%", Type.PERCENT), new Column("ATR% 年百分位", Type.WHOLE_PERCENT),
                        new Column("波動狀態", Type.TEXT, 10), new Column("20 日均成交額（USD）", Type.AMOUNT, 20),
                        new Column("流動性低", Type.TEXT, 9),
                        new Column("20 日低", Type.DECIMAL), new Column("20 日高", Type.DECIMAL),
                        new Column("20 日區間位置", Type.WHOLE_PERCENT),
                        new Column("MA20", Type.DECIMAL), new Column("MA50", Type.DECIMAL),
                        new Column("趨勢", Type.TEXT, 8), new Column("日 K 日期", Type.DATE),
                        new Column("備註", Type.TEXT, 14), new Column("持有", Type.TEXT, 6)), volatility,
                        new Highlight(17, HELD_COLOR)),
                new SheetData(CHEAP_ZONE_SHEET, List.of(
                        new Column("日期", Type.DATE), new Column("代號", Type.TEXT, 8),
                        new Column("便宜區", Type.TEXT, 16), new Column("成因", Type.TEXT, 15),
                        new Column("符合條件數", Type.INTEGER, 10),
                        new Column("收盤", Type.DECIMAL), new Column("當日漲跌", Type.PERCENT),
                        new Column("便宜價", Type.DECIMAL), new Column("距便宜價", Type.PERCENT, 10),
                        new Column("MA20", Type.DECIMAL), new Column("MA50", Type.DECIMAL),
                        new Column("ATR", Type.DECIMAL),
                        new Column("距 MA20（×ATR）", Type.DECIMAL1, 14), new Column("① 低於 MA20", Type.TEXT, 11),
                        new Column("① 價位", Type.DECIMAL),
                        new Column("RSI(14)", Type.DECIMAL1, 9), new Column("② RSI 偏低", Type.TEXT, 11),
                        new Column("② 價位", Type.DECIMAL),
                        new Column("52 週低", Type.DECIMAL), new Column("52 週高", Type.DECIMAL),
                        new Column("52 週位置", Type.WHOLE_PERCENT, 10), new Column("③ 52 週低檔", Type.TEXT, 11),
                        new Column("③ 價位", Type.DECIMAL),
                        new Column("長期均線", Type.TEXT, 9), new Column("長期均線值", Type.DECIMAL, 11),
                        new Column("日 K 日期", Type.DATE)), cheapZone, null,
                        new CellHighlight(CHEAP_ZONE_MA20, BEARISH_MA_COLOR, ReportExporter::bearishMa),
                        new HeaderNote(CHEAP_ZONE_MA20, BEARISH_MA_NOTE)),
                new SheetData(EARNINGS_SHEET, List.of(
                        new Column("日期", Type.DATE), new Column("代號", Type.TEXT, 8),
                        new Column("財報日", Type.DATE), new Column("時段", Type.TEXT, 10),
                        new Column("剩餘天數", Type.INTEGER, 10)), earnings),
                new SheetData(MACRO_SHEET, List.of(
                        new Column("日期", Type.DATE), new Column("事件日", Type.DATE),
                        new Column("事件", Type.TEXT, 30), new Column("剩餘天數", Type.INTEGER, 10)), macro),
                new SheetData(CORRELATION_SHEET, List.of(
                        new Column("日期", Type.DATE), new Column("組別", Type.INTEGER, 8),
                        new Column("代號", Type.TEXT, 8), new Column("組內平均相關", Type.DECIMAL, 14)),
                        correlation));
    }

    static SheetData sessionSheet(SessionSummary summary, Set<String> held) {
        String label = summary.session().label();
        LocalDateTime time = newYork(summary.time());
        List<List<Object>> rows = new ArrayList<>();
        summary.rows().stream()
                .sorted(Comparator.comparing((SessionSummary.Row row) -> row.changeRatio() == null)
                        .thenComparing(row -> row.changeRatio() == null ? BigDecimal.ZERO : row.changeRatio().negate())
                        .thenComparing(SessionSummary.Row::symbol))
                .forEach(row -> rows.add(row(summary.sessionDate(), time, row.symbol(), row.lastPrice(),
                        row.referencePrice(), row.changeRatio(), row.atrMultiple(), row.atrPercent(),
                        row.lastTradeTime() == null ? null : newYork(row.lastTradeTime()),
                        row.lastPrice() == null ? "尚無成交" : null, heldMark(held, row.symbol()))));
        return new SheetData(summary.session() == MarketSession.PRE ? PRE_MARKET_SHEET : POST_MARKET_SHEET, List.of(
                new Column("日期", Type.DATE), new Column("摘要時間（美東）", Type.DATETIME, 17),
                new Column("代號", Type.TEXT, 8), new Column(label + "價", Type.DECIMAL),
                new Column("基準收盤", Type.DECIMAL), new Column("漲跌幅", Type.PERCENT),
                new Column("×ATR", Type.DECIMAL1, 8), new Column("ATR%", Type.PERCENT),
                new Column("最後成交（美東）", Type.DATETIME, 17), new Column("備註", Type.TEXT, 10),
                new Column("持有", Type.TEXT, 6)), rows, new Highlight(10, HELD_COLOR));
    }

    /** 持有中的代號回傳 ✓，其他為 null。新欄位加在最後，舊檔案的歷史列不會錯位。 */
    private static String heldMark(Set<String> held, String symbol) {
        return held != null && held.contains(symbol) ? HELD_MARK : null;
    }

    private static List<Object> row(Object... values) {
        return new ArrayList<>(Arrays.asList(values));
    }

    private static LocalDateTime newYork(Instant instant) {
        return instant.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDateTime().truncatedTo(ChronoUnit.MINUTES);
    }

    private static String volatilityState(BigDecimal percentile) {
        if (percentile == null) {
            return null;
        }
        int value = percentile.movePointRight(2).intValue();
        if (value >= DailyBriefingScheduler.EXPANDING_PERCENTILE) {
            return "擴大";
        }
        return value <= DailyBriefingScheduler.CONTRACTING_PERCENTILE ? "收縮" : null;
    }

    private static String illiquid(VolatilityStats stats, BigDecimal minDollarVolume) {
        return minDollarVolume != null && stats.avgDollarVolume20() != null
                && stats.avgDollarVolume20().compareTo(minDollarVolume) < 0 ? "是" : null;
    }

    /** 收盤在 20 日區間的位置：0 = 區間低點，1 = 區間高點。 */
    private static BigDecimal rangePosition(BigDecimal close, BigDecimal low, BigDecimal high) {
        if (close == null || low == null || high == null || high.compareTo(low) <= 0) {
            return null;
        }
        return close.subtract(low).divide(high.subtract(low), MathContext.DECIMAL64);
    }

    /** 與買賣訊號強度相同的趨勢定義。 */
    private static String trend(BigDecimal close, BigDecimal ma20, BigDecimal ma50) {
        if (close == null || ma20 == null || ma50 == null) {
            return null;
        }
        if (ma20.compareTo(ma50) > 0 && close.compareTo(ma50) > 0) {
            return "向上";
        }
        if (ma20.compareTo(ma50) < 0 && close.compareTo(ma50) < 0) {
            return "向下";
        }
        return "不明";
    }
}
