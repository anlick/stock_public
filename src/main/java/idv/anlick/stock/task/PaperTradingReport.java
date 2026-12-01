package idv.anlick.stock.task;

import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.ExcelReportWriter.Column;
import idv.anlick.stock.service.ExcelReportWriter.SheetUpdate;
import idv.anlick.stock.service.ExcelReportWriter.Type;
import idv.anlick.stock.service.PaperAccount;
import idv.anlick.stock.service.PaperAccount.Action;
import idv.anlick.stock.service.PaperAccount.CloseSnapshot;
import idv.anlick.stock.service.PaperAccount.NavRow;
import idv.anlick.stock.service.PaperAccount.Pending;
import idv.anlick.stock.service.PaperAccount.Position;
import idv.anlick.stock.service.PaperAccount.SettingsSnapshot;
import idv.anlick.stock.service.PaperAccount.SignalInfo;
import idv.anlick.stock.service.PaperAccount.Trade;
import idv.anlick.stock.service.PaperGroup;
import idv.anlick.stock.service.PaperSettings;
import idv.anlick.stock.service.PaperSettingsReader;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * reports/paper-trading.xlsx 的欄位，以及帳戶 ↔ 工作表的轉換。
 *
 * <p>每次寫入都用記憶體中的完整帳戶重寫五個工作表的全部內容（不在讀回的舊列後面追加），
 * 所以原檔被鎖住而改存的帶日期備用檔，任何一份都有完整歷史；重開時從修改時間最新的那份還原。
 */
final class PaperTradingReport {

    static final String SETTINGS = "設定";
    static final String TRADES = "交易明細";
    static final String HOLDINGS = "目前持倉";
    static final String NAV = "每日淨值";
    static final String PENDING = "待成交";
    static final String CHECK = "✓";
    static final String OPENED = "開戶";
    static final String CHANGED = "設定變更";

    static final List<Column> SETTINGS_COLUMNS = List.of(
            new Column("生效日期", Type.DATE), new Column("生效時間（美東）", Type.DATETIME, 17),
            new Column("組別", Type.TEXT, 8), new Column("起始資金", Type.MONEY), new Column("開戶日", Type.DATE),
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
            new Column("備註", Type.TEXT));

    static final List<Column> TRADE_COLUMNS = List.of(
            new Column("日期", Type.DATE), new Column("時間（美東）", Type.DATETIME, 17),
            new Column("組別", Type.TEXT, 8), new Column("代號", Type.TEXT, 8), new Column("動作", Type.TEXT, 7),
            new Column("股數", Type.INTEGER, 8), new Column("成交價", Type.DECIMAL), new Column("金額", Type.MONEY),
            new Column("手續費", Type.MONEY), new Column("現金餘額", Type.MONEY),
            new Column("平均成本", Type.DECIMAL4),
            new Column("來源", Type.TEXT, 18), new Column("強度", Type.INTEGER, 7),
            new Column("訊號時段", Type.TEXT, 9), new Column("訊號時間（美東）", Type.DATETIME, 17),
            new Column("訊號價", Type.DECIMAL), new Column("出場原因", Type.TEXT, 11),
            new Column("已實現損益", Type.MONEY), new Column("報酬率", Type.PERCENT),
            new Column("持有天數", Type.INTEGER, 9), new Column("備註", Type.TEXT));

    static final List<Column> HOLDING_COLUMNS = List.of(
            new Column("日期", Type.DATE), new Column("組別", Type.TEXT, 8), new Column("代號", Type.TEXT, 8),
            new Column("股數", Type.INTEGER, 8), new Column("平均成本", Type.DECIMAL4),
            new Column("部位成本", Type.MONEY), new Column("首次買進日", Type.DATE),
            new Column("已加碼（✓）", Type.TEXT, 11), new Column("來源", Type.TEXT, 18),
            new Column("強度", Type.INTEGER, 7),
            new Column("停利線", Type.DECIMAL4), new Column("停損線", Type.DECIMAL4), new Column("ATR", Type.DECIMAL4),
            new Column("時間停損檢查日", Type.DATE, 15), new Column("時間停損已檢查（✓）", Type.TEXT, 18),
            new Column("下次財報", Type.DATE), new Column("財報時段", Type.TEXT, 9),
            new Column("財報出場日", Type.DATE),
            new Column("收盤", Type.DECIMAL), new Column("市值", Type.MONEY), new Column("未實現損益", Type.MONEY),
            new Column("報酬率", Type.PERCENT), new Column("持有天數", Type.INTEGER, 9));

