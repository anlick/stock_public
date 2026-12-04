package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerCalculator.CashFlowMonth;
import idv.anlick.stock.service.ledger.LedgerCalculator.DashboardResult;
import idv.anlick.stock.service.ledger.LedgerCalculator.HoldingResult;
import idv.anlick.stock.service.ledger.LedgerCalculator.PerformanceMonth;
import idv.anlick.stock.service.ledger.LedgerCalculator.TransactionResult;
import idv.anlick.stock.service.ledger.LedgerCheckResult.DailyLine;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Difference;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Outcome;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Tally;
import idv.anlick.stock.service.ledger.LedgerData.DailyAsset;
import idv.anlick.stock.service.ledger.LedgerData.Stock;
import idv.anlick.stock.service.ledger.LedgerData.Transaction;
import idv.anlick.stock.service.ledger.LedgerWorkbook.InputRow;
import idv.anlick.stock.service.ledger.LedgerWorkbook.SheetView;
import idv.anlick.stock.service.ledger.LedgerWorkbook.Warning;
import idv.anlick.stock.service.ledger.SavedCell.State;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.util.CellReference;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * 把資料庫讀回的資料（與 Java 用它算出的結果）和活頁簿的存檔結果逐格比對。
 * 只列出差異，不改帳本；Java 不會為了一致而模仿活頁簿的公式錯誤。
 */
final class LedgerChecker {

    static final double TOLERANCE = 1e-6;
    static final String NO_PRICE = "沒有現價";
    static final String NO_FORMULA = "這格沒有公式";
    static final String NO_RESULT = "公式沒有存檔結果";
    static final String UNCOMPARED = "未比對欄位";
    /** 輸入資料的不一致（匯出時用來分辨「輸入資料」與「計算結果」）。 */
    static final String INPUT_DIFFERENT = "輸入資料和資料庫讀回的值不同";
    static final String COUNT_DIFFERENT = "資料庫和活頁簿的筆數不同";
    private static final String RESIDUE = "浮點殘股";

    /** 沒有現價時受影響的欄位：沒有現價的那一檔、其他每一檔、Dashboard。 */
    private static final Set<String> PRICE_COLUMNS = Set.of("現價 (USD)", "市值 (USD)", "未實現損益", "實質未實現損益",
            "未實現報酬", "總損益", "配置比例", "配置差異", "台幣市值");
    private static final Set<String> ALLOCATION_COLUMNS = Set.of("配置比例", "配置差異");
    private static final Set<String> PRICE_LABELS = Set.of("持倉市值 (USD)", "總資產 (USD)", "總資產 (TWD)", "總損益",
            "總報酬率", "未實現損益");

    /** 均價欄 → 對應的股數欄（浮點殘股的判斷）。 */
    private static final Map<String, String> SHARES_OF_AVERAGE = Map.of("交易前均價", "交易前股數", "交易後均價",
            "交易後股數", "平均成本 (USD)", "持有股數");

    private final LedgerWorkbook workbook;
    private final Map<LedgerTable, List<List<Object>>> stored;
    private final LedgerData data;
    private final LedgerCalculator.Result result;
    private final Set<String> tickersWithoutPrice = new HashSet<>();
    private final Map<String, Tally> tallies = new LinkedHashMap<>();
    private final List<Difference> differences = new ArrayList<>();
    private final List<Warning> warnings;

    private LedgerChecker(LedgerWorkbook workbook, Map<LedgerTable, List<List<Object>>> stored) {
        this.workbook = workbook;
        this.stored = stored;
        this.data = LedgerData.of(stored);
        this.result = LedgerCalculator.calculate(data, workbook.livePrices());
        this.warnings = new ArrayList<>(workbook.warnings());
    }

    /** @param stored 從資料庫重新讀出來的資料，不能用匯入時留在記憶體裡的 */
    static LedgerCheckResult check(LedgerWorkbook workbook, Map<LedgerTable, List<List<Object>>> stored) {
        return new LedgerChecker(workbook, stored).run();
    }

