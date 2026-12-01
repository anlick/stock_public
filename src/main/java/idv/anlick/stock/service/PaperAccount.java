package idv.anlick.stock.service;

import idv.anlick.stock.model.EarningsEvent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 模擬交易的虛擬帳戶（兩組）與純計算規則：部位大小、成交前檢查、停利停損與時間停損、財報出場日、損益、淨值與回撤。
 * 不做任何 I/O；報價、ATR、財報日由呼叫端提供。不是執行緒安全的，由呼叫端加鎖。
 *
 * <p>金額一律四捨五入到 0.01、平均成本到 0.0001（HALF_UP）；比例（報酬率、回撤）保留 6 位小數。
 */
public final class PaperAccount {

    static final int RATIO_SCALE = 6;

    /** 交易明細的動作。 */
    public enum Action {
        BUY("買進"), ADD("加碼"), SELL("賣出");

        private final String label;

        Action(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        public static Action ofLabel(String label) {
            for (Action action : values()) {
                if (action.label.equals(label)) {
                    return action;
                }
            }
            return null;
        }
    }

    /** 出場原因，依優先順序（同一個報價同時符合時取第一個）。 */
    public enum ExitReason {
        STOP("停損"), TAKE_PROFIT("停利"), EARNINGS("財報前出場"), TIME_STOP("時間停損");

        private final String label;

