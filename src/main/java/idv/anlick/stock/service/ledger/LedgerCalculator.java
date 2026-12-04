package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerData.DailyAsset;
import idv.anlick.stock.service.ledger.LedgerData.MonthlyAsset;
import idv.anlick.stock.service.ledger.LedgerData.Stock;
import idv.anlick.stock.service.ledger.LedgerData.Transaction;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * 帳本的純計算：只靠輸入資料與外部給的即時價格，算出每筆交易的欄位、持股、Dashboard、每月與每日數字。
 * 用 double 計算、中間不四捨五入；空白的數字當 0，空白的結果用 null 表示。
 * 一律照規則算，不模仿活頁簿個別儲存格的公式錯誤。
 */
public final class LedgerCalculator {

    /** 股數差額的絕對值小於這個值，就當作 0（零股加減的浮點誤差）。 */
    static final double SHARE_EPSILON = 1e-8;
    public static final String OVERSOLD = "⚠ 超賣";
    /** Cash Flow、Performance 至少算幾個月（從績效起始月份開始）。 */
    static final int MONTHS = 24;

    public enum Type {
        BUY, SELL, DIVIDEND, DEPOSIT, WITHDRAW, INTEREST, FEE, TAX;

        /** 不分大小寫、不去空白（和 Calc 的 = 相同）；未知類型為 null。 */
        static Type find(String text) {
            for (Type type : values()) {
                if (text != null && type.name().equals(text.toUpperCase(Locale.ROOT))) {
                    return type;
                }
            }
            return null;
        }
    }

    /** @param check 「⚠ 超賣」或 null */
    public record TransactionResult(double sharesChange, Double sharesBefore, Double averageBefore,
                                    Double averageAfter, double realized, double cashFlow, Double sharesAfter,
                                    String check) {
    }

    /** 沒有現價而且持有中時，和市值有關的欄位是 null。 */
    public record HoldingResult(String ticker, double shares, double averageCost, Double price, double costBasis,
                                Double marketValue, Double unrealized, Double netUnrealized, Double unrealizedReturn,
                                double realized, double dividends, Double totalProfit, Double allocation,
                                Double allocationGap, Double marketValueTwd) {

        boolean isHeld() {
            return shares != 0;
        }
    }

    public record DashboardResult(Double marketValue, double cash, Double totalUsd, double netDeposits,
                                  Double totalProfit, Double totalReturn, Double unrealized, double realized,
                                  double dividends, Double totalTwd, double effectiveRate) {
    }

    public record CashFlowMonth(YearMonth month, double deposits, double withdrawals, double buys, double sells,
                                double dividends, double costs, double net, double cumulative) {
    }

    /** @param profit 期末總資產空白時為 null（月報酬率則是 0） */
    public record PerformanceMonth(YearMonth month, double netDeposits, Double profit, double monthlyReturn) {
    }

    /**
     * @param dailyChanges 和每日總資產同順序；第一筆與總資產空白的紀錄是 null
     */
    public record Result(List<TransactionResult> transactions, List<HoldingResult> holdings,
                         DashboardResult dashboard, List<CashFlowMonth> cashFlow,
                         List<PerformanceMonth> performance, List<Double> dailyChanges) {
    }

    private LedgerCalculator() {
    }

    /** @param livePrices 代號（大寫、去空白）→ 即時價格；沒有報價的代號不放 */
    public static Result calculate(LedgerData data, Map<String, Double> livePrices) {
        Map<String, Position> positions = new HashMap<>();
        List<TransactionResult> transactions = transactions(data.transactions(), positions);
        double rate = data.effectiveRate();
        List<HoldingResult> holdings = holdings(data, positions, livePrices, rate);
        List<CashFlowMonth> cashFlow = cashFlow(data, transactions);
        return new Result(transactions, holdings, dashboard(data, transactions, holdings, rate), cashFlow,
                performance(data, cashFlow), dailyChanges(data, transactions));
    }