    private LedgerCheckResult run() {
        addWarnings();
        inputs(LedgerWorkbook.TRANSACTIONS, LedgerTable.TRANSACTIONS);
        transactions();
        holdings();
        dashboard();
        cashFlow();
        inputs(LedgerWorkbook.PERFORMANCE, LedgerTable.MONTHLY_ASSETS);
        performance();
        inputs(LedgerWorkbook.SETTINGS, LedgerTable.SETTINGS);
        inputs(LedgerWorkbook.SETTINGS, LedgerTable.STOCKS);
        inputs(LedgerWorkbook.DAILY_ASSETS, LedgerTable.DAILY_ASSETS);
        uncompared();
        return new LedgerCheckResult(List.copyOf(tallies.values()), differences, dailyLines(), warnings);
    }

    // ---- 警告 ----

    private void addWarnings() {
        Map<String, HoldingResult> holdings = new HashMap<>();
        result.holdings().forEach(holding -> holdings.put(LedgerData.tickerKey(holding.ticker()), holding));
        Map<String, Integer> unlisted = new LinkedHashMap<>();
        List<InputRow> rows = workbook.inputs().get(LedgerTable.TRANSACTIONS);
        for (int i = 0; i < data.transactions().size(); i++) {
            Transaction row = data.transactions().get(i);
            String at = i < rows.size() ? "第 " + (rows.get(i).row() + 1) + " 列" : "第 " + (i + 1) + " 筆";
            if (LedgerCalculator.Type.find(row.type()) == null) {
                warnings.add(new Warning("未知類型", LedgerWorkbook.TRANSACTIONS,
                        at + "：類型「" + row.type() + "」不在已知清單，股數變動與現金流當作 0"));
            }
            if (result.transactions().get(i).check() != null) {
                warnings.add(new Warning("超賣", LedgerWorkbook.TRANSACTIONS, at + "：賣出股數大於交易前股數"));
            }
            String ticker = LedgerData.tickerKey(row.ticker());
            if (ticker != null && !holdings.containsKey(ticker)) {
                unlisted.merge(ticker, 1, Integer::sum);
            }
        }
        unlisted.forEach((ticker, count) -> warnings.add(new Warning("不在股票清單", LedgerWorkbook.TRANSACTIONS,
                ticker + "（" + count + " 筆交易）不在 Settings 清單：不會出現在持股，也不計入 Dashboard 的已實現損益")));
        for (Stock stock : data.stocks()) {
            String ticker = LedgerData.tickerKey(stock.ticker());
            if (LedgerCalculator.price(stock, workbook.livePrices()) == null) {
                tickersWithoutPrice.add(ticker);
                warnings.add(new Warning(NO_PRICE, LedgerWorkbook.SETTINGS, ticker + "（"
                        + (holdings.get(ticker).isHeld() ? "持有中" : "沒有持股")
                        + "）沒有現價：在 Settings 填手動價格，或更新 LivePrices，用 Calc 存檔後重跑"));
            }
        }
        if (data.startMonth() == null) {
            warnings.add(new Warning("沒有起始月份", LedgerWorkbook.SETTINGS,
                    "績效起始月份空白：沒有計算，也沒有比對 Cash Flow 與 Performance"));
        }
    }

    // ---- 輸入資料 ----

    private void inputs(String sheet, LedgerTable table) {
        Tally tally = tally(sheet, LedgerCheckResult.INPUT);
        List<InputRow> expected = workbook.inputs().get(table);
        List<List<Object>> actual = stored.get(table);
        for (int r = 0; r < Math.max(expected.size(), actual.size()); r++) {
            if (r >= expected.size() || r >= actual.size()) {
                String cell = r < expected.size() ? expected.get(r).addresses().get(0) : null;
                tally.add(Outcome.MISMATCHED);
                differences.add(new Difference(sheet, cell, null, table.tableName() + " 第 " + (r + 1) + " 筆", null,
                        null, null, Outcome.MISMATCHED, COUNT_DIFFERENT));
                continue;
            }
            InputRow row = expected.get(r);
            Object key = row.values().get(0);
            for (int c = 0; c < table.fields().size(); c++) {
                Object saved = row.values().get(c);
                Object read = actual.get(r).get(c);
                Outcome outcome = same(saved, read) ? Outcome.MATCHED : Outcome.MISMATCHED;
                tally.add(outcome);
                if (outcome != Outcome.MATCHED) {
                    differences.add(new Difference(sheet, row.addresses().get(c), key == null ? null : key.toString(),
                            table.fields().get(c).header(), saved, read, gap(saved, read), outcome,
                            INPUT_DIFFERENT));
                }
            }
        }
    }

