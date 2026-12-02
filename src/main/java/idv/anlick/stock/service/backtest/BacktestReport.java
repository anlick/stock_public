package idv.anlick.stock.service.backtest;

import idv.anlick.stock.service.ExcelReportWriter.Type;
import idv.anlick.stock.service.PaperAccount.SignalInfo;
import idv.anlick.stock.service.PaperAccount.SkipReason;
import idv.anlick.stock.service.PaperGroup;
import idv.anlick.stock.service.PaperSettings;
import idv.anlick.stock.service.PaperSettingsReader;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * reports/backtest-&lt;時間&gt;.xlsx：摘要、交易明細、每日淨值、略過統計、設定、說明六個工作表。
 * 數字、百分比、日期都存成數值儲存格，百分比欄設百分比格式。每次都新開一個檔，不覆寫。
 */
public final class BacktestReport {

    public static final String SUMMARY = "摘要";
    public static final String TRADES = "交易明細";
    public static final String NAV = "每日淨值";
    public static final String SKIPS = "略過統計";
    public static final String SETTINGS = "設定";
    public static final String NOTES = "說明";
    public static final String CHECK = "✓";
    public static final String BUILT_IN = "內建預設值";
    static final String EARNINGS_HINDSIGHT = "財報日用的是事後查到的實際日期，當時不一定已經公布；"
            + "Finnhub 免費方案查不到的季當作沒有財報資料（下面依代號列出）";

    public record Column(String header, Type type, int width) {

        Column(String header, Type type) {
            this(header, type, type == Type.TEXT ? 12 : 13);
        }
    }

    static final List<Column> SUMMARY_COLUMNS = List.of(
            new Column("期間", Type.TEXT, 10), new Column("起日", Type.DATE), new Column("迄日", Type.DATE),
            new Column("組別", Type.TEXT, 16), new Column("起始資金", Type.MONEY), new Column("期末淨值", Type.MONEY),
            new Column("總報酬", Type.PERCENT), new Column("年化報酬", Type.PERCENT),
            new Column("最大回撤", Type.PERCENT), new Column("交易筆數", Type.INTEGER, 9),
            new Column("勝率", Type.PERCENT, 9), new Column("平均賺", Type.MONEY), new Column("平均賠", Type.MONEY),
            new Column("平均持有天數", Type.DECIMAL1), new Column("手續費合計", Type.MONEY),
            new Column("最長連虧筆數", Type.INTEGER), new Column("買進筆數", Type.INTEGER, 9),
            new Column("期末持有檔數", Type.INTEGER), new Column("已實現損益（未扣手續費）", Type.MONEY, 22),
            new Column("未實現損益（未扣手續費）", Type.MONEY, 22));

    static final List<Column> TRADE_COLUMNS = List.of(
            new Column("期間", Type.TEXT, 10), new Column("日期", Type.DATE), new Column("組別", Type.TEXT, 8),
            new Column("代號", Type.TEXT, 8), new Column("動作", Type.TEXT, 9), new Column("股數", Type.INTEGER, 8),
            new Column("成交價", Type.DECIMAL), new Column("金額", Type.MONEY), new Column("手續費", Type.MONEY),
            new Column("現金餘額", Type.MONEY), new Column("平均成本", Type.DECIMAL4),
            new Column("來源", Type.TEXT, 10), new Column("強度", Type.INTEGER, 7), new Column("訊號日期", Type.DATE),
            new Column("訊號價", Type.DECIMAL), new Column("成交方式", Type.TEXT, 16), new Column("近似", Type.TEXT, 7),
            new Column("出場原因", Type.TEXT, 11), new Column("損益", Type.MONEY), new Column("報酬率", Type.PERCENT),
            new Column("持有天數", Type.INTEGER, 9));

    static final List<Column> NAV_COLUMNS = List.of(
            new Column("日期", Type.DATE), new Column("期間", Type.TEXT, 10),
            new Column("第一組", Type.MONEY), new Column("第二組", Type.MONEY),
            new Column(Summary.SPY_GROUP, Type.MONEY, 14), new Column(Summary.EQUAL_WEIGHT_GROUP, Type.MONEY, 16),
            new Column("第一組累計報酬", Type.PERCENT, 15), new Column("第二組累計報酬", Type.PERCENT, 15),
            new Column("SPY 累計報酬", Type.PERCENT, 14), new Column("等權重累計報酬", Type.PERCENT, 15));

    static final List<Column> SKIP_COLUMNS;