    static final List<Column> NAV_COLUMNS = List.of(
            new Column("日期", Type.DATE), new Column("組別", Type.TEXT, 8),
            new Column("現金", Type.MONEY), new Column("持倉市值", Type.MONEY), new Column("淨值", Type.MONEY),
            new Column("當日損益", Type.MONEY), new Column("當日報酬", Type.PERCENT),
            new Column("累計報酬", Type.PERCENT), new Column("最高淨值", Type.MONEY),
            new Column("回撤", Type.PERCENT), new Column("最大回撤", Type.PERCENT),
            new Column("持倉檔數", Type.INTEGER, 9), new Column("當日買進筆數（含加碼）", Type.INTEGER, 20),
            new Column("當日賣出筆數", Type.INTEGER, 13), new Column("累計已實現損益", Type.MONEY, 15),
            new Column("累計手續費", Type.MONEY), new Column("備註", Type.TEXT));

    static final List<Column> PENDING_COLUMNS = List.of(
            new Column("訊號日期", Type.DATE), new Column("訊號時間（美東）", Type.DATETIME, 17),
            new Column("代號", Type.TEXT, 8), new Column("來源", Type.TEXT, 18), new Column("強度", Type.INTEGER, 7),
            new Column("訊號時段", Type.TEXT, 9), new Column("訊號價", Type.DECIMAL),
            new Column("預定成交日", Type.DATE));

    /** 寫目前持倉時要用到的即時資料。 */
    interface Market {

        /** 目前的 ATR；沒有時為 null。 */
        BigDecimal atr(String symbol);

        /** 下一次還沒公布的財報；沒有時為 null。 */
        EarningsEvent nextEarnings(String symbol);
    }

    private PaperTradingReport() {
    }

    /** 五個工作表的全部內容（每個 transform 都忽略讀回的舊列）。 */
    static List<SheetUpdate> updates(PaperAccount account, LocalDate today,
                                     Map<PaperGroup, PaperSettings> settings, Market market) {
        List<List<Object>> settingRows = settingRows(account);
        List<List<Object>> tradeRows = account.trades().stream().map(PaperTradingReport::tradeRow).toList();
        List<List<Object>> holdingRows = holdingRows(account, today, settings, market);
        List<List<Object>> navRows = account.navRows().stream().map(PaperTradingReport::navRow).toList();
        List<List<Object>> pendingRows = account.pending().stream().map(PaperTradingReport::pendingRow).toList();
        return List.of(
                new SheetUpdate(SETTINGS, SETTINGS_COLUMNS, existing -> new ArrayList<>(settingRows)),
                new SheetUpdate(TRADES, TRADE_COLUMNS, existing -> new ArrayList<>(tradeRows)),
                new SheetUpdate(HOLDINGS, HOLDING_COLUMNS, existing -> new ArrayList<>(holdingRows)),
                new SheetUpdate(NAV, NAV_COLUMNS, existing -> new ArrayList<>(navRows)),
                new SheetUpdate(PENDING, PENDING_COLUMNS, existing -> new ArrayList<>(pendingRows)));
    }

    // ---- 帳戶 → 列 ----

    private static List<List<Object>> settingRows(PaperAccount account) {
        List<List<Object>> rows = new ArrayList<>();
        for (SettingsSnapshot snapshot : account.snapshots()) {
            for (PaperGroup group : PaperGroup.values()) {
                PaperSettings s = snapshot.settings().get(group);
                rows.add(row(snapshot.date(), snapshot.time(), group.label(), account.initialCapital(),
                        account.openDate(), s.takeProfitPercent(), s.takeProfitAtr(), s.stopPercent(), s.stopAtr(),
                        s.positionSize(), s.maxPosition(), s.maxHoldings(), s.minStrength(), s.sourcesText(),
                        s.cooldownDays(), s.earningsDays(), s.timeStopDays(), s.feeRate(), snapshot.note()));
            }
        }
        return rows;
    }