    /** 數字要完全相等（==，所以 0 和 -0 視為相同：SQLite 不保存負零）。 */
    private static boolean same(Object saved, Object read) {
        return saved instanceof Double a && read instanceof Double b ? a.doubleValue() == b.doubleValue()
                : Objects.equals(saved, read);
    }

    // ---- 計算結果 ----

    private void transactions() {
        SheetView view = workbook.sheets().get(LedgerWorkbook.TRANSACTIONS);
        Tally tally = tally(LedgerWorkbook.TRANSACTIONS, LedgerCheckResult.COMPUTED);
        List<InputRow> rows = workbook.inputs().get(LedgerTable.TRANSACTIONS);
        for (int i = 0; i < Math.min(rows.size(), result.transactions().size()); i++) {
            int row = rows.get(i).row();
            TransactionResult r = result.transactions().get(i);
            Transaction input = data.transactions().get(i);
            Map<String, Object> computed = byHeader(LedgerWorkbook.TRANSACTION_RESULTS, r.sharesChange(),
                    r.sharesBefore(), r.averageBefore(), r.averageAfter(), r.realized(), r.cashFlow(),
                    r.sharesAfter(), r.check());
            for (String header : LedgerWorkbook.TRANSACTION_RESULTS) {
                boolean residue = header.equals("檢查")
                        ? isCheckResidue(view.cell(row, "交易前股數").number(), input.shares())
                        : isAverageResidue(view, row, header, computed);
                compare(tally, LedgerWorkbook.TRANSACTIONS, view.cell(row, header), String.valueOf(input.date()),
                        header, computed.get(header), residue, false);
            }
        }
    }

    private void holdings() {
        SheetView view = workbook.sheets().get(LedgerWorkbook.HOLDINGS);
        Tally tally = tally(LedgerWorkbook.HOLDINGS, LedgerCheckResult.COMPUTED);
        Map<String, HoldingResult> all = new LinkedHashMap<>();
        result.holdings().forEach(holding -> all.put(LedgerData.tickerKey(holding.ticker()), holding));
        Set<String> missing = new LinkedHashSet<>(all.keySet());
        for (int r = view.headerRow() + 1; r <= view.lastTableRow(view.lastRow()); r++) {
            SavedCell tickerCell = view.cell(r, LedgerWorkbook.TICKER);
            if (tickerCell.isEmpty()) {
                continue;
            }
            String ticker = tickerCell.value() == null ? null : LedgerData.tickerKey(tickerCell.value().toString());
            HoldingResult h = all.get(ticker);
            if (h == null) {
                // 活頁簿多出來的 Ticker，或 Ticker 這格是錯誤值、沒有存檔結果
                compare(tally, LedgerWorkbook.HOLDINGS, tickerCell, ticker, LedgerWorkbook.TICKER, null, false,
                        false);
                continue;
            }
            missing.remove(ticker);
            Map<String, Object> computed = byHeader(LedgerWorkbook.HOLDING_RESULTS, h.shares(), h.averageCost(),
                    h.price(), h.costBasis(), h.marketValue(), h.unrealized(), h.netUnrealized(),
                    h.unrealizedReturn(), h.realized(), h.dividends(), h.totalProfit(), h.allocation(),
                    h.allocationGap(), h.marketValueTwd());
            for (String header : LedgerWorkbook.HOLDING_RESULTS) {
                boolean priced = !tickersWithoutPrice.isEmpty() && (tickersWithoutPrice.contains(ticker)
                        ? PRICE_COLUMNS : ALLOCATION_COLUMNS).contains(header);
                compare(tally, LedgerWorkbook.HOLDINGS, view.cell(r, header), ticker, header, computed.get(header),
                        isAverageResidue(view, r, header, computed), priced);
            }
        }
        missing.forEach(ticker -> missing(tally, LedgerWorkbook.HOLDINGS, ticker, LedgerWorkbook.TICKER));
    }