    static {
        List<Column> columns = new ArrayList<>(List.of(
                new Column("期間", Type.TEXT, 10), new Column("組別", Type.TEXT, 8),
                new Column("買進訊號數", Type.INTEGER, 11), new Column("來源不符", Type.INTEGER, 9),
                new Column("強度不足", Type.INTEGER, 9), new Column("候選", Type.INTEGER, 7),
                new Column("成交", Type.INTEGER, 7)));
        for (SkipReason reason : SkipReason.values()) {
            columns.add(new Column(reason.label(), Type.INTEGER, 9));
        }
        columns.add(new Column("無當日 K 線", Type.INTEGER, 11));
        columns.add(new Column("期末未成交", Type.INTEGER, 11));
        SKIP_COLUMNS = List.copyOf(columns);
    }

    static final List<Column> GROUP_SETTINGS_COLUMNS = List.of(
            new Column("組別", Type.TEXT, 10),
            new Column(PaperSettingsReader.TAKE_PROFIT_PERCENT, Type.PERCENT),
            new Column(PaperSettingsReader.TAKE_PROFIT_ATR, Type.DECIMAL),
            new Column(PaperSettingsReader.STOP_PERCENT, Type.PERCENT),
            new Column(PaperSettingsReader.STOP_ATR, Type.DECIMAL),
            new Column(PaperSettingsReader.POSITION_SIZE, Type.PERCENT),
            new Column(PaperSettingsReader.MAX_POSITION, Type.PERCENT),
            new Column(PaperSettingsReader.MAX_HOLDINGS, Type.INTEGER),
            new Column(PaperSettingsReader.MIN_STRENGTH, Type.INTEGER),
            new Column(PaperSettingsReader.SOURCES, Type.TEXT, 20),
            new Column(PaperSettingsReader.COOLDOWN, Type.INTEGER, 18),
            new Column(PaperSettingsReader.EARNINGS, Type.INTEGER, 15),
            new Column(PaperSettingsReader.TIME_STOP, Type.INTEGER, 14),
            new Column(PaperSettingsReader.FEE_RATE, Type.PERCENT),
            new Column("設定檔", Type.TEXT, 40));

    static final List<Column> ITEM_COLUMNS = List.of(new Column("項目", Type.TEXT, 30),
            new Column("值", Type.TEXT, 20));

    static final List<Column> SYMBOL_COLUMNS = List.of(
            new Column("代號", Type.TEXT, 8), new Column("來源", Type.TEXT, 26), new Column("第一根日 K", Type.DATE),
            new Column("最後一根日 K", Type.DATE), new Column("略過", Type.TEXT, 7), new Column("略過原因", Type.TEXT, 40));

    /** 每日淨值的一列。spy 抓不到時為 null。 */
    public record NavLine(LocalDate date, String period, BigDecimal capital, BigDecimal first, BigDecimal second,
                          BigDecimal spy, BigDecimal equalWeight) {
    }

    public record SkipLine(String period, String group, SkipStats stats) {
    }

    /** @param skipped 略過的期間與原因；沒有略過時為 null */
    public record SymbolLine(String symbol, String sources, LocalDate firstBar, LocalDate lastBar, String skipped) {
    }

    /** 報表的全部內容。 */
    public record Content(List<Summary> summaries, List<TradeRow> trades, List<NavLine> navLines,
                          List<SkipLine> skipLines, Map<PaperGroup, PaperSettings> settings, String settingsSource,
                          BigDecimal capital, List<Period> periods, BacktestParams params, String benchmark,
                          LocalDateTime runNewYork, LocalDateTime runTaipei, String listSource,
                          List<SymbolLine> symbols, List<String> notes) {
    }

    private BacktestReport() {
    }

    // ---- 說明 ----

    /** 5.6 第 1 項：近似規則。 */
    static List<String> approximationNotes() {
        return List.of(
                "【近似】便宜區、收盤訊號在收盤後產生，用隔一個交易日的開盤價成交（日 K 沒有盤前價，用開盤價代替盤前第一筆）",
                "【近似】觀察買點用日 K 判斷：突破 20 日高點 = 當天最高 > 前 20 日最高 H20，成交價 max(開盤, H20)；"
                        + "回檔 = MA20 > MA50、回檔線 L = MA20 + k×ATR > MA50、當天最低 ≤ L、開盤 > MA50，成交價 min(開盤, L)",
                "【近似】停利停損：盤中碰到線以線價成交；開盤就跳空越過線以開盤價成交；同一天停利、停損兩條線都碰到時當作停損",
                "【近似】同一天先處理出場，再處理觀察買點（盤中賣掉的錢當天就能用）",
                "【近似】觀察買點成交當天不檢查出場（分不出最高、最低發生在成交之前還是之後）",
                "【近似】強度沒有盤前扣分（日 K 分不出盤前）；觀察買點的強度和主程式一樣不看量");
    }