    private static List<Object> tradeRow(Trade trade) {
        SignalInfo signal = trade.signal();
        return row(trade.date(), trade.time(), trade.group().label(), trade.symbol(), trade.action().label(),
                trade.shares(), trade.price(), trade.amount(), trade.fee(), trade.cashAfter(), trade.averageCost(),
                signal == null ? null : signal.source(), signal == null ? null : signal.strength(),
                signal == null ? null : signal.session(), signal == null ? null : signal.time(),
                signal == null ? null : signal.price(), trade.exitReason(), trade.realized(), trade.returnRate(),
                trade.holdingDays(), trade.note());
    }

    private static List<List<Object>> holdingRows(PaperAccount account, LocalDate today,
                                                  Map<PaperGroup, PaperSettings> settings, Market market) {
        List<List<Object>> rows = new ArrayList<>();
        for (PaperGroup group : PaperGroup.values()) {
            PaperSettings s = settings.get(group);
            for (Position position : account.positions(group)) {
                BigDecimal atr = market.atr(position.symbol());
                EarningsEvent earnings = market.nextEarnings(position.symbol());
                CloseSnapshot close = position.close();
                SignalInfo signal = position.firstSignal();
                rows.add(row(today, group.label(), position.symbol(), position.shares(), position.averageCost(),
                        position.cost(), position.firstBuyDate(), position.added() ? CHECK : null,
                        signal == null ? null : signal.source(), signal == null ? null : signal.strength(),
                        s.takeProfitLine(position.averageCost(), atr).orElse(null),
                        s.stopLine(position.averageCost(), atr).orElse(null), atr,
                        PaperAccount.timeStopDate(position.firstBuyDate(), s.timeStopDays()),
                        position.timeStopChecked() ? CHECK : null,
                        earnings == null ? null : earnings.date(), earnings == null ? null : earnings.hourLabel(),
                        earnings == null ? null : PaperAccount.earningsExitDate(earnings),
                        close == null ? null : close.close(), close == null ? null : close.marketValue(),
                        close == null ? null : close.unrealized(), close == null ? null : close.returnRate(),
                        close == null ? null : close.holdingDays()));
            }
        }
        return rows;
    }

    private static List<Object> navRow(NavRow nav) {
        return row(nav.date(), nav.group().label(), nav.cash(), nav.holdingsValue(), nav.nav(), nav.dayPnl(),
                nav.dayReturn(), nav.cumulativeReturn(), nav.peak(), nav.drawdown(), nav.maxDrawdown(),
                nav.holdings(), nav.buys(), nav.sells(), nav.cumulativeRealized(), nav.cumulativeFees(), nav.note());
    }

    private static List<Object> pendingRow(Pending pending) {
        SignalInfo signal = pending.signal();
        return row(pending.signalDate(), signal.time(), pending.symbol(), signal.source(), signal.strength(),
                signal.session(), signal.price(), pending.fillDate());
    }

    /** List.of 不接受 null。 */
    private static List<Object> row(Object... values) {
        return new ArrayList<>(Arrays.asList(values));
    }

    // ---- 列 → 帳戶 ----