    private void dashboard() {
        Tally tally = tally(LedgerWorkbook.DASHBOARD, LedgerCheckResult.COMPUTED);
        SheetView view = workbook.sheets().get(LedgerWorkbook.DASHBOARD);
        DashboardResult d = result.dashboard();
        Map<String, Object> computed = byHeader(LedgerWorkbook.DASHBOARD_LABELS, d.marketValue(), d.cash(),
                d.totalUsd(), d.netDeposits(), d.totalProfit(), d.totalReturn(), d.unrealized(), d.realized(),
                d.dividends(), d.totalTwd());
        computed.forEach((label, value) -> compare(tally, LedgerWorkbook.DASHBOARD, view.label(label), label, label,
                value, false, !tickersWithoutPrice.isEmpty() && PRICE_LABELS.contains(label)));
        SavedCell rate = workbook.sheets().get(LedgerWorkbook.SETTINGS).label(LedgerWorkbook.EFFECTIVE_RATE);
        SavedCell located = new SavedCell(LedgerWorkbook.SETTINGS + "!" + rate.address(), rate.formula(),
                rate.state(), rate.value());
        compare(tally, LedgerWorkbook.DASHBOARD, located, LedgerWorkbook.EFFECTIVE_RATE,
                LedgerWorkbook.EFFECTIVE_RATE, d.effectiveRate(), false, false);
    }

    private void cashFlow() {
        Map<YearMonth, Map<String, Object>> months = new LinkedHashMap<>();
        for (CashFlowMonth m : result.cashFlow()) {
            months.put(m.month(), byHeader(LedgerWorkbook.CASH_FLOW_RESULTS, m.deposits(), m.withdrawals(), m.buys(),
                    m.sells(), m.dividends(), m.costs(), m.net(), m.cumulative()));
        }
        months(LedgerWorkbook.CASH_FLOW, months);
    }

    private void performance() {
        Map<YearMonth, Map<String, Object>> months = new LinkedHashMap<>();
        for (PerformanceMonth m : result.performance()) {
            months.put(m.month(), byHeader(LedgerWorkbook.PERFORMANCE_RESULTS, m.netDeposits(), m.profit(),
                    m.monthlyReturn()));
        }
        months(LedgerWorkbook.PERFORMANCE, months);
    }

    /** 用「月份」對應；任一邊有、另一邊沒有的月份，每一個記 1 格不一致。起始月份空白時不比對。 */
    private void months(String sheet, Map<YearMonth, Map<String, Object>> computed) {
        Tally tally = tally(sheet, LedgerCheckResult.COMPUTED);
        if (computed.isEmpty()) {
            return;
        }
        SheetView view = workbook.sheets().get(sheet);
        Set<YearMonth> missing = new TreeSet<>(computed.keySet());
        for (int r = view.headerRow() + 1; r <= view.lastTableRow(view.lastRow()); r++) {
            SavedCell monthCell = view.cell(r, LedgerWorkbook.MONTH);
            if (monthCell.isEmpty()) {
                continue;
            }
            Double serial = monthCell.number();
            YearMonth month = serial == null || !DateUtil.isValidExcelDate(serial) ? null
                    : YearMonth.from(DateUtil.getLocalDateTime(serial, workbook.source().isDate1904()));
            Map<String, Object> values = month == null ? null : computed.get(month);
            if (values == null) {
                // 活頁簿多出來的月份，或「月份」這格不是日期
                compare(tally, sheet, monthCell, String.valueOf(month == null ? monthCell.display() : month),
                        LedgerWorkbook.MONTH, null, false, false);
                continue;
            }
            missing.remove(month);
            int row = r;
            values.forEach((header, value) -> compare(tally, sheet, view.cell(row, header), month.toString(), header,
                    value, false, false));
        }
        missing.forEach(month -> missing(tally, sheet, month.toString(), LedgerWorkbook.MONTH));
    }

    private void missing(Tally tally, String sheet, String key, String column) {
        tally.add(Outcome.MISMATCHED);
        differences.add(new Difference(sheet, null, key, column, null, key, null, Outcome.MISMATCHED,
                "活頁簿的這張工作表沒有這一列"));
    }