    // ---- 交易 ----

    /** 一檔股票到目前為止的累計。 */
    private static final class Position {
        double shares;
        double average;
        double realized;
        double dividends;
    }

    private static List<TransactionResult> transactions(List<Transaction> rows, Map<String, Position> positions) {
        List<TransactionResult> results = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            Transaction row = rows.get(i);
            Type type = Type.find(row.type());
            double shares = zero(row.shares());
            double price = zero(row.price());
            double costs = zero(row.fee()) + zero(row.tax());
            String ticker = LedgerData.tickerKey(row.ticker());
            Position position = ticker == null ? null : positions.computeIfAbsent(ticker, key -> new Position());

            // 沒有 Ticker 時，只有資料的第一列是 0，其他列是空白
            Double before = position != null ? Double.valueOf(position.shares) : i == 0 ? 0.0 : null;
            Double averageBefore = position != null ? Double.valueOf(position.average) : i == 0 ? 0.0 : null;
            double change = type == Type.BUY ? shares : type == Type.SELL ? -shares : 0;
            Double after = before == null ? null : Double.valueOf(snap(before + change));
            Double averageAfter = position == null ? null
                    : Double.valueOf(averageAfter(type, position, shares, price, costs));
            double realized = type == Type.SELL
                    ? (price - zero(averageBefore)) * shares - zero(row.fee()) - zero(row.tax()) : 0;
            double cashFlow = cashFlow(type, shares * price, row);
            String check = type == Type.SELL && before != null && shares - before >= SHARE_EPSILON ? OVERSOLD : null;
            results.add(new TransactionResult(change, before, averageBefore, averageAfter, realized, cashFlow, after,
                    check));

            if (position != null) {
                position.shares = after;
                position.average = averageAfter;
                position.realized += realized;
                position.dividends += type == Type.DIVIDEND ? cashFlow : 0;
            }
        }
        return results;
    }

    private static double averageAfter(Type type, Position position, double shares, double price, double costs) {
        if (type == Type.BUY) {
            double total = snap(position.shares + shares);
            return total == 0 ? 0 : (position.shares * position.average + shares * price + costs) / total;
        }
        if (type == Type.SELL) {
            return position.shares - shares < SHARE_EPSILON ? 0 : position.average;
        }
        return position.average;
    }

    private static double cashFlow(Type type, double gross, Transaction row) {
        double amount = zero(row.amount());
        double fee = zero(row.fee());
        double tax = zero(row.tax());
        if (type == null) {
            return 0;
        }
        return switch (type) {
            case BUY -> -(gross + fee + tax);
            case SELL -> gross - fee - tax;
            case DIVIDEND -> amount - fee - tax;
            case DEPOSIT, INTEREST -> amount;
            case WITHDRAW, FEE, TAX -> -Math.abs(amount);
        };
    }

    // ---- 持股與 Dashboard ----

    private static List<HoldingResult> holdings(LedgerData data, Map<String, Position> positions,
                                                Map<String, Double> livePrices, double rate) {
        double totalValue = 0;
        boolean unknownValue = false;
        for (Stock stock : data.stocks()) {
            Double value = marketValue(shares(positions, stock), price(stock, livePrices));
            unknownValue |= value == null;
            totalValue += zero(value);
        }
        List<HoldingResult> results = new ArrayList<>();
        for (Stock stock : data.stocks()) {
            Position position = positions.getOrDefault(LedgerData.tickerKey(stock.ticker()), new Position());
            double shares = position.shares;
            Double price = price(stock, livePrices);
            Double value = marketValue(shares, price);
            double costBasis = shares * position.average;
            Double unrealized = value == null ? null : Double.valueOf(value - costBasis);
            Double allocation = unknownValue ? null : Double.valueOf(divide(value, totalValue));
            results.add(new HoldingResult(stock.ticker(), shares, position.average, price, costBasis, value,
                    unrealized,
                    value == null ? null : Double.valueOf(unrealized - value * data.feeRate()),
                    value == null ? null : Double.valueOf(divide(unrealized, costBasis)),
                    position.realized, position.dividends,
                    value == null ? null : Double.valueOf(unrealized + position.realized + position.dividends),
                    allocation,
                    allocation == null ? null : Double.valueOf(allocation - zero(stock.targetAllocation())),
                    value == null ? null : Double.valueOf(value * rate)));
        }
        return results;
    }

    private static double shares(Map<String, Position> positions, Stock stock) {
        Position position = positions.get(LedgerData.tickerKey(stock.ticker()));
        return position == null ? 0 : position.shares;
    }

    /** 手動價格（填 0 也算有填），沒填才用即時價格；都沒有時為 null。 */
    static Double price(Stock stock, Map<String, Double> livePrices) {
        return stock.manualPrice() != null ? stock.manualPrice()
                : livePrices.get(LedgerData.tickerKey(stock.ticker()));
    }

    /** 沒有現價時：沒有持股是 0，持有中是 null（不能當 0）。 */
    private static Double marketValue(double shares, Double price) {
        if (shares == 0) {
            return 0.0;
        }
        return price == null ? null : Double.valueOf(shares * price);
    }

    private static DashboardResult dashboard(LedgerData data, List<TransactionResult> transactions,
                                             List<HoldingResult> holdings, double rate) {
        double cash = transactions.stream().mapToDouble(TransactionResult::cashFlow).sum();
        double netDeposits = sum(data, transactions, EnumSet.of(Type.DEPOSIT, Type.WITHDRAW), null);
        double realized = holdings.stream().mapToDouble(HoldingResult::realized).sum();
        double dividends = holdings.stream().mapToDouble(HoldingResult::dividends).sum();
        if (holdings.stream().anyMatch(holding -> holding.marketValue() == null)) {
            return new DashboardResult(null, cash, null, netDeposits, null, null, null, realized, dividends, null,
                    rate);
        }
        double value = holdings.stream().mapToDouble(HoldingResult::marketValue).sum();
        double unrealized = holdings.stream().mapToDouble(HoldingResult::unrealized).sum();
        double total = value + cash;
        double profit = total - netDeposits;
        return new DashboardResult(value, cash, total, netDeposits, profit, divide(profit, netDeposits), unrealized,
                realized, dividends, total * rate, rate);
    }

    // ---- 每月、每日 ----

    private static List<CashFlowMonth> cashFlow(LedgerData data, List<TransactionResult> transactions) {
        YearMonth start = data.startMonth();
        List<CashFlowMonth> months = new ArrayList<>();
        double cumulative = 0;
        int count = start == null ? 0 : months(data, start);
        for (int i = 0; i < count; i++) {
            YearMonth month = start.plusMonths(i);
            double deposits = sum(data, transactions, EnumSet.of(Type.DEPOSIT), month);
            // 0 - x 而不是 -x：沒有交易時是 0，不是 -0
            double withdrawals = 0 - sum(data, transactions, EnumSet.of(Type.WITHDRAW), month);
            cumulative += deposits - withdrawals;
            months.add(new CashFlowMonth(month, deposits, withdrawals,
                    0 - sum(data, transactions, EnumSet.of(Type.BUY), month),
                    sum(data, transactions, EnumSet.of(Type.SELL), month),
                    sum(data, transactions, EnumSet.of(Type.DIVIDEND), month),
                    0 - sum(data, transactions, EnumSet.of(Type.FEE, Type.TAX), month),
                    sum(data, transactions, EnumSet.allOf(Type.class), month), cumulative));
        }
        return months;
    }

    /**
     * 月份數（規格階段 3 第 11 節）：至少 {@link #MONTHS} 個月；最晚的交易或期末總資產在更後面時，延伸到那個月。
     * 早於起始月份的資料不算。
     */
    static int months(LedgerData data, YearMonth start) {
        YearMonth last = start;
        for (Transaction row : data.transactions()) {
            if (row.date() != null && YearMonth.from(row.date()).isAfter(last)) {
                last = YearMonth.from(row.date());
            }
        }
        for (MonthlyAsset asset : data.monthlyAssets()) {
            if (asset.month() != null && asset.month().isAfter(last)) {
                last = asset.month();
            }
        }
        long span = start.until(last, ChronoUnit.MONTHS) + 1;
        return (int) Math.max(MONTHS, span);
    }

    /** 指定類型的現金流加總；month 為 null 時不限月份。 */
    private static double sum(LedgerData data, List<TransactionResult> transactions, Set<Type> types,
                              YearMonth month) {
        double total = 0;
        for (int i = 0; i < transactions.size(); i++) {
            Transaction row = data.transactions().get(i);
            Type type = Type.find(row.type());
            if (type != null && types.contains(type) && (month == null || YearMonth.from(row.date()).equals(month))) {
                total += transactions.get(i).cashFlow();
            }
        }
        return total;
    }

    private static List<PerformanceMonth> performance(LedgerData data, List<CashFlowMonth> cashFlow) {
        Map<YearMonth, Double> endings = new HashMap<>();
        for (MonthlyAsset asset : data.monthlyAssets()) {
            endings.put(asset.month(), asset.totalUsd());
        }
        List<PerformanceMonth> months = new ArrayList<>();
        double previous = 0;
        for (CashFlowMonth flow : cashFlow) {
            double net = flow.deposits() - flow.withdrawals();
            Double ending = endings.get(flow.month());
            Double profit = ending == null ? null : Double.valueOf(ending - previous - net);
            months.add(new PerformanceMonth(flow.month(), net, profit,
                    profit == null ? 0 : divide(profit, previous + net)));
            previous = zero(ending);
        }
        return months;
    }

    /** 本日 − 前一筆 − (前一筆日期, 本筆日期] 的淨出入金；依日期由舊到新，總資產空白的紀錄不當前一筆。 */
    private static List<Double> dailyChanges(LedgerData data, List<TransactionResult> transactions) {
        List<DailyAsset> assets = data.dailyAssets();
        Double[] changes = new Double[assets.size()];
        List<Integer> order = dailyOrder(assets);
        for (int i = 1; i < order.size(); i++) {
            DailyAsset previous = assets.get(order.get(i - 1));
            DailyAsset current = assets.get(order.get(i));
            changes[order.get(i)] = current.totalUsd() - previous.totalUsd()
                    - netDeposits(data, transactions, previous.date(), current.date());
        }
        List<Double> result = new ArrayList<>();
        for (Double change : changes) {
            result.add(change);
        }
        return result;
    }

    /** 每日增減的「前一筆」順序：總資產不是空白的紀錄（索引），依日期由舊到新，同一天照原本的順序。 */
    static List<Integer> dailyOrder(List<DailyAsset> assets) {
        return IntStream.range(0, assets.size()).boxed()
                .filter(i -> assets.get(i).totalUsd() != null)
                .sorted(Comparator.comparing(i -> assets.get(i).date())).toList();
    }

    private static double netDeposits(LedgerData data, List<TransactionResult> transactions, LocalDate after,
                                      LocalDate to) {
        double total = 0;
        for (int i = 0; i < transactions.size(); i++) {
            Transaction row = data.transactions().get(i);
            Type type = Type.find(row.type());
            if ((type == Type.DEPOSIT || type == Type.WITHDRAW) && row.date().isAfter(after)
                    && !row.date().isAfter(to)) {
                total += transactions.get(i).cashFlow();
            }
        }
        return total;
    }

    // ---- 小工具 ----

    private static double zero(Double value) {
        return value == null ? 0 : value;
    }

    private static double snap(double shares) {
        return Math.abs(shares) < SHARE_EPSILON ? 0 : shares;
    }

    private static double divide(double numerator, double denominator) {
        return denominator == 0 ? 0 : numerator / denominator;
    }
}