    /**
     * 從報表還原帳戶；「設定」工作表沒有任何列（還沒開戶）時為 null。
     */
    static PaperAccount read(Path file) throws IOException {
        Map<String, List<Column>> sheets = new LinkedHashMap<>();
        sheets.put(SETTINGS, SETTINGS_COLUMNS);
        sheets.put(TRADES, TRADE_COLUMNS);
        sheets.put(HOLDINGS, HOLDING_COLUMNS);
        sheets.put(NAV, NAV_COLUMNS);
        sheets.put(PENDING, PENDING_COLUMNS);
        Map<String, List<List<Object>>> data = ExcelReportWriter.read(file, sheets);

        List<List<Object>> settingRows = data.get(SETTINGS);
        if (settingRows.isEmpty()) {
            return null;
        }
        BigDecimal capital = money(settingRows.get(0).get(3));
        LocalDate openDate = date(settingRows.get(0).get(4));
        if (capital == null || openDate == null) {
            throw new IOException("Sheet " + SETTINGS + " has no 起始資金 / 開戶日");
        }

        List<SettingsSnapshot> snapshots = snapshots(settingRows);
        List<Trade> trades = new ArrayList<>();
        for (List<Object> row : data.get(TRADES)) {
            Trade trade = trade(row);
            if (trade != null) {
                trades.add(trade);
            }
        }
        List<NavRow> navRows = new ArrayList<>();
        for (List<Object> row : data.get(NAV)) {
            PaperGroup group = PaperGroup.ofLabel(text(row.get(1)));
            if (group != null) {
                navRows.add(new NavRow(date(row.get(0)), group, money(row.get(2)), money(row.get(3)),
                        money(row.get(4)), money(row.get(5)), decimal(row.get(6)), decimal(row.get(7)),
                        money(row.get(8)), decimal(row.get(9)), decimal(row.get(10)), integer(row.get(11)),
                        integer(row.get(12)), integer(row.get(13)), money(row.get(14)), money(row.get(15)),
                        text(row.get(16))));
            }
        }
        List<Pending> pending = new ArrayList<>();
        for (List<Object> row : data.get(PENDING)) {
            String symbol = text(row.get(2));
            LocalDate fillDate = date(row.get(7));
            if (symbol != null && fillDate != null) {
                pending.add(new Pending(date(row.get(0)), symbol, new SignalInfo(text(row.get(3)),
                        integer(row.get(4)), text(row.get(5)), dateTime(row.get(1)), price(row.get(6))), fillDate));
            }
        }
        Map<PaperGroup, List<Position>> positions = new EnumMap<>(PaperGroup.class);
        for (PaperGroup group : PaperGroup.values()) {
            positions.put(group, new ArrayList<>());
        }
        for (List<Object> row : data.get(HOLDINGS)) {
            PaperGroup group = PaperGroup.ofLabel(text(row.get(1)));
            String symbol = text(row.get(2));
            if (group == null || symbol == null) {
                continue;
            }
            positions.get(group).add(position(group, symbol, row, trades));
        }
        return PaperAccount.restore(capital, openDate, snapshots, trades, navRows, pending, positions);
    }

    /** 連續、同一個生效時間與備註的列是同一份快照；缺的組用內建預設值補上。 */
    private static List<SettingsSnapshot> snapshots(List<List<Object>> rows) {
        Map<String, Map<PaperGroup, PaperSettings>> byKey = new LinkedHashMap<>();
        Map<String, List<Object>> firstRow = new LinkedHashMap<>();
        for (List<Object> row : rows) {
            PaperGroup group = PaperGroup.ofLabel(text(row.get(2)));
            if (group == null) {
                continue;
            }
            String key = row.get(0) + "|" + row.get(1) + "|" + row.get(18);
            firstRow.putIfAbsent(key, row);
            byKey.computeIfAbsent(key, ignored -> new EnumMap<>(PaperGroup.class)).put(group, settings(row));
        }
        List<SettingsSnapshot> snapshots = new ArrayList<>();
        byKey.forEach((key, settings) -> {
            for (PaperGroup group : PaperGroup.values()) {
                settings.putIfAbsent(group, PaperSettings.defaults(group));
            }
            List<Object> row = firstRow.get(key);
            snapshots.add(new SettingsSnapshot(date(row.get(0)), dateTime(row.get(1)), settings, text(row.get(18))));
        });
        return snapshots;
    }

    private static PaperSettings settings(List<Object> row) {
        String sources = text(row.get(13));
        return new PaperSettings(decimal(row.get(5)), decimal(row.get(6)), decimal(row.get(7)), decimal(row.get(8)),
                decimal(row.get(9)), decimal(row.get(10)), integer(row.get(11)), integer(row.get(12)),
                sources == null ? List.of() : Arrays.stream(sources.split("、")).map(String::strip)
                        .filter(source -> !source.isEmpty()).toList(),
                integer(row.get(14)), integer(row.get(15)), integer(row.get(16)), decimal(row.get(17)));
    }