    private List<DailyLine> dailyLines() {
        SheetView view = workbook.sheets().get(LedgerWorkbook.DAILY_ASSETS);
        List<InputRow> rows = workbook.inputs().get(LedgerTable.DAILY_ASSETS);
        List<DailyLine> lines = new ArrayList<>();
        for (int i = 0; i < Math.min(rows.size(), data.dailyAssets().size()); i++) {
            DailyAsset asset = data.dailyAssets().get(i);
            Object saved = view.cell(rows.get(i).row(), LedgerWorkbook.DAILY_CHANGE).display();
            Double computed = result.dailyChanges().get(i);
            lines.add(new DailyLine(asset.date(), asset.totalUsd(), asset.note(), saved, computed,
                    gap(saved, computed)));
        }
        return lines;
    }

    // ---- 一格的比對 ----

    /**
     * @param residue 這格不一致時，是不是浮點殘股造成的
     * @param priced  這格是否受「沒有現價」影響
     */
    private void compare(Tally tally, String sheet, SavedCell saved, String key, String column, Object computed,
                         boolean residue, boolean priced) {
        Outcome outcome = compare(saved, computed);
        List<String> notes = new ArrayList<>();
        if (outcome == Outcome.UNCOMPARABLE) {
            notes.add(NO_RESULT);
        } else if (outcome == Outcome.MISMATCHED) {
            if (residue) {
                outcome = Outcome.KNOWN;
                notes.add(RESIDUE);
            } else if (priced) {
                outcome = Outcome.UNCOMPARABLE;
                notes.add(NO_PRICE);
            }
            if (!saved.formula()) {
                notes.add(NO_FORMULA);
            }
        }
        tally.add(outcome);
        if (outcome != Outcome.MATCHED) {
            differences.add(new Difference(sheet, saved.address(), key, column, saved.display(), computed,
                    gap(saved.value(), computed), outcome, String.join("、", notes)));
        }
    }

    private static Outcome compare(SavedCell saved, Object computed) {
        if (saved.state() == State.NO_RESULT) {
            return Outcome.UNCOMPARABLE;
        }
        boolean matched;
        if (saved.isEmpty()) {
            matched = computed == null;
        } else if (saved.state() == State.NUMBER) {
            matched = computed instanceof Double value && Math.abs(value - saved.number()) <= TOLERANCE;
        } else {
            matched = saved.state() == State.TEXT && computed instanceof String text
                    && text.strip().equals(((String) saved.value()).strip());
        }
        return matched ? Outcome.MATCHED : Outcome.MISMATCHED;
    }

    private static Double gap(Object saved, Object computed) {
        return saved instanceof Double a && computed instanceof Double b ? Double.valueOf(b - a) : null;
    }

    /** 均價欄：xlsx 的股數是極小的殘股，而 Java 的股數與均價都是 0。 */
    private static boolean isAverageResidue(SheetView view, int row, String header, Map<String, Object> computed) {
        String sharesHeader = SHARES_OF_AVERAGE.get(header);
        if (sharesHeader == null) {
            return false;
        }
        Double shares = view.cell(row, sharesHeader).number();
        return shares != null && shares != 0 && Math.abs(shares) < LedgerCalculator.SHARE_EPSILON
                && isZero(computed.get(sharesHeader)) && isZero(computed.get(header));
    }

    /** 檢查欄：賣出股數和 xlsx 的交易前股數只差不到 1e-8。 */
    private static boolean isCheckResidue(Double savedBefore, Double shares) {
        return savedBefore != null && shares != null && !savedBefore.equals(shares)
                && Math.abs(shares - savedBefore) < LedgerCalculator.SHARE_EPSILON;
    }

    private static boolean isZero(Object value) {
        return value instanceof Double number && number == 0;
    }