    /** 5.6 第 2、3 項。 */
    static List<String> dataNotes() {
        return List.of(
                "不含股息、滑價；Yahoo 日 K 已經依股票分割調整，策略與對照組都用同一份價格",
                "靜音清單（muted-symbols.txt）不套用：假設所有訊號都有送出",
                "觀察買點不排除真實持股（回測沒有歷史真實持股）；「portfolio.xlsx 價位」來源不回測（價位是現在填的，沒有歷史資料）");
    }

    /** 5.6 第 8、9 項。 */
    static List<String> closingNotes() {
        return List.of(
                "【選股偏差】觀察清單是今天挑的，過去下市或表現差而被移出的股票不在裡面（倖存者偏差），"
                        + "策略和等權重對照的結果都會偏樂觀",
                "【過度最佳化】只用調參數期調整 paper-trading-settings.xlsx，驗證期只看不改；"
                        + "兩段期間的差距很大時，代表參數可能只適合過去；交易筆數少（例如每組不到 30 筆賣出）時，結論不可靠");
    }

    // ---- 寫檔 ----

    /** 寫出新檔；檔案已存在時失敗（呼叫端已經挑好不重複的檔名）。 */
    public static void write(Path file, Content content) throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Styles styles = new Styles(workbook);
            table(workbook.createSheet(SUMMARY), SUMMARY_COLUMNS, summaryRows(content), styles);
            table(workbook.createSheet(TRADES), TRADE_COLUMNS, tradeRows(content), styles);
            table(workbook.createSheet(NAV), NAV_COLUMNS, navRows(content), styles);
            table(workbook.createSheet(SKIPS), SKIP_COLUMNS, skipRows(content), styles);
            settingsSheet(workbook.createSheet(SETTINGS), content, styles);
            table(workbook.createSheet(NOTES), List.of(new Column(NOTES, Type.TEXT, 120)),
                    content.notes().stream().map(note -> List.<Object>of(note)).toList(), styles);
            Files.createDirectories(file.toAbsolutePath().getParent());
            try (OutputStream output = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW)) {
                workbook.write(output);
            }
        }
    }

    private static List<List<Object>> summaryRows(Content content) {
        List<List<Object>> rows = new ArrayList<>();
        for (Summary s : content.summaries()) {
            rows.add(row(s.period(), s.start(), s.end(), s.group(), s.capital(), s.finalNav(), s.totalReturn(),
                    s.annualReturn(), s.maxDrawdown(), s.trades(), s.winRate(), s.averageWin(), s.averageLoss(),
                    s.averageHoldingDays(), s.fees(), s.longestLosingStreak(), s.buys(), s.endHoldings(),
                    s.realizedGross(), s.unrealizedGross()));
        }
        return rows;
    }

    private static List<List<Object>> tradeRows(Content content) {
        List<List<Object>> rows = new ArrayList<>();
        for (TradeRow t : content.trades()) {
            SignalInfo signal = t.signal();
            rows.add(row(t.period(), t.date(), t.group(), t.symbol(), t.action(), t.shares(), t.price(), t.amount(),
                    t.fee(), t.cash(), t.averageCost(), signal == null ? null : signal.source(),
                    signal == null ? null : signal.strength(),
                    signal == null ? null : signal.time().toLocalDate(), signal == null ? null : signal.price(),
                    t.method(), t.approx() ? CHECK : null, t.exitReason(), t.pnl(), t.returnRate(), t.holdingDays()));
        }
        return rows;
    }

    private static List<List<Object>> navRows(Content content) {
        List<NavLine> lines = new ArrayList<>(content.navLines());
        List<String> order = content.periods().stream().map(Period::name).toList();
        lines.sort(Comparator.comparing(NavLine::date).thenComparing(line -> order.indexOf(line.period())));
        List<List<Object>> rows = new ArrayList<>();
        for (NavLine line : lines) {
            rows.add(row(line.date(), line.period(), line.first(), line.second(), line.spy(), line.equalWeight(),
                    cumulative(line.first(), line.capital()), cumulative(line.second(), line.capital()),
                    cumulative(line.spy(), line.capital()), cumulative(line.equalWeight(), line.capital())));
        }
        return rows;
    }

    private static BigDecimal cumulative(BigDecimal nav, BigDecimal capital) {
        return nav == null ? null : Summary.totalReturn(capital, nav);
    }

    private static List<List<Object>> skipRows(Content content) {
        List<List<Object>> rows = new ArrayList<>();
        for (SkipLine line : content.skipLines()) {
            SkipStats s = line.stats();
            List<Object> values = new ArrayList<>(List.of(line.period(), line.group(), s.signals(),
                    s.sourceMismatch(), s.weak(), s.candidates(), s.filled()));
            for (SkipReason reason : SkipReason.values()) {
                values.add(s.skipped(reason));
            }
            values.add(s.noBar());
            values.add(s.endOfPeriod());
            rows.add(values);
        }
        return rows;
    }

    /** 設定：兩組設定、回測參數、規則參數、清單，四段各有自己的標題列。 */
    private static void settingsSheet(Sheet sheet, Content content, Styles styles) {
        int r = 0;
        r = title(sheet, r, "兩組設定", styles);
        List<List<Object>> groupRows = new ArrayList<>();
        for (PaperGroup group : PaperGroup.values()) {
            PaperSettings s = content.settings().get(group);
            groupRows.add(row(group.label(), s.takeProfitPercent(), s.takeProfitAtr(), s.stopPercent(), s.stopAtr(),
                    s.positionSize(), s.maxPosition(), s.maxHoldings(), s.minStrength(), s.sourcesText(),
                    s.cooldownDays(), s.earningsDays(), s.timeStopDays(), s.feeRate(), content.settingsSource()));
        }
        r = block(sheet, r, GROUP_SETTINGS_COLUMNS, groupRows, styles) + 1;

        BacktestParams params = content.params();
        r = title(sheet, r, "回測參數", styles);
        List<List<Object>> paramRows = new ArrayList<>();
        paramRows.add(typed("起始資金", content.capital(), Type.MONEY));
        paramRows.add(row("調參數期設定起日", params.tuningStart()));
        paramRows.add(row("調參數期設定迄日", params.tuningEnd()));
        paramRows.add(row("驗證期設定起日", blankText(params.validationStart(), "（空白 = 不跑驗證期）")));
        paramRows.add(row("驗證期設定迄日", blankText(params.validationEnd(), "（空白 = 最後一個完整交易日）")));
        for (Period period : content.periods()) {
            paramRows.add(row(period.name() + "實際起日", period.start()));
            paramRows.add(row(period.name() + "實際迄日", period.end()));
            paramRows.add(typed(period.name() + "交易日數", period.days().size(), Type.INTEGER));
        }
        paramRows.add(typed("warmup-calendar-days", params.warmupCalendarDays(), Type.INTEGER));
        paramRows.add(row("benchmark", content.benchmark()));
        paramRows.add(row("清單來源", content.listSource()));
        paramRows.add(row("快取資料夾", params.cacheDir().toAbsolutePath().toString()));
        paramRows.add(typed("執行時間（美東）", content.runNewYork(), Type.DATETIME));
        paramRows.add(typed("執行時間（台北）", content.runTaipei(), Type.DATETIME));
        r = block(sheet, r, ITEM_COLUMNS, paramRows, styles) + 1;

        MarketSignals.Rules rules = params.rules();
        r = title(sheet, r, "規則參數（application.yml 目前的值）", styles);
        List<List<Object>> ruleRows = new ArrayList<>();
        ruleRows.add(typed("stock.cheap-zone.below-ma20-atr", rules.cheapZone().belowMa20Atr(), Type.DECIMAL));
        ruleRows.add(typed("stock.cheap-zone.rsi-max", BigDecimal.valueOf(rules.cheapZone().rsiMax()), Type.DECIMAL));
        ruleRows.add(typed("stock.cheap-zone.year-position-max", rules.cheapZone().yearPositionMax(), Type.PERCENT));
        ruleRows.add(typed("stock.cheap-zone.min-conditions", rules.cheapZone().minConditions(), Type.INTEGER));
        ruleRows.add(typed("stock.cheap-zone.reentry-days", rules.cheapZone().reentryDays(), Type.INTEGER));
        ruleRows.add(typed("stock.close-alert.breakout-days", rules.breakoutDays(), Type.INTEGER));
        ruleRows.add(row("stock.close-alert.ma-periods",
                String.join(",", rules.maPeriods().stream().map(String::valueOf).toList())));
        ruleRows.add(typed("stock.portfolio-signal.pullback-atr", rules.pullbackAtr(), Type.DECIMAL));
        r = block(sheet, r, ITEM_COLUMNS, ruleRows, styles) + 1;

        r = title(sheet, r, "清單（" + content.listSource() + "）", styles);
        List<List<Object>> symbolRows = new ArrayList<>();
        for (SymbolLine line : content.symbols()) {
            symbolRows.add(row(line.symbol(), line.sources(), line.firstBar(), line.lastBar(),
                    line.skipped() == null ? null : CHECK, line.skipped()));
        }
        block(sheet, r, SYMBOL_COLUMNS, symbolRows, styles);
        for (int c = 0; c < GROUP_SETTINGS_COLUMNS.size(); c++) {
            sheet.setColumnWidth(c, Math.max(GROUP_SETTINGS_COLUMNS.get(c).width(),
                    c < SYMBOL_COLUMNS.size() ? SYMBOL_COLUMNS.get(c).width() : 0) * 256);
        }
        sheet.setColumnWidth(0, 34 * 256);
    }

    private static Object blankText(String value, String whenBlank) {
        return value == null || value.isBlank() ? whenBlank : value.strip();
    }

    // ---- 儲存格 ----

    /** 指定格式的值（「項目｜值」表裡每一列的型別不同）。 */
    record Typed(Object value, Type type) {
    }

    private static List<Object> typed(String item, Object value, Type type) {
        return row(item, new Typed(value, type));
    }

    private static List<Object> row(Object... values) {
        List<Object> row = new ArrayList<>(values.length);
        for (Object value : values) {
            row.add(value);
        }
        return row;
    }

    private static void table(Sheet sheet, List<Column> columns, List<List<Object>> rows, Styles styles) {
        block(sheet, 0, columns, rows, styles);
        for (int c = 0; c < columns.size(); c++) {
            sheet.setColumnWidth(c, columns.get(c).width() * 256);
        }
        sheet.createFreezePane(columns.size() > 1 ? 1 : 0, 1);
        sheet.setAutoFilter(new CellRangeAddress(0, Math.max(rows.size(), 1), 0, columns.size() - 1));
    }

    private static int title(Sheet sheet, int r, String text, Styles styles) {
        Cell cell = sheet.createRow(r).createCell(0);
        cell.setCellValue(text);
        cell.setCellStyle(styles.header);
        return r + 1;
    }

    /** 標題列 + 資料列，回傳下一個空白列的列號。 */
    private static int block(Sheet sheet, int r, List<Column> columns, List<List<Object>> rows, Styles styles) {
        Row header = sheet.createRow(r++);
        for (int c = 0; c < columns.size(); c++) {
            Cell cell = header.createCell(c);
            cell.setCellValue(columns.get(c).header());
            cell.setCellStyle(styles.header);
        }
        for (List<Object> values : rows) {
            Row row = sheet.createRow(r++);
            for (int c = 0; c < values.size() && c < columns.size(); c++) {
                write(row, c, values.get(c), columns.get(c).type(), styles);
            }
        }
        return r;
    }

    private static void write(Row row, int column, Object value, Type type, Styles styles) {
        if (value instanceof Typed typed) {
            value = typed.value();
            type = typed.type();
        }
        if (value == null) {
            return;
        }
        Cell cell = row.createCell(column);
        if (value instanceof LocalDateTime dateTime) {
            cell.setCellValue(dateTime);
            cell.setCellStyle(styles.of(Type.DATETIME));
        } else if (value instanceof LocalDate date) {
            cell.setCellValue(date);
            cell.setCellStyle(styles.of(Type.DATE));
        } else if (value instanceof Number number) {
            cell.setCellValue(number instanceof BigDecimal decimal ? decimal.doubleValue() : number.doubleValue());
            CellStyle style = styles.of(type == Type.TEXT ? Type.DECIMAL : type);
            if (style != null) {
                cell.setCellStyle(style);
            }
        } else {
            cell.setCellValue(value.toString());
        }
    }

    private static final class Styles {

        final CellStyle header;
        private final Map<Type, CellStyle> formats = new EnumMap<>(Type.class);
        private final Workbook workbook;

        Styles(Workbook workbook) {
            this.workbook = workbook;
            header = workbook.createCellStyle();
            Font bold = workbook.createFont();
            bold.setBold(true);
            header.setFont(bold);
        }

        CellStyle of(Type type) {
            String format = switch (type) {
                case TEXT -> null;
                case DATE -> "yyyy-mm-dd";
                case DATETIME -> "yyyy-mm-dd hh:mm:ss";
                case INTEGER -> "0";
                case DECIMAL -> "0.00";
                case DECIMAL1 -> "0.0";
                case DECIMAL4 -> "0.0000";
                case PERCENT -> "0.00%";
                case WHOLE_PERCENT -> "0%";
                case AMOUNT -> "#,##0";
                case MONEY -> "#,##0.00";
            };
            if (format == null) {
                return null;
            }
            return formats.computeIfAbsent(type, key -> {
                CellStyle style = workbook.createCellStyle();
                style.setDataFormat(workbook.createDataFormat().getFormat(format));
                return style;
            });
        }
    }
}