    private static Trade trade(List<Object> row) {
        PaperGroup group = PaperGroup.ofLabel(text(row.get(2)));
        Action action = Action.ofLabel(text(row.get(4)));
        String symbol = text(row.get(3));
        if (group == null || action == null || symbol == null) {
            return null;
        }
        SignalInfo signal = text(row.get(11)) == null ? null : new SignalInfo(text(row.get(11)),
                integer(row.get(12)), text(row.get(13)), dateTime(row.get(14)), price(row.get(15)));
        Integer days = row.get(19) == null ? null : integer(row.get(19));
        return new Trade(date(row.get(0)), dateTime(row.get(1)), group, symbol, action, integer(row.get(5)),
                price(row.get(6)), money(row.get(7)), money(row.get(8)), money(row.get(9)), cost(row.get(10)),
                signal, text(row.get(16)), money(row.get(17)), decimal(row.get(18)), days, text(row.get(20)));
    }

    /**
     * 目前持倉的一列 → 部位。最後買進日、最後成交價、首次買進的訊號（時段、時間、訊號價）
     * 不在這張表上，從交易明細找這一組這一檔最近的買進 / 加碼列。
     */
    private static Position position(PaperGroup group, String symbol, List<Object> row, List<Trade> trades) {
        LocalDate lastBuyDate = date(row.get(6));
        BigDecimal lastFillPrice = null;
        SignalInfo firstSignal = null;
        for (Trade trade : trades) {
            if (trade.group() != group || !trade.symbol().equals(symbol) || trade.action() == Action.SELL) {
                continue;
            }
            lastBuyDate = trade.date();
            lastFillPrice = trade.price();
            if (trade.action() == Action.BUY) {
                firstSignal = trade.signal();
            }
        }
        if (firstSignal == null && text(row.get(8)) != null) {
            firstSignal = new SignalInfo(text(row.get(8)), integer(row.get(9)), null, null, null);
        }
        CloseSnapshot close = row.get(18) == null ? null : new CloseSnapshot(price(row.get(18)),
                money(row.get(19)), money(row.get(20)), decimal(row.get(21)),
                row.get(22) == null ? null : integer(row.get(22)));
        return new Position(symbol, integer(row.get(3)), cost(row.get(4)), money(row.get(5)), date(row.get(6)),
                lastBuyDate, CHECK.equals(text(row.get(7))), CHECK.equals(text(row.get(14))), firstSignal,
                lastFillPrice, close);
    }

    // ---- 讀回的值 ----

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = value instanceof Double number && number == Math.rint(number)
                ? String.valueOf(number.longValue()) : value.toString().strip();
        return text.isEmpty() ? null : text;
    }

    private static LocalDate date(Object value) {
        if (value instanceof LocalDate date) {
            return date;
        }
        return value instanceof LocalDateTime dateTime ? dateTime.toLocalDate() : null;
    }

    private static LocalDateTime dateTime(Object value) {
        if (value instanceof LocalDateTime dateTime) {
            return dateTime;
        }
        return value instanceof LocalDate date ? date.atStartOfDay() : null;
    }

    private static BigDecimal decimal(Object value) {
        if (value instanceof Number number) {
            return BigDecimal.valueOf(number.doubleValue());
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return new BigDecimal(text.strip());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static BigDecimal money(Object value) {
        BigDecimal decimal = decimal(value);
        return decimal == null ? null : decimal.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal price(Object value) {
        return money(value);
    }

    private static BigDecimal cost(Object value) {
        BigDecimal decimal = decimal(value);
        return decimal == null ? null : decimal.setScale(4, RoundingMode.HALF_UP);
    }

    private static int integer(Object value) {
        BigDecimal decimal = decimal(value);
        return decimal == null ? 0 : decimal.setScale(0, RoundingMode.HALF_UP).intValueExact();
    }

}