    private static Map<String, Object> byHeader(List<String> headers, Object... values) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < headers.size(); i++) {
            map.put(headers.get(i), values[i]);
        }
        return map;
    }

    private Tally tally(String sheet, String kind) {
        return tallies.computeIfAbsent(sheet + "/" + kind, key -> new Tally(sheet, kind));
    }

    // ---- 未比對欄位 ----

    /** 有公式但沒有比對的欄位：有表頭的列出表頭，其他（表頭以上、沒有表頭的欄、Dashboard）列出儲存格位址。 */
    private void uncompared() {
        for (String sheet : LedgerWorkbook.SHEETS) {
            SheetView view = workbook.sheets().get(sheet);
            Set<Integer> covered = new HashSet<>();
            coveredHeaders(sheet).forEach(header -> covered.add(view.columns().get(header)));
            Set<List<Integer>> cells = new HashSet<>();
            view.labels().values().forEach(position -> cells.add(List.of(position[0], position[1])));
            if (sheet.equals(LedgerWorkbook.SETTINGS)) {
                workbook.inputs().get(LedgerTable.SETTINGS).forEach(row ->
                        cells.add(List.of(row.row(), (int) new CellReference(row.addresses().get(1)).getCol())));
            }
            Map<Integer, String> headers = new HashMap<>();
            view.columns().forEach((header, column) -> headers.put(column, header));
            Map<String, Integer> columns = new LinkedHashMap<>();
            Map<Integer, List<Integer>> loose = new LinkedHashMap<>();
            for (int[] position : view.formulas()) {
                int row = position[0];
                int column = position[1];
                boolean below = view.headerRow() >= 0 && row > view.headerRow();
                if (cells.contains(List.of(row, column)) || below && covered.contains(column)) {
                    continue;
                }
                if (below && headers.containsKey(column)) {
                    columns.merge(headers.get(column), 1, Integer::sum);
                } else {
                    loose.computeIfAbsent(column, key -> new ArrayList<>()).add(row);
                }
            }
            columns.forEach((header, count) -> warnings.add(new Warning(UNCOMPARED, sheet,
                    "「" + header + "」有 " + count + " 格公式沒有比對")));
            loose.forEach((column, rows) -> warnings.add(new Warning(UNCOMPARED, sheet,
                    addresses(column, rows) + " 的公式沒有比對")));
        }
    }

    /** 已經比對、或當作對應鍵的欄位。 */
    private static List<String> coveredHeaders(String sheet) {
        List<String> headers = new ArrayList<>();
        switch (sheet) {
            case LedgerWorkbook.TRANSACTIONS -> {
                headers.addAll(LedgerTable.TRANSACTIONS.headers());
                headers.addAll(LedgerWorkbook.TRANSACTION_RESULTS);
            }
            case LedgerWorkbook.HOLDINGS -> {
                headers.add(LedgerWorkbook.TICKER);
                headers.addAll(LedgerWorkbook.HOLDING_RESULTS);
            }
            case LedgerWorkbook.CASH_FLOW -> {
                headers.add(LedgerWorkbook.MONTH);
                headers.addAll(LedgerWorkbook.CASH_FLOW_RESULTS);
            }
            case LedgerWorkbook.PERFORMANCE -> {
                headers.addAll(LedgerTable.MONTHLY_ASSETS.headers());
                headers.addAll(LedgerWorkbook.PERFORMANCE_RESULTS);
            }
            case LedgerWorkbook.SETTINGS -> headers.addAll(LedgerTable.STOCKS.headers());
            case LedgerWorkbook.DAILY_ASSETS -> {
                headers.addAll(LedgerTable.DAILY_ASSETS.headers());
                headers.add(LedgerWorkbook.DAILY_CHANGE);
            }
            default -> {
                // Dashboard 沒有表頭列，只看標籤
            }
        }
        return headers;
    }

    /** 同一欄的列號合併成範圍，例如 A15:A30、A40。 */
    private static String addresses(int column, List<Integer> rows) {
        String name = CellReference.convertNumToColString(column);
        List<String> parts = new ArrayList<>();
        int from = 0;
        for (int i = 1; i <= rows.size(); i++) {
            if (i == rows.size() || rows.get(i) != rows.get(i - 1) + 1) {
                String first = name + (rows.get(from) + 1);
                parts.add(i - 1 == from ? first : first + ":" + name + (rows.get(i - 1) + 1));
                from = i;
            }
        }
        return String.join("、", parts);
    }
}