        ExitReason(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** 成交前檢查不通過的原因，依檢查順序。 */
    public enum SkipReason {
        SAME_DAY("同日已買"), COOLDOWN("冷卻中"), EARNINGS("財報將至"), NO_ATR("無 ATR"),
        FULL("檔數已滿"), ZERO_SHARES("股數為 0"), ALREADY_ADDED("已加碼"), AT_LIMIT("已達上限"),
        NO_CASH("現金不足");

        private final String label;

        SkipReason(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /**
     * 觸發買進的訊號。
     *
     * @param session 「盤前」「盤中」「盤後」「收盤」
     * @param time    送出訊號的時間（美東）
     */
    public record SignalInfo(String source, int strength, String session, LocalDateTime time, BigDecimal price) {
    }

    /** 收盤、盤後訊號排入的待成交，在 fillDate 當天以第一根有成交價的 1 分鐘 K 成交。 */
    public record Pending(LocalDate signalDate, String symbol, SignalInfo signal, LocalDate fillDate) {

        /** 依訊號時間先後；時間相同時強度高的先，再依代號。 */
        public static final Comparator<Pending> ORDER = Comparator
                .comparing((Pending pending) -> pending.signal().time())
                .thenComparing(Comparator.comparingInt((Pending pending) -> pending.signal().strength()).reversed())
                .thenComparing(Pending::symbol);
    }

    /** 最近一次收盤後算出的持倉數字（目前持倉工作表的收盤欄位）。 */
    public record CloseSnapshot(BigDecimal close, BigDecimal marketValue, BigDecimal unrealized,
                                BigDecimal returnRate, Integer holdingDays) {
    }

    /**
     * 一筆買賣。
     *
     * @param time        成交時間（美東）；補算的賣出為 null
     * @param cashAfter   成交後的現金
     * @param averageCost 買進列：成交後的平均成本；賣出列：賣出前的平均成本
     * @param signal      買進列：觸發的訊號；賣出列：這個部位首次買進時的訊號
     * @param exitReason  出場原因；買進列為 null
     * @param realized    已實現損益；只有賣出列有
     * @param returnRate  已實現損益 ÷ 部位成本；只有賣出列有
     * @param holdingDays 賣出日 − 首次買進日（日曆天）；只有賣出列有
     * @param note        「補算」或 null
     */
    public record Trade(LocalDate date, LocalDateTime time, PaperGroup group, String symbol, Action action,
                        long shares, BigDecimal price, BigDecimal amount, BigDecimal fee, BigDecimal cashAfter,
                        BigDecimal averageCost, SignalInfo signal, String exitReason,
                        BigDecimal realized, BigDecimal returnRate, Integer holdingDays, String note) {
    }

    /** 每日淨值的一列（每個交易日、每組一列，收盤淨值）。 */
    public record NavRow(LocalDate date, PaperGroup group, BigDecimal cash, BigDecimal holdingsValue, BigDecimal nav,
                         BigDecimal dayPnl, BigDecimal dayReturn, BigDecimal cumulativeReturn, BigDecimal peak,
                         BigDecimal drawdown, BigDecimal maxDrawdown, int holdings, int buys, int sells,
                         BigDecimal cumulativeRealized, BigDecimal cumulativeFees, String note) {
    }

    /** 設定快照（開戶、設定變更時各一份，兩組都有）。 */
    public record SettingsSnapshot(LocalDate date, LocalDateTime time, Map<PaperGroup, PaperSettings> settings,
                                   String note) {

        public SettingsSnapshot {
            settings = Collections.unmodifiableMap(new EnumMap<>(settings));
        }
    }

    /** 成交前檢查的結果：skip 不是 null 時略過；否則照 shares 成交。 */
    public record Decision(SkipReason skip, boolean add, long shares, BigDecimal amount, BigDecimal fee) {

        static Decision skipped(SkipReason reason) {
            return new Decision(reason, false, 0, null, null);
        }
    }

    /** 一個持倉。只有 {@link PaperAccount} 會改它。 */
    public static final class Position {
        private final String symbol;
        private long shares;
        private BigDecimal averageCost;
        private BigDecimal cost;
        private final LocalDate firstBuyDate;
        private LocalDate lastBuyDate;
        private boolean added;
        private boolean timeStopChecked;
        private final SignalInfo firstSignal;
        private BigDecimal lastFillPrice;
        private CloseSnapshot close;

        /**
         * @param cost          部位成本 = Σ 買進金額 + Σ 買進手續費
         * @param lastFillPrice 最後一次買進的成交價（當天才買進的部位算盤中淨值用）
         * @param close         最近一次收盤後的數字；當天新開的部位為 null
         */
        public Position(String symbol, long shares, BigDecimal averageCost, BigDecimal cost,
                        LocalDate firstBuyDate, LocalDate lastBuyDate, boolean added, boolean timeStopChecked,
                        SignalInfo firstSignal, BigDecimal lastFillPrice, CloseSnapshot close) {
            this.symbol = symbol;
            this.shares = shares;
            this.averageCost = averageCost.setScale(4, RoundingMode.HALF_UP);
            this.cost = money(cost);
            this.firstBuyDate = firstBuyDate;
            this.lastBuyDate = lastBuyDate;
            this.added = added;
            this.timeStopChecked = timeStopChecked;
            this.firstSignal = firstSignal;
            this.lastFillPrice = lastFillPrice;
            this.close = close;
        }

        public String symbol() {
            return symbol;
        }

        public long shares() {
            return shares;
        }

        public BigDecimal averageCost() {
            return averageCost;
        }

        public BigDecimal cost() {
            return cost;
        }

        public LocalDate firstBuyDate() {
            return firstBuyDate;
        }

        public LocalDate lastBuyDate() {
            return lastBuyDate;
        }

        public boolean added() {
            return added;
        }

        public boolean timeStopChecked() {
            return timeStopChecked;
        }

        public SignalInfo firstSignal() {
            return firstSignal;
        }

        public BigDecimal lastFillPrice() {
            return lastFillPrice;
        }

        public CloseSnapshot close() {
            return close;
        }
    }

    private final BigDecimal initialCapital;
    private final LocalDate openDate;
    private final Map<PaperGroup, BigDecimal> cash = new EnumMap<>(PaperGroup.class);
    private final Map<PaperGroup, Map<String, Position>> positions = new EnumMap<>(PaperGroup.class);
    private final List<SettingsSnapshot> snapshots = new ArrayList<>();
    private final List<Trade> trades = new ArrayList<>();
    private final List<NavRow> navRows = new ArrayList<>();
    private final List<Pending> pending = new ArrayList<>();

    private PaperAccount(BigDecimal initialCapital, LocalDate openDate) {
        this.initialCapital = money(initialCapital);
        this.openDate = openDate;
        for (PaperGroup group : PaperGroup.values()) {
            cash.put(group, this.initialCapital);
            positions.put(group, new LinkedHashMap<>());
        }
    }

    /** 開戶：兩組起始資金相同（四捨五入到 0.01）。 */
    public static PaperAccount open(BigDecimal initialCapital, LocalDate openDate) {
        return new PaperAccount(initialCapital, openDate);
    }

    /**
     * 從報表還原。現金 = 每組最後一筆交易的現金餘額（沒有交易時為起始資金）。
     *
     * @param trades    依寫入順序
     * @param positions 每組的持倉，依寫入順序
     */
    public static PaperAccount restore(BigDecimal initialCapital, LocalDate openDate,
                                       List<SettingsSnapshot> snapshots, List<Trade> trades, List<NavRow> navRows,
                                       List<Pending> pending, Map<PaperGroup, List<Position>> positions) {
        PaperAccount account = new PaperAccount(initialCapital, openDate);
        account.snapshots.addAll(snapshots);
        account.trades.addAll(trades);
        account.navRows.addAll(navRows);
        account.pending.addAll(pending);
        for (Trade trade : trades) {
            account.cash.put(trade.group(), money(trade.cashAfter()));
        }
        positions.forEach((group, list) -> list.forEach(position ->
                account.positions.get(group).put(position.symbol(), position)));
        return account;
    }

    public BigDecimal initialCapital() {
        return initialCapital;
    }

    public LocalDate openDate() {
        return openDate;
    }

    public BigDecimal cash(PaperGroup group) {
        return cash.get(group);
    }

    /** 依開倉順序。 */
    public Collection<Position> positions(PaperGroup group) {
        return Collections.unmodifiableCollection(positions.get(group).values());
    }

    public Position position(PaperGroup group, String symbol) {
        return positions.get(group).get(symbol);
    }

    public List<SettingsSnapshot> snapshots() {
        return Collections.unmodifiableList(snapshots);
    }

    public List<Trade> trades() {
        return Collections.unmodifiableList(trades);
    }

    public List<NavRow> navRows() {
        return Collections.unmodifiableList(navRows);
    }

    /** 依處理順序（{@link Pending#ORDER}）。 */
    public List<Pending> pending() {
        return pending.stream().sorted(Pending.ORDER).toList();
    }

    public void addPending(Pending order) {
        pending.add(order);
    }

    public void removePending(Pending order) {
        pending.remove(order);
    }

    public void addSnapshot(SettingsSnapshot snapshot) {
        snapshots.add(snapshot);
    }

    /** 最後一份快照的設定；沒有快照時為 null。 */
    public Map<PaperGroup, PaperSettings> latestSettings() {
        return snapshots.isEmpty() ? null : snapshots.get(snapshots.size() - 1).settings();
    }

    /** 時間停損檢查過、沒有虧損，之後不再檢查。 */
    public void markTimeStopChecked(PaperGroup group, String symbol) {
        Position position = position(group, symbol);
        if (position != null) {
            position.timeStopChecked = true;
        }
    }

    // ---- 進場 ----

    /**
     * 成交前的檢查（依規格 3.3 的順序，第一個不通過的就是略過原因）與部位大小。
     *
     * @param price        成交價（已四捨五入到 0.01）
     * @param nav          盤中淨值
     * @param nextEarnings 成交日當天或之後最近的財報日；查不到時為 null
     * @param atr          這一檔的 ATR；沒有時為 null
     */
    public Decision decide(PaperGroup group, PaperSettings settings, String symbol, LocalDate fillDate,
                           BigDecimal price, BigDecimal nav, LocalDate nextEarnings, BigDecimal atr) {
        if (boughtOn(group, symbol, fillDate)) {
            return Decision.skipped(SkipReason.SAME_DAY);
        }
        LocalDate lastSell = lastSellDate(group, symbol);
        if (lastSell != null && inCooldown(lastSell, fillDate, settings.cooldownDays())) {
            return Decision.skipped(SkipReason.COOLDOWN);
        }
        if (nextEarnings != null) {
            long days = ChronoUnit.DAYS.between(fillDate, nextEarnings);
            if (days >= 0 && days <= settings.earningsDays()) {
                return Decision.skipped(SkipReason.EARNINGS);
            }
        }
        if (settings.usesAtr() && atr == null) {
            return Decision.skipped(SkipReason.NO_ATR);
        }

        Position held = position(group, symbol);
        long shares;
        if (held == null) {
            if (positions.get(group).size() >= settings.maxHoldings()) {
                return Decision.skipped(SkipReason.FULL);
            }
            shares = floorShares(nav.multiply(settings.positionSize()), price);
            if (shares <= 0) {
                return Decision.skipped(SkipReason.ZERO_SHARES);
            }
        } else {
            if (held.added) {
                return Decision.skipped(SkipReason.ALREADY_ADDED);
            }
            // 已達上限不算用掉加碼機會
            shares = floorShares(nav.multiply(settings.maxPosition()), price) - held.shares;
            if (shares <= 0) {
                return Decision.skipped(SkipReason.AT_LIMIT);
            }
        }
        BigDecimal amount = money(price.multiply(BigDecimal.valueOf(shares)));
        BigDecimal fee = fee(amount, settings.feeRate());
        if (amount.add(fee).compareTo(cash.get(group)) > 0) {
            return Decision.skipped(SkipReason.NO_CASH);
        }
        return new Decision(null, held != null, shares, amount, fee);
    }

    /** 依 {@link #decide} 的結果成交：更新現金與部位，並記一筆交易。 */
    public Trade buy(PaperGroup group, String symbol, Decision decision, BigDecimal price,
                     LocalDate date, LocalDateTime time, SignalInfo signal) {
        if (decision.skip() != null) {
            throw new IllegalArgumentException("Cannot buy a skipped decision: " + decision.skip());
        }
        BigDecimal total = decision.amount().add(decision.fee());
        BigDecimal cashAfter = cash.get(group).subtract(total);
        cash.put(group, cashAfter);
        Map<String, Position> held = positions.get(group);
        Position position = held.get(symbol);
        if (position == null) {
            position = new Position(symbol, decision.shares(), price, total, date, date, false, false,
                    signal, price, null);
            held.put(symbol, position);
        } else {
            long shares = position.shares + decision.shares();
            position.averageCost = position.averageCost.multiply(BigDecimal.valueOf(position.shares))
                    .add(decision.amount())
                    .divide(BigDecimal.valueOf(shares), 4, RoundingMode.HALF_UP);
            position.shares = shares;
            position.cost = position.cost.add(total);
            position.lastBuyDate = date;
            position.lastFillPrice = price;
            position.added = true;
        }
        Trade trade = new Trade(date, time, group, symbol, decision.add() ? Action.ADD : Action.BUY,
                decision.shares(), price, decision.amount(), decision.fee(), cashAfter, position.averageCost,
                signal, null, null, null, null, null);
        trades.add(trade);
        return trade;
    }

    // ---- 出場 ----

    /**
     * 整筆賣出一個部位。
     *
     * @param time 成交時間；補算的賣出為 null
     * @param note 「補算」或 null
     */
    public Trade sell(PaperGroup group, String symbol, BigDecimal price, BigDecimal feeRate,
                      LocalDate date, LocalDateTime time, ExitReason reason, String note) {
        Position position = positions.get(group).remove(symbol);
        if (position == null) {
            throw new IllegalArgumentException(group.label() + " does not hold " + symbol);
        }
        BigDecimal amount = money(price.multiply(BigDecimal.valueOf(position.shares)));
        BigDecimal fee = fee(amount, feeRate);
        BigDecimal proceeds = amount.subtract(fee);
        BigDecimal cashAfter = cash.get(group).add(proceeds);
        cash.put(group, cashAfter);
        BigDecimal realized = proceeds.subtract(position.cost);
        Trade trade = new Trade(date, time, group, symbol, Action.SELL, position.shares, price, amount, fee,
                cashAfter, position.averageCost, position.firstSignal, reason.label(), realized,
                ratio(realized, position.cost), (int) ChronoUnit.DAYS.between(position.firstBuyDate, date), note);
        trades.add(trade);
        return trade;
    }

    /**
     * 用一個盤中報價判斷要不要出場，依「停損 &gt; 停利 &gt; 財報前出場 &gt; 時間停損」取第一個。
     *
     * @param price           盤中報價（已四捨五入到 0.01）
     * @param atr             這一檔目前的 ATR；沒有時 ×ATR 的線不判斷
     * @param nextUnpublished 下一次還沒公布的財報（{@link #nextUnpublished}）；沒有時為 null
     */
    public static Optional<ExitReason> exitReason(Position position, PaperSettings settings, BigDecimal price,
                                                  BigDecimal atr, LocalDate today, EarningsEvent nextUnpublished) {
        Optional<BigDecimal> stop = settings.stopLine(position.averageCost, atr);
        if (stop.isPresent() && price.compareTo(stop.get()) <= 0) {
            return Optional.of(ExitReason.STOP);
        }
        Optional<BigDecimal> takeProfit = settings.takeProfitLine(position.averageCost, atr);
        if (takeProfit.isPresent() && price.compareTo(takeProfit.get()) >= 0) {
            return Optional.of(ExitReason.TAKE_PROFIT);
        }
        if (nextUnpublished != null && !today.isBefore(earningsExitDate(nextUnpublished))
                && !published(nextUnpublished, today)) {
            return Optional.of(ExitReason.EARNINGS);
        }
        if (timeStopDue(position, settings, today) && price.compareTo(position.averageCost) < 0) {
            return Optional.of(ExitReason.TIME_STOP);
        }
        return Optional.empty();
    }

    /** 今天要做時間停損檢查（到了檢查日或錯過了，而且還沒檢查過）。 */
    public static boolean timeStopDue(Position position, PaperSettings settings, LocalDate today) {
        return !position.timeStopChecked
                && !today.isBefore(timeStopDate(position.firstBuyDate, settings.timeStopDays()));
    }

    /** 時間停損檢查日 = 首次買進日 + N 天，不是交易日就順延；加碼不改變。 */
    public static LocalDate timeStopDate(LocalDate firstBuyDate, int days) {
        return TradingCalendar.onOrAfter(firstBuyDate.plusDays(days));
    }

    /** 財報前出場日：盤後公布 → 財報日當天；盤前、盤中、時段未定 → 財報日之前最近的交易日。 */
    public static LocalDate earningsExitDate(EarningsEvent event) {
        return isAfterClose(event) ? event.date() : TradingCalendar.previous(event.date());
    }

    /** 到 today 為止財報是否已經公布：盤後公布的，財報日之後才算；其他的財報日當天就算。 */
    public static boolean published(EarningsEvent event, LocalDate today) {
        return isAfterClose(event) ? today.isAfter(event.date()) : !today.isBefore(event.date());
    }

    /** 依日期排序的財報中，第一個到 today 還沒公布的。 */
    public static EarningsEvent nextUnpublished(List<EarningsEvent> events, LocalDate today) {
        return events.stream()
                .filter(event -> !published(event, today))
                .min(Comparator.comparing(EarningsEvent::date))
                .orElse(null);
    }

    private static boolean isAfterClose(EarningsEvent event) {
        return "amc".equals(event.hour());
    }

    /** 冷卻：最近一次賣出日 D 當天，以及之後 N 個交易日內都不買。 */
    public static boolean inCooldown(LocalDate lastSell, LocalDate fillDate, int days) {
        return !fillDate.isBefore(lastSell) && !fillDate.isAfter(TradingCalendar.plusTradingDays(lastSell, days));
    }

    /** 這一組今天是否已經買進（含加碼）過這一檔。 */
    public boolean boughtOn(PaperGroup group, String symbol, LocalDate date) {
        return trades.stream().anyMatch(trade -> trade.group() == group && trade.symbol().equals(symbol)
                && trade.action() != Action.SELL && trade.date().equals(date));
    }

    /** 這一組最近一次賣出這一檔的日期；沒賣過時為 null。 */
    public LocalDate lastSellDate(PaperGroup group, String symbol) {
        return trades.stream()
                .filter(trade -> trade.group() == group && trade.symbol().equals(symbol)
                        && trade.action() == Action.SELL)
                .map(Trade::date)
                .max(Comparator.naturalOrder())
                .orElse(null);
    }

    // ---- 淨值 ----

    /**
     * 盤中淨值 = 現金 + Σ（持股數 × 當下價格）。
     *
     * @param prices 代號 → 價格（呼叫端已依「最新成交 → 當天買進的成交價 → 前一交易日收盤」決定）
     */
    public BigDecimal nav(PaperGroup group, Map<String, BigDecimal> prices) {
        BigDecimal total = cash.get(group);
        for (Position position : positions.get(group).values()) {
            BigDecimal price = prices.getOrDefault(position.symbol, position.averageCost);
            total = total.add(price.multiply(BigDecimal.valueOf(position.shares)));
        }
        return money(total);
    }

    /**
     * 收盤後：用當日收盤算這一組的每日淨值（同一天、同一組已有的列會被取代），並更新持倉的收盤數字。
     *
     * @param closes 代號 → 當日收盤；缺的代號用平均成本
     * @param note   「補寫」或 null
     */
    public NavRow closeDay(PaperGroup group, LocalDate date, Map<String, BigDecimal> closes, String note) {
        BigDecimal holdingsValue = BigDecimal.ZERO;
        for (Position position : positions.get(group).values()) {
            BigDecimal close = closes.getOrDefault(position.symbol, position.averageCost);
            BigDecimal marketValue = money(close.multiply(BigDecimal.valueOf(position.shares)));
            BigDecimal unrealized = marketValue.subtract(position.cost);
            position.close = new CloseSnapshot(close, marketValue, unrealized, ratio(unrealized, position.cost),
                    (int) ChronoUnit.DAYS.between(position.firstBuyDate, date));
            holdingsValue = holdingsValue.add(marketValue);
        }
        BigDecimal currentCash = cash.get(group);
        BigDecimal nav = money(currentCash.add(holdingsValue));

        NavRow previous = previousNav(group, date);
        BigDecimal previousNav = previous == null ? initialCapital : previous.nav();
        BigDecimal previousPeak = previous == null ? initialCapital : previous.peak();
        BigDecimal previousMaxDrawdown = previous == null ? BigDecimal.ZERO : previous.maxDrawdown();
        BigDecimal peak = previousPeak.max(nav);
        BigDecimal drawdown = ratio(nav.subtract(peak), peak);

        int buys = 0;
        int sells = 0;
        BigDecimal realized = BigDecimal.ZERO;
        BigDecimal fees = BigDecimal.ZERO;
        for (Trade trade : trades) {
            if (trade.group() != group || trade.date().isAfter(date)) {
                continue;
            }
            fees = fees.add(trade.fee());
            if (trade.action() == Action.SELL) {
                realized = realized.add(trade.realized());
            }
            if (trade.date().equals(date)) {
                if (trade.action() == Action.SELL) {
                    sells++;
                } else {
                    buys++;
                }
            }
        }

        NavRow row = new NavRow(date, group, currentCash, money(holdingsValue), nav,
                nav.subtract(previousNav), ratio(nav.subtract(previousNav), previousNav),
                ratio(nav.subtract(initialCapital), initialCapital), peak, drawdown,
                previousMaxDrawdown.min(drawdown), positions.get(group).size(), buys, sells,
                money(realized), money(fees), note);
        navRows.removeIf(existing -> existing.group() == group && existing.date().equals(date));
        navRows.add(row);
        navRows.sort(Comparator.comparing(NavRow::date).thenComparing(NavRow::group));
        return row;
    }

    /** 這一組 date 之前最後一列每日淨值；沒有時為 null。 */
    public NavRow previousNav(PaperGroup group, LocalDate date) {
        NavRow previous = null;
        for (NavRow row : navRows) {
            if (row.group() == group && row.date().isBefore(date)) {
                previous = row;
            }
        }
        return previous;
    }

    /** 每日淨值最後一列的日期（任一組）；沒有時為 null。 */
    public LocalDate lastNavDate() {
        return navRows.stream().map(NavRow::date).max(Comparator.naturalOrder()).orElse(null);
    }

    // ---- 共用算式 ----

    /** 手續費 = 成交金額 × 費率，四捨五入到 0.01，沒有最低收費。 */
    public static BigDecimal fee(BigDecimal amount, BigDecimal rate) {
        return money(amount.multiply(rate));
    }

    /** 四捨五入到 0.01（成交價、金額）。 */
    public static BigDecimal money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    static long floorShares(BigDecimal budget, BigDecimal price) {
        return budget.divide(price, 0, RoundingMode.FLOOR).longValueExact();
    }

    static BigDecimal ratio(BigDecimal numerator, BigDecimal denominator) {
        return denominator.signum() == 0 ? BigDecimal.ZERO
                : numerator.divide(denominator, RATIO_SCALE, RoundingMode.HALF_UP);
    }
}
