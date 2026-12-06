package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerCalculator.CashFlowMonth;
import idv.anlick.stock.service.ledger.LedgerCalculator.HoldingResult;
import idv.anlick.stock.service.ledger.LedgerCalculator.PerformanceMonth;
import idv.anlick.stock.service.ledger.LedgerCalculator.TransactionResult;
import idv.anlick.stock.service.ledger.LedgerData.DailyAsset;
import idv.anlick.stock.service.ledger.LedgerData.MonthlyAsset;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * 網頁的帳本資料（{@code GET /api/ledger}）：每次都從資料庫重新讀輸入資料與 prices 表，用 {@link LedgerCalculator} 算，
 * 即時價格就是 prices 表的價格。只讀，不寫入任何檔案、不升級版本、不存比對紀錄。
 * <ul>
 *   <li>讀取來源（{@code source.readFrom}）是 xlsx：讀 portfolio-now.xlsx 的修改時間（比資料庫匯入的版本新時提醒）；
 *       並行期的比對開著時，也讀它的內容（{@link LedgerComparison.Workbook}），和這次讀到的資料庫快照比對
 *       （{@code compare.live}）。xlsx 與資料庫都沒變時沿用上一次的比對結果。</li>
 *   <li>讀取來源是 sqlite：完全不碰 portfolio-now.xlsx（不讀內容、也不讀修改時間），沒有比對。</li>
 * </ul>
 * <p>
 * 值都是 JSON 可以直接輸出的型別：數字、文字、布林、null（空白不會變成 0 或空字串）；日期 yyyy-MM-dd、月份 yyyy-MM、
 * 時間 UTC ISO-8601。NaN 與無限大輸出成 null。備註、Order ID 保留原本的型別。
 * 輸入資料的每一列都帶 seq（網頁記帳用它指定哪一列，見 {@link LedgerEditor}）；revision 是寫入時要帶回來的版本號。
 * <p>
 * 排除交易試算（{@code POST /api/ledger/what-if}，{@link #whatIf}）：同一個唯讀快照，回應是 {@code GET} 的全部欄位加上
 * {@code whatIf}（把指定 seq 的交易拿掉、其他照帳本順序重算的持股與 Dashboard）。不寫入、不記住排除了哪些交易。
 */
@Component
public class LedgerApi {

    private static final List<String> TRANSACTION_KEYS = LedgerTable.TRANSACTIONS.keys();
    private static final List<String> STOCK_KEYS = LedgerTable.STOCKS.keys();
    private static final List<String> SETTING_KEYS = LedgerTable.SETTINGS.keys();
    private static final List<String> DAILY_KEYS = LedgerTable.DAILY_ASSETS.keys();
    private static final List<String> MONTHLY_KEYS = LedgerTable.MONTHLY_ASSETS.keys();
    private static final DateTimeFormatter WARNING_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final LedgerDatabase database;
    private final Path workbook;
    private final boolean sqlite;
    private final boolean comparing;
    private final int requiredDays;
    private final LedgerComparison.Workbook workbookSide;
    private final Clock clock;
    /** 上一次的即時比對（xlsx 與資料庫都沒變時沿用）；無法比對的結果不留。 */
    private Live lastLive;

    @Autowired
    public LedgerApi(LedgerDatabase database, LedgerReadSettings settings, LedgerComparison.Workbook workbookSide,
                     Clock clock) {
        this(database, settings.workbook(), settings.sqlite(), settings.comparing(), settings.requiredDays(),
                workbookSide, clock);
    }

    /** 讀取來源是 xlsx、沒有並行期的比對（測試與匯出的工具用）。 */
    public LedgerApi(LedgerDatabase database, String workbook, Clock clock) {
        this(database, Path.of(workbook.strip()).toAbsolutePath().normalize(), false, false, 1, null, clock);
    }

    private LedgerApi(LedgerDatabase database, Path workbook, boolean sqlite, boolean comparing, int requiredDays,
                      LedgerComparison.Workbook workbookSide, Clock clock) {
        this.database = database;
        this.workbook = workbook;
        this.sqlite = sqlite;
        this.comparing = comparing && !sqlite && workbookSide != null;
        this.requiredDays = requiredDays;
        this.workbookSide = workbookSide;
        this.clock = clock;
    }

    public Path databaseFile() {
        return database.file();
    }

    /** 測試用的替身可以換掉計算（規格 2b AC-4）。 */
    protected LedgerCalculator.Result calculate(LedgerData data, Map<String, Double> livePrices) {
        return LedgerCalculator.calculate(data, livePrices);
    }

    /** 讀資料庫並算出全部數字；資料庫不存在、版本不認得、讀取失敗時丟出例外（不建立、不修改任何檔案）。 */
    public Map<String, Object> ledger() throws LedgerDatabaseException {
        return build(database.read(), clock.instant(), workbookModified());
    }

    /**
     * 排除交易試算：和 {@link #ledger()} 相同的一次唯讀快照與全部欄位（鍵的順序相同），最後多一個 {@code whatIf}。
     * 不在 Transactions 的 seq 不是錯誤，列在 {@code whatIf.ignored}。不寫入、不保存 exclude。
     *
     * @param exclude 要排除的交易 seq（呼叫端已經檢查過都是 1 以上的整數；可以是空的、可以重複）
     */
    public Map<String, Object> whatIf(Collection<Integer> exclude) throws LedgerDatabaseException {
        LedgerDatabase.Snapshot snapshot = database.read();
        Instant now = clock.instant();
        Instant workbookModified = workbookModified();
        LedgerData data = LedgerData.of(snapshot.contents().rows());
        LedgerCalculator.Result actual = calculate(data, snapshot.live());
        Map<String, Object> json = build(snapshot, data, actual, now, workbookModified);
        json.put("whatIf", whatIf(snapshot, data, actual, exclude));
        return json;
    }

    /** 匯出 xlsx 用：和 {@code GET} 相同的唯讀快照（一個讀取交易，讀完就關閉連線）。 */
    LedgerDatabase.Snapshot snapshot() throws LedgerDatabaseException {
        return database.read();
    }

    /** {@code GET} 與匯出共用的 warnings（例如 portfolio-now.xlsx 比資料庫匯入的版本新；sqlite 模式沒有）。 */
    List<String> warnings(LedgerStore.Meta meta) {
        return warnings(meta, workbookModified());
    }

    private List<String> warnings(LedgerStore.Meta meta, Instant workbookModified) {
        List<String> warnings = new ArrayList<>();
        if (newer(meta, workbookModified)) {
            warnings.add(workbook.getFileName() + " 在 " + local(workbookModified) + " 存過檔，比資料庫匯入的版本新。"
                    + "網頁顯示的是 " + local(meta.importedAt()) + " 匯入的資料；"
                    + "要更新請重新匯入（LEDGER_IMPORT_REPLACE=true，見 TRADING_GUIDE §2.12）");
        }
        return warnings;
    }

    /** 晚超過 1 秒才算比較新（存檔時間的精度與複製檔案時的誤差）。網頁記過帳之後不再提醒：重新匯入會被擋下。 */
    private static boolean newer(LedgerStore.Meta meta, Instant workbookModified) {
        return !meta.webEdited() && workbookModified != null
                && workbookModified.isAfter(meta.sourceModified().plusSeconds(1));
    }

    /** portfolio-now.xlsx 現在的修改時間；不存在、讀不到或讀取來源是 sqlite（不碰 xlsx）時為 null。 */
    private Instant workbookModified() {
        if (sqlite) {
            return null;
        }
        try {
            return Files.isRegularFile(workbook) ? Files.getLastModifiedTime(workbook).toInstant() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    Map<String, Object> build(LedgerDatabase.Snapshot snapshot, Instant now, Instant workbookModified) {
        LedgerData data = LedgerData.of(snapshot.contents().rows());
        return build(snapshot, data, calculate(data, snapshot.live()), now, workbookModified);
    }

    /** {@code GET} 與試算共用：照帳本全部交易算出的結果（實際）組成 JSON。 */
    private Map<String, Object> build(LedgerDatabase.Snapshot snapshot, LedgerData data, LedgerCalculator.Result result,
                                      Instant now, Instant workbookModified) {
        Map<LedgerTable, List<List<Object>>> rows = snapshot.contents().rows();
        LedgerStore.Meta meta = snapshot.contents().meta();

        Map<String, LedgerDatabase.PriceRow> priceRows = snapshot.priceRows();
        Map<String, Double> live = snapshot.live();
        Map<LedgerTable, List<Integer>> seqs = snapshot.contents().seqs();

        boolean newer = newer(meta, workbookModified);
        List<String> warnings = warnings(meta, workbookModified);

        Map<String, Object> json = new LinkedHashMap<>();
        json.put("generatedAt", now.toString());
        json.put("revision", meta.revision());
        json.put("source", source(meta, workbookModified, newer, sqlite));
        json.put("settings", rows(SETTING_KEYS, rows.get(LedgerTable.SETTINGS), seqs.get(LedgerTable.SETTINGS)));
        json.put("effectiveRate", number(data.effectiveRate()));
        json.put("feeRate", number(data.feeRate()));
        json.put("stocks", stocks(rows.get(LedgerTable.STOCKS), seqs.get(LedgerTable.STOCKS), data, priceRows, live));
        json.put("transactions", transactions(rows.get(LedgerTable.TRANSACTIONS), seqs.get(LedgerTable.TRANSACTIONS),
                result.transactions()));
        json.put("holdings", holdings(rows.get(LedgerTable.STOCKS), result.holdings()));
        json.put("dashboard", dashboard(result.dashboard()));
        json.put("cashFlow", result.cashFlow().stream().map(LedgerApi::cashFlow).toList());
        json.put("performance", performance(data, result));
        json.put("dailyAssets", dailyAssets(rows.get(LedgerTable.DAILY_ASSETS), seqs.get(LedgerTable.DAILY_ASSETS), data,
                result.dailyChanges()));
        json.put("monthlyAssets", rows(MONTHLY_KEYS, rows.get(LedgerTable.MONTHLY_ASSETS),
                seqs.get(LedgerTable.MONTHLY_ASSETS)));
        json.put("prices", snapshot.prices().stream().map(LedgerApi::price).toList());
        json.put("missingPrices", missingPrices(result));
        json.put("warnings", warnings);
        json.put("compare", compare(snapshot, result, now));
        return json;
    }

    /** 持有中（股數不是 0）而且沒有現價的股票，依股票清單順序。 */
    private static List<String> missingPrices(LedgerCalculator.Result result) {
        return result.holdings().stream()
                .filter(holding -> holding.shares() != 0 && holding.price() == null)
                .map(HoldingResult::ticker).toList();
    }

    // ---- 排除交易試算（POST /api/ledger/what-if）----

    /**
     * 把 seq 在 exclude 裡的交易拿掉，其他列的順序、股票清單、設定、每日與每月總資產、prices 表都不變，用同一個
     * {@link #calculate} 重算。超賣照計算器的規則算，不自動排除。
     */
    private Map<String, Object> whatIf(LedgerDatabase.Snapshot snapshot, LedgerData data,
                                       LedgerCalculator.Result actual, Collection<Integer> exclude) {
        Map<LedgerTable, List<List<Object>>> rows = snapshot.contents().rows();
        List<List<Object>> transactions = rows.get(LedgerTable.TRANSACTIONS);
        List<Integer> seqs = snapshot.contents().seqs().get(LedgerTable.TRANSACTIONS);
        Set<Integer> present = new HashSet<>(seqs);
        TreeSet<Integer> requested = new TreeSet<>(exclude);
        List<Integer> excluded = requested.stream().filter(present::contains).toList();
        List<Integer> ignored = requested.stream().filter(seq -> !present.contains(seq)).toList();
        Set<Integer> removed = new HashSet<>(excluded);

        // 留下的列：原本的位置（對照實際的計算結果）
        List<Integer> kept = new ArrayList<>();
        List<List<Object>> keptRows = new ArrayList<>();
        for (int i = 0; i < transactions.size(); i++) {
            if (!removed.contains(seqs.get(i))) {
                kept.add(i);
                keptRows.add(transactions.get(i));
            }
        }
        Map<LedgerTable, List<List<Object>>> trialRows = new EnumMap<>(LedgerTable.class);
        trialRows.putAll(rows);
        trialRows.put(LedgerTable.TRANSACTIONS, keptRows);
        LedgerCalculator.Result trial = calculate(LedgerData.of(trialRows), snapshot.live());

        // 因為排除才超賣：試算的「檢查」是超賣，實際的不是
        List<Integer> oversold = new ArrayList<>();
        for (int k = 0; k < kept.size(); k++) {
            int index = kept.get(k);
            if (LedgerCalculator.OVERSOLD.equals(trial.transactions().get(k).check())
                    && !LedgerCalculator.OVERSOLD.equals(actual.transactions().get(index).check())) {
                oversold.add(seqs.get(index));
            }
        }
        oversold.sort(null);

        Map<String, Object> json = new LinkedHashMap<>();
        json.put("excluded", excluded);
        json.put("ignored", ignored);
        json.put("dashboard", dashboard(trial.dashboard()));
        json.put("holdings", holdings(rows.get(LedgerTable.STOCKS), trial.holdings()));
        json.put("missingPrices", missingPrices(trial));
        json.put("oversold", oversold);
        json.put("affected", affected(data, transactions, seqs, removed, new HashSet<>(oversold)));
        return json;
    }

    /**
     * 受影響的股票（依股票清單順序，只列有排除的）：排除的交易裡類型是 BUY、SELL、DIVIDEND（和計算器一樣不分大小寫）、
     * Ticker 和這一檔相同（{@link LedgerData#tickerKey}）的筆數，以及因為排除才超賣的交易裡有沒有這一檔。
     */
    private static List<Map<String, Object>> affected(LedgerData data, List<List<Object>> transactions,
                                                      List<Integer> seqs, Set<Integer> removed,
                                                      Set<Integer> oversold) {
        Map<String, Integer> counts = new HashMap<>();
        Set<String> oversoldTickers = new HashSet<>();
        for (int i = 0; i < transactions.size(); i++) {
            LedgerData.Transaction row = data.transactions().get(i);
            String key = LedgerData.tickerKey(row.ticker());
            if (key == null) {
                continue;
            }
            LedgerCalculator.Type type = LedgerCalculator.Type.find(row.type());
            if (removed.contains(seqs.get(i)) && (type == LedgerCalculator.Type.BUY
                    || type == LedgerCalculator.Type.SELL || type == LedgerCalculator.Type.DIVIDEND)) {
                counts.merge(key, 1, Integer::sum);
            }
            if (oversold.contains(seqs.get(i))) {
                oversoldTickers.add(key);
            }
        }
        List<Map<String, Object>> affected = new ArrayList<>();
        for (LedgerData.Stock stock : data.stocks()) {
            String key = LedgerData.tickerKey(stock.ticker());
            int count = key == null ? 0 : counts.getOrDefault(key, 0);
            if (count > 0) {
                Map<String, Object> json = new LinkedHashMap<>();
                json.put("ticker", stock.ticker());
                json.put("excluded", count);
                json.put("oversold", oversoldTickers.contains(key));
                affected.add(json);
            }
        }
        return affected;
    }

    // ---- 並行期的比對（規格階段 4 第 3.3 節）----

    /** xlsx 的存檔時間與大小；不存在或讀不到時是 null 與 -1。 */
    private record Stamp(Instant modified, long size) {
    }

    /** 即時比對的快取鍵：xlsx（路徑、修改時間、大小）與資料庫（revision、匯入時間）。 */
    private record LiveKey(Path workbook, Stamp stamp, long revision, Instant importedAt) {
    }

    private record Live(LiveKey key, Map<String, Object> json) {
    }

    /** 讀取來源是 xlsx 而且比對開著時才有；其他情況是 null。 */
    private Map<String, Object> compare(LedgerDatabase.Snapshot snapshot, LedgerCalculator.Result result,
                                        Instant now) {
        if (!comparing) {
            return null;
        }
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("requiredDays", requiredDays);
        json.put("streak", LedgerComparison.streak(snapshot.checks()));
        LedgerComparison.Recorded latest = LedgerComparison.latest(snapshot.checks());
        Map<String, Object> recorded = null;
        if (latest != null) {
            recorded = new LinkedHashMap<>();
            recorded.put("date", latest.date().toString());
            recorded.put("differences", latest.differences());
        }
        json.put("lastRecorded", recorded);
        json.put("live", live(snapshot, result, now));
        return json;
    }

    /** xlsx 現在存檔的內容對上這次讀到的資料庫快照；無法比對時 status 是 unavailable，不影響其他欄位。 */
    private Map<String, Object> live(LedgerDatabase.Snapshot snapshot, LedgerCalculator.Result result, Instant now) {
        LedgerStore.Meta meta = snapshot.contents().meta();
        Stamp stamp = stamp();
        LiveKey key = new LiveKey(workbook, stamp, meta.revision(), meta.importedAt());
        synchronized (this) {
            if (lastLive != null && lastLive.key().equals(key)) {
                return lastLive.json();
            }
        }
        Map<String, Object> json = new LinkedHashMap<>();
        List<String> items = List.of();
        String status;
        String reason = null;
        try {
            LedgerComparison.Side xlsx = workbookSide.read(workbook);
            items = LedgerComparison.compare(xlsx, LedgerPortfolio.of(snapshot, result).side());
            status = items.isEmpty() ? "consistent" : "mismatch";
        } catch (LedgerComparison.Unavailable e) {
            status = "unavailable";
            reason = e.getMessage();
        }
        json.put("status", status);
        json.put("checkedAt", now.toString());
        json.put("workbookModified", stamp.modified() == null ? null : stamp.modified().toString());
        json.put("items", items);
        json.put("reason", reason);
        if (reason == null) {
            synchronized (this) {
                lastLive = new Live(key, json);
            }
        }
        return json;
    }

    private Stamp stamp() {
        try {
            BasicFileAttributes attributes = Files.readAttributes(workbook, BasicFileAttributes.class);
            return new Stamp(attributes.lastModifiedTime().toInstant(), attributes.size());
        } catch (IOException | RuntimeException e) {
            return new Stamp(null, -1);
        }
    }

    private static String local(Instant instant) {
        return WARNING_TIME.format(instant.atZone(LedgerCheckReport.TAIPEI));
    }

    private static Map<String, Object> source(LedgerStore.Meta meta, Instant workbookModified, boolean newer,
                                              boolean sqlite) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("readFrom", sqlite ? "sqlite" : "xlsx");
        source.put("importedAt", meta.importedAt().toString());
        source.put("sourceFile", meta.sourceFile());
        source.put("sourceModified", meta.sourceModified().toString());
        source.put("workbookModified", workbookModified == null ? null : workbookModified.toString());
        source.put("workbookNewer", newer);
        source.put("webEditedAt", meta.webEditedAt() == null ? null : meta.webEditedAt().toString());
        return source;
    }

    private static List<Map<String, Object>> stocks(List<List<Object>> rows, List<Integer> seqs, LedgerData data,
                                                    Map<String, LedgerDatabase.PriceRow> priceRows,
                                                    Map<String, Double> live) {
        List<Map<String, Object>> stocks = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> stock = row(STOCK_KEYS, rows.get(i), seqs.get(i));
            LedgerData.Stock input = data.stocks().get(i);
            LedgerDatabase.PriceRow price = priceRows.get(LedgerData.tickerKey(input.ticker()));
            stock.put("livePrice", price == null ? null : number(price.price()));
            stock.put("livePriceUpdatedAt", price == null ? null : price.updatedAt());
            stock.put("effectivePrice", number(LedgerCalculator.price(input, live)));
            stocks.add(stock);
        }
        return stocks;
    }

    private static List<Map<String, Object>> transactions(List<List<Object>> rows, List<Integer> seqs,
                                                          List<TransactionResult> results) {
        List<Map<String, Object>> transactions = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> transaction = row(TRANSACTION_KEYS, rows.get(i), seqs.get(i));
            TransactionResult result = results.get(i);
            transaction.put("sharesChange", number(result.sharesChange()));
            transaction.put("sharesBefore", number(result.sharesBefore()));
            transaction.put("averageBefore", number(result.averageBefore()));
            transaction.put("averageAfter", number(result.averageAfter()));
            transaction.put("realized", number(result.realized()));
            transaction.put("cashFlow", number(result.cashFlow()));
            transaction.put("sharesAfter", number(result.sharesAfter()));
            transaction.put("check", result.check());
            transactions.add(transaction);
        }
        return transactions;
    }

    /**
     * 依股票清單順序，和股票清單一一對應（第 i 筆的 Ticker 相同）；對不上時丟出例外（當作非預期的錯誤）。
     * 持股的計算欄加上股票清單的 Exchange、名稱/分類、策略、目標配置、備註。
     */
    private static List<Map<String, Object>> holdings(List<List<Object>> stocks, List<HoldingResult> results) {
        if (stocks.size() != results.size()) {
            throw new IllegalStateException("Holdings do not match the stock list");
        }
        List<Map<String, Object>> holdings = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            HoldingResult holding = results.get(i);
            if (!Objects.equals(holding.ticker(), stocks.get(i).get(0))) {
                throw new IllegalStateException("Holdings do not match the stock list");
            }
            Map<String, Object> stock = row(STOCK_KEYS, stocks.get(i));
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("ticker", holding.ticker());
            json.put("exchange", stock.get("exchange"));
            json.put("name", stock.get("name"));
            json.put("strategy", stock.get("strategy"));
            json.put("shares", number(holding.shares()));
            json.put("averageCost", number(holding.averageCost()));
            json.put("price", number(holding.price()));
            json.put("costBasis", number(holding.costBasis()));
            json.put("marketValue", number(holding.marketValue()));
            json.put("unrealized", number(holding.unrealized()));
            json.put("netUnrealized", number(holding.netUnrealized()));
            json.put("unrealizedReturn", number(holding.unrealizedReturn()));
            json.put("realized", number(holding.realized()));
            json.put("dividends", number(holding.dividends()));
            json.put("totalProfit", number(holding.totalProfit()));
            json.put("allocation", number(holding.allocation()));
            json.put("targetAllocation", stock.get("targetAllocation"));
            json.put("allocationGap", number(holding.allocationGap()));
            json.put("marketValueTwd", number(holding.marketValueTwd()));
            json.put("note", stock.get("note"));
            holdings.add(json);
        }
        return holdings;
    }

    private static Map<String, Object> dashboard(LedgerCalculator.DashboardResult dashboard) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("marketValue", number(dashboard.marketValue()));
        json.put("cash", number(dashboard.cash()));
        json.put("totalUsd", number(dashboard.totalUsd()));
        json.put("netDeposits", number(dashboard.netDeposits()));
        json.put("totalProfit", number(dashboard.totalProfit()));
        json.put("totalReturn", number(dashboard.totalReturn()));
        json.put("unrealized", number(dashboard.unrealized()));
        json.put("realized", number(dashboard.realized()));
        json.put("dividends", number(dashboard.dividends()));
        json.put("totalTwd", number(dashboard.totalTwd()));
        json.put("effectiveRate", number(dashboard.effectiveRate()));
        return json;
    }

    private static Map<String, Object> cashFlow(CashFlowMonth month) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("month", month.month().toString());
        json.put("deposits", number(month.deposits()));
        json.put("withdrawals", number(month.withdrawals()));
        json.put("buys", number(month.buys()));
        json.put("sells", number(month.sells()));
        json.put("dividends", number(month.dividends()));
        json.put("costs", number(month.costs()));
        json.put("net", number(month.net()));
        json.put("cumulative", number(month.cumulative()));
        return json;
    }

    /** 每個月的績效，加上同月 Cash Flow 的入金、出金、累計淨投入，以及手動輸入的期末總資產。 */
    private static List<Map<String, Object>> performance(LedgerData data, LedgerCalculator.Result result) {
        Map<YearMonth, Double> endings = new HashMap<>();
        for (MonthlyAsset asset : data.monthlyAssets()) {
            endings.put(asset.month(), asset.totalUsd());
        }
        List<Map<String, Object>> months = new ArrayList<>();
        for (int i = 0; i < result.performance().size(); i++) {
            PerformanceMonth month = result.performance().get(i);
            CashFlowMonth flow = result.cashFlow().get(i);
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("month", month.month().toString());
            json.put("endingAssets", number(endings.get(month.month())));
            json.put("deposits", number(flow.deposits()));
            json.put("withdrawals", number(flow.withdrawals()));
            json.put("netDeposits", number(month.netDeposits()));
            json.put("profit", number(month.profit()));
            json.put("monthlyReturn", number(month.monthlyReturn()));
            json.put("cumulativeNetDeposits", number(flow.cumulative()));
            months.add(json);
        }
        return months;
    }

    /** 較前一日增減 (%) ＝ 增減 (USD) ÷ 前一筆的收盤總資產；「前一筆」和增減 (USD) 相同。 */
    private static List<Map<String, Object>> dailyAssets(List<List<Object>> rows, List<Integer> seqs, LedgerData data,
                                                         List<Double> changes) {
        List<DailyAsset> assets = data.dailyAssets();
        Double[] previous = new Double[assets.size()];
        List<Integer> order = LedgerCalculator.dailyOrder(assets);
        for (int i = 1; i < order.size(); i++) {
            previous[order.get(i)] = assets.get(order.get(i - 1)).totalUsd();
        }
        List<Map<String, Object>> days = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> day = row(DAILY_KEYS, rows.get(i), seqs.get(i));
            Double change = changes.get(i);
            day.put("change", number(change));
            day.put("changePercent", change == null || previous[i] == null || previous[i] == 0 ? null
                    : number(change / previous[i]));
            days.add(day);
        }
        return days;
    }

    private static Map<String, Object> price(LedgerDatabase.PriceRow row) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("ticker", row.ticker());
        json.put("price", number(row.price()));
        json.put("updatedAt", row.updatedAt());
        return json;
    }

    private static List<Map<String, Object>> rows(List<String> keys, List<List<Object>> rows, List<Integer> seqs) {
        List<Map<String, Object>> json = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            json.add(row(keys, rows.get(i), seqs.get(i)));
        }
        return json;
    }

    /** 輸入資料的一列，最前面是 seq。 */
    private static Map<String, Object> row(List<String> keys, List<Object> values, int seq) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("seq", seq);
        json.putAll(row(keys, values));
        return json;
    }

    private static Map<String, Object> row(List<String> keys, List<Object> values) {
        Map<String, Object> json = new LinkedHashMap<>();
        for (int i = 0; i < keys.size(); i++) {
            json.put(keys.get(i), value(values.get(i)));
        }
        return json;
    }

    private static Object value(Object value) {
        if (value instanceof Number number) {
            return number(number.doubleValue());
        }
        if (value instanceof LocalDate || value instanceof YearMonth || value instanceof Instant) {
            return value.toString();
        }
        return value;
    }

    private static Double number(Double value) {
        return value == null || !Double.isFinite(value) ? null : value;
    }
}
