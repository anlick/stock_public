package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerCheckResult.Difference;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Outcome;
import idv.anlick.stock.service.ledger.LedgerFormulaText.Kind;
import idv.anlick.stock.service.ledger.LedgerFormulaText.Ref;
import idv.anlick.stock.service.ledger.LedgerRegionExtender.Obstacle;
import idv.anlick.stock.service.ledger.LedgerRegionExtender.Region;
import idv.anlick.stock.service.ledger.LedgerRegionExtender.Use;
import idv.anlick.stock.service.ledger.LedgerWorkbook.SheetView;
import idv.anlick.stock.service.ledger.LedgerWorkbookReader.Layout;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFTable;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 匯出 xlsx（規格階段 3 第 4 節）：把資料庫的帳本填進底稿（預設是 portfolio-now.xlsx），延伸會長大的區域，
 * 用 {@link LedgerFormulaEngine} 重算並寫入每一個公式格的存檔結果，用階段 1 的核對比對之後存到報表資料夾。
 * <p>
 * 只讀資料庫（和 {@code GET /api/ledger} 相同的唯讀快照）與底稿；底稿不變，不覆蓋任何檔案。
 * 匯出檔是單向的：在 Calc 改匯出檔不會回到資料庫。
 * <p>
 * 底稿不存在時（例如 portfolio-now.xlsx 退場、搬走之後），改用報表資料夾裡最新的匯出檔當底稿（規格階段 4 第 8 節）；
 * 一個都沒有時回 503。底稿存在但讀不到時照樣回 503。
 */
@Component
public class LedgerExporter {

    static final String TRANSACTIONS = "Transactions";
    static final String STOCKS = "股票清單";
    static final String HOLDINGS = "Holdings";
    static final String DAILY_ASSETS = "Daily Assets";
    static final String CASH_FLOW = "Cash Flow";
    static final String PERFORMANCE = "Performance";
    static final String LIVE_PRICES = "LivePrices";
    static final String FILE_PREFIX = "portfolio-now-export-";
    static final String ONE_WAY = "匯出檔是單向的：在 Calc 改這個檔不會回到資料庫；程式不會覆蓋 portfolio-now.xlsx";
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    /** 匯出檔的檔名：portfolio-now-export-yyyyMMdd-HHmmss[-N].xlsx。 */
    private static final Pattern EXPORT_FILE = Pattern.compile(
            Pattern.quote(FILE_PREFIX) + "(\\d{8}-\\d{6})(?:-(\\d+))?\\.xlsx");
    private static final int MAX_LISTED = 20;
    private static final double INPUT_TOLERANCE = 1e-9;
    private static final Logger log = LoggerFactory.getLogger(LedgerExporter.class);

    private final LedgerApi api;
    private final Path base;
    private final Path reportDir;
    private final Clock clock;

    public LedgerExporter(LedgerApi api,
                          @Value("${stock.ledger.export.base-file:${stock.portfolio-now.file-path:./portfolio-now.xlsx}}")
                          String base,
                          @Value("${stock.report.dir:./reports}") String reportDir, Clock clock) {
        this.api = api;
        this.base = Path.of(base.strip()).toAbsolutePath().normalize();
        this.reportDir = Path.of(reportDir.strip()).toAbsolutePath().normalize();
        this.clock = clock;
    }

    /** 一個延伸的區域（回應的 extended）。 */
    public record Extended(String sheet, String area, int from, int to, int references) {
    }

    /**
     * 匯出的結果。
     *
     * @param differences 「計算結果」的不一致（全部）；回應只列前 20 格
     * @param counts      各資料表的筆數（log 用）
     */
    public record Result(Path file, Path base, long revision, List<Extended> extended, List<String> warnings,
                         List<Difference> differences, Map<String, Integer> counts) {

        /** 成功的回應（規格第 6 節）。 */
        public Map<String, Object> json() {
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("file", file.toString());
            json.put("name", file.getFileName().toString());
            json.put("base", base.toString());
            json.put("revision", revision);
            List<Map<String, Object>> areas = new ArrayList<>();
            for (Extended each : extended) {
                Map<String, Object> area = new LinkedHashMap<>();
                area.put("sheet", each.sheet());
                area.put("area", each.area());
                area.put("from", each.from());
                area.put("to", each.to());
                area.put("references", each.references());
                areas.add(area);
            }
            json.put("extended", areas);
            json.put("warnings", warnings);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Difference d : differences.subList(0, Math.min(MAX_LISTED, differences.size()))) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("sheet", d.sheet());
                item.put("cell", d.cell());
                item.put("item", d.key());
                item.put("column", d.column());
                item.put("xlsx", plain(d.saved()));
                item.put("web", plain(d.computed()));
                item.put("note", d.note());
                items.add(item);
            }
            Map<String, Object> differenceJson = new LinkedHashMap<>();
            differenceJson.put("count", differences.size());
            differenceJson.put("items", items);
            json.put("differences", differenceJson);
            return json;
        }

        private static Object plain(Object value) {
            if (value instanceof Double d) {
                return Double.isFinite(d) ? d : null;
            }
            return value == null || value instanceof String ? value : value.toString();
        }
    }

    public Path base() {
        return base;
    }

    /**
     * 匯出一份 xlsx 到報表資料夾。
     *
     * @throws LedgerExportException   409（底稿不能用）或 503（底稿、報表資料夾讀寫不到）；不產生任何檔案
     * @throws LedgerDatabaseException 資料庫不存在、版本不認得、讀取失敗（和 {@code GET} 相同）
     */
    public Result export() throws LedgerExportException, LedgerDatabaseException {
        LedgerDatabase.Snapshot snapshot = api.snapshot();
        Path used = base;
        String fallback = null;
        if (!Files.exists(base)) {
            used = latestExport();
            if (used == null) {
                throw LedgerExportException.unavailable("base missing", missingBase()
                        + "。也可以把 LEDGER_EXPORT_BASE_FILE 指到一份之前的匯出檔");
            }
            fallback = "找不到底稿 " + base + "，改用最新的匯出檔 " + used.getFileName() + " 當底稿";
        }
        byte[] bytes = readBase(used);
        XSSFWorkbook workbook = open(bytes, used);
        try {
            Result result = new Run(snapshot, workbook, used, fallback).export();
            log.info("Ledger export saved {} (transactions {}, stocks {}, settings {}, daily assets {}, "
                            + "monthly assets {}; extended areas {}, differences {}, warnings {})", result.file(),
                    result.counts().get("transactions"), result.counts().get("stocks"),
                    result.counts().get("settings"), result.counts().get("dailyAssets"),
                    result.counts().get("monthlyAssets"), result.extended().size(), result.differences().size(),
                    result.warnings().size());
            return result;
        } catch (LedgerExportException e) {
            if (e.status() == 409) {
                log.warn("Ledger export rejected ({}): {}", e.category(), String.join(", ", e.locations()));
            }
            throw e;
        } finally {
            try {
                workbook.close();
            } catch (IOException e) {
                // 只在記憶體裡，關閉失敗不影響結果
            }
        }
    }

    /** 測試替身用：寫完資料、存檔之前（規格 AC-2）。 */
    protected void exporting(XSSFWorkbook workbook) {
    }

    private String missingBase() {
        return "找不到底稿：" + base + "（設定 stock.ledger.export.base-file，預設是 portfolio-now.xlsx）";
    }

    /**
     * 報表資料夾裡最新的匯出檔：先比檔名的時間，同一個時間再比 N（沒有 -N 當作 1）；其他檔名不看。
     * 沒有或資料夾讀不到時為 null。只列檔名，不開檔。
     */
    private Path latestExport() {
        if (!Files.isDirectory(reportDir)) {
            return null;
        }
        try (Stream<Path> files = Files.list(reportDir)) {
            Comparator<Path> order = Comparator.comparing((Path file) -> exportStamp(file).group(1))
                    .thenComparingLong(file -> {
                        String n = exportStamp(file).group(2);
                        return n == null ? 1 : Long.parseLong(n);
                    });
            return files.filter(file -> exportStamp(file) != null && Files.isRegularFile(file))
                    .max(order).orElse(null);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** 檔名符合匯出檔的格式時回 matcher（group 1 是時間、group 2 是 N）；不符合是 null。 */
    private static Matcher exportStamp(Path file) {
        Matcher matcher = EXPORT_FILE.matcher(file.getFileName().toString());
        return matcher.matches() && (matcher.group(2) == null || matcher.group(2).length() <= 9) ? matcher : null;
    }

    private byte[] readBase(Path used) throws LedgerExportException {
        try {
            return Files.readAllBytes(used);
        } catch (NoSuchFileException e) {
            throw LedgerExportException.unavailable("base missing", used.equals(base) ? missingBase()
                    : "找不到底稿：" + used + "（剛才還在的匯出檔不見了，請再按一次匯出）");
        } catch (IOException | RuntimeException e) {
            throw LedgerExportException.unavailable("base unreadable",
                    "讀不到底稿：" + used + "（可能被其他程式鎖住，或沒有讀取權限）");
        }
    }

    private XSSFWorkbook open(byte[] bytes, Path used) throws LedgerExportException {
        try {
            return new XSSFWorkbook(new ByteArrayInputStream(bytes));
        } catch (IOException | RuntimeException e) {
            throw LedgerExportException.unavailable("base not xlsx", "底稿不是 xlsx 活頁簿：" + used);
        }
    }

    /** 最多列出 20 個，其餘寫「等 N 格」。 */
    static String listed(List<String> items, String unit) {
        List<String> shown = items.subList(0, Math.min(MAX_LISTED, items.size()));
        String text = String.join("、", shown);
        return items.size() > MAX_LISTED ? text + "等 " + (items.size() - MAX_LISTED) + " " + unit : text;
    }

    // ---- 一次匯出 ----

    /** 資料庫的值寫進輸入格；格子有公式時，重算後再決定保留公式或換成值（規格 4.3「輸入格裡的公式」）。 */
    private record Pending(String sheet, int row, int col, Object value) {
    }

    /** 一個區域的「位置」（規格 4.3「依序放」）。 */
    private record Placement(List<Integer> positions, List<Integer> unused, List<Integer> skipped, int last,
                             int newLast) {
    }

    private final class Run {

        private final LedgerDatabase.Snapshot snapshot;
        /** 這次用的底稿（設定的底稿，或找不到時改用的最新匯出檔）。 */
        private final Path used;
        /** 改用匯出檔當底稿時的提醒；沒有改用是 null。 */
        private final String fallback;
        private final Map<LedgerTable, List<List<Object>>> rows;
        private final LedgerData data;
        private final XSSFWorkbook workbook;
        private final boolean date1904;
        private final List<String> warnings = new ArrayList<>();
        private final List<String> skippedWarnings = new ArrayList<>();
        private final List<String> movedWarnings = new ArrayList<>();
        private final Set<String> skippedRows = new HashSet<>();
        private final List<Pending> pending = new ArrayList<>();
        private final List<Extended> extended = new ArrayList<>();
        /** 每一筆設定（資料庫的順序）放在第幾列；沒有位置的不在裡面（warnings 已經說明，核對時不算）。 */
        private final Map<Integer, Integer> settingRows = new HashMap<>();
        /** 沒有匯出、warnings 已經說明的期末總資產（績效起始月份之前的月份）：核對時不算。 */
        private final Set<YearMonth> unwrittenMonths = new HashSet<>();
        private Layout layout;

        Run(LedgerDatabase.Snapshot snapshot, XSSFWorkbook workbook, Path used, String fallback) {
            this.snapshot = snapshot;
            this.used = used;
            this.fallback = fallback;
            this.rows = snapshot.contents().rows();
            this.data = LedgerData.of(rows);
            this.workbook = workbook;
            this.date1904 = workbook.isDate1904();
        }

        Result export() throws LedgerExportException {
            if (fallback != null) {
                warnings.add(fallback);
            }
            warnings.addAll(api.warnings(snapshot.contents().meta()));
            missingPrices();
            try {
                layout = LedgerWorkbookReader.layout(workbook);
            } catch (LedgerImportException e) {
                List<String> problems = e.problems();
                throw LedgerExportException.conflict("missing sheet or header",
                        "底稿不能用：" + listed(problems, "項"), problems);
            }
            selfCheck();
            LedgerRegionExtender.expandSharedFormulas(workbook);

            // 1. 一般設定
            settings();
            // 2. 位置
            SheetView txView = layout.sheets().get(LedgerWorkbook.TRANSACTIONS);
            SheetView stockView = layout.sheets().get(LedgerWorkbook.SETTINGS);
            SheetView dailyView = layout.sheets().get(LedgerWorkbook.DAILY_ASSETS);
            Placement tx = transactionPlacement(txView);
            Placement stocks = stockPlacement(stockView);
            Placement daily = dailyPlacement(dailyView);
            // 3. 延伸
            extend(txView, tx, stockView, stocks, dailyView, daily);
            // 4. 輸入資料
            write(txView, tx, LedgerTable.TRANSACTIONS);
            write(stockView, stocks, LedgerTable.STOCKS);
            write(dailyView, daily, LedgerTable.DAILY_ASSETS);
            monthlyAssets();
            // 5. LivePrices、重算
            livePrices();
            exporting(workbook);
            List<Difference> differences = finish();
            Path file = save();
            List<String> all = new ArrayList<>(warnings);
            Map<String, Integer> counts = new LinkedHashMap<>();
            counts.put("transactions", rows.get(LedgerTable.TRANSACTIONS).size());
            counts.put("stocks", rows.get(LedgerTable.STOCKS).size());
            counts.put("settings", rows.get(LedgerTable.SETTINGS).size());
            counts.put("dailyAssets", rows.get(LedgerTable.DAILY_ASSETS).size());
            counts.put("monthlyAssets", rows.get(LedgerTable.MONTHLY_ASSETS).size());
            return new Result(file, used, snapshot.contents().meta().revision(), List.copyOf(extended),
                    List.copyOf(all), differences, counts);
        }

        // ---- 檢查底稿 ----

        /** 股票清單裡沒有現價的股票（沒有手動價格，prices 也沒有）。 */
        private void missingPrices() {
            LedgerCalculator.Result result = LedgerCalculator.calculate(data, snapshot.live());
            List<String> names = new ArrayList<>();
            for (int i = 0; i < data.stocks().size(); i++) {
                LedgerData.Stock stock = data.stocks().get(i);
                if (LedgerData.tickerKey(stock.ticker()) == null
                        || LedgerCalculator.price(stock, snapshot.live()) != null) {
                    continue;
                }
                boolean held = i < result.holdings().size() && result.holdings().get(i).isHeld();
                names.add(stock.ticker().strip() + (held ? "（持有中）" : ""));
            }
            if (!names.isEmpty()) {
                warnings.add("股票清單裡沒有現價的股票：" + String.join("、", names)
                        + "。匯出檔裡和它們有關的格子可能是錯誤值或空白，和在 Calc 開 portfolio-now.xlsx 時相同");
            }
        }

        /** 4.2：修改任何內容之前，重算整本底稿，逐格和存檔結果比對。 */
        private void selfCheck() throws LedgerExportException {
            LedgerFormulaEngine engine = LedgerFormulaEngine.read(workbook, clock);
            LedgerFormulaEngine.SelfCheck check = engine.selfCheck();
            unsupported(engine);
            if (!check.mismatched().isEmpty()) {
                throw LedgerExportException.conflict("self-check mismatch",
                        "底稿的公式重算結果和存檔結果不同：" + listed(check.mismatched(), "格")
                                + "。請用 Calc 開啟底稿並存檔後再匯出；仍然不同請回報", check.mismatched());
            }
        }

        private void unsupported(LedgerFormulaEngine engine) throws LedgerExportException {
            List<LedgerFormulaEngine.Problem> problems = engine.problems();
            if (problems.isEmpty()) {
                return;
            }
            List<String> items = new ArrayList<>();
            List<String> addresses = new ArrayList<>();
            boolean cycle = false;
            for (LedgerFormulaEngine.Problem problem : problems) {
                items.add(problem.address() + "（" + problem.reason() + "）");
                addresses.add(problem.address());
                cycle |= problem.reason().equals(LedgerFormulaEngine.CYCLE);
            }
            throw LedgerExportException.conflict(cycle ? "circular reference" : "unsupported formula",
                    "底稿有計算器不支援的公式（不支援的函數、名稱、外部參照或循環參照），沒辦法匯出："
                            + listed(items, "格"), addresses);
        }

        // ---- 一般設定 ----

        private void settings() {
            SheetView view = layout.settings();
            SheetView stocks = layout.sheets().get(LedgerWorkbook.SETTINGS);
            XSSFSheet sheet = workbook.getSheet(LedgerWorkbook.SETTINGS);
            int labelCol = view.columns().get(LedgerWorkbookReader.SETTING_LABEL) + 1;
            int valueCol = view.columns().get(LedgerWorkbookReader.SETTING_VALUE) + 1;
            Map<Integer, String> labels = new LinkedHashMap<>();
            List<Integer> empty = new ArrayList<>();
            for (int r = view.headerRow() + 2; r <= stocks.headerRow(); r++) {
                SavedCell label = view.cell(r - 1, labelCol - 1);
                SavedCell value = view.cell(r - 1, valueCol - 1);
                if (label.isEmpty()) {
                    if (value.isEmpty()) {
                        empty.add(r);
                    }
                    continue;
                }
                String text = String.valueOf(label.value()).strip();
                if (label.state() != SavedCell.State.TEXT || text.startsWith(LedgerWorkbookReader.STOCK_SECTION)) {
                    continue;
                }
                labels.put(r, text);
            }
            List<List<Object>> settings = rows.get(LedgerTable.SETTINGS);
            Map<Integer, Integer> matched = new LinkedHashMap<>();
            Set<Integer> used = new HashSet<>();
            for (String name : List.of(LedgerData.FEE_RATE, LedgerData.MANUAL_RATE, LedgerData.CURRENT_RATE,
                    LedgerData.START_MONTH)) {
                Integer db = null;
                for (int i = 0; i < settings.size() && db == null; i++) {
                    if (!matched.containsKey(i) && String.valueOf(settings.get(i).get(0)).contains(name)) {
                        db = i;
                    }
                }
                Integer row = labels.entrySet().stream().filter(e -> !used.contains(e.getKey())
                        && e.getValue().contains(name)).map(Map.Entry::getKey).findFirst().orElse(null);
                if (db != null && row != null) {
                    matched.put(db, row);
                    used.add(row);
                }
            }
            for (int i = 0; i < settings.size(); i++) {
                if (matched.containsKey(i)) {
                    continue;
                }
                String label = String.valueOf(settings.get(i).get(0)).strip();
                Integer row = labels.entrySet().stream().filter(e -> !used.contains(e.getKey())
                        && e.getValue().equals(label)).map(Map.Entry::getKey).findFirst().orElse(null);
                if (row != null) {
                    matched.put(i, row);
                    used.add(row);
                }
            }
            List<Integer> free = new ArrayList<>();
            for (Integer row : labels.keySet()) {
                if (!used.contains(row)) {
                    input(sheet, row, labelCol, null);
                    input(sheet, row, valueCol, null);
                    free.add(row);
                }
            }
            free.addAll(empty);
            for (int i = 0; i < settings.size(); i++) {
                Integer row = matched.get(i);
                if (row == null) {
                    if (free.isEmpty()) {
                        warnings.add("設定『" + settings.get(i).get(0) + "』在底稿沒有位置，沒有匯出");
                        continue;
                    }
                    row = free.remove(0);
                }
                settingRows.put(i, row);
                input(sheet, row, labelCol, settings.get(i).get(0));
                input(sheet, row, valueCol, settings.get(i).get(1));
            }
        }

        // ---- 位置 ----

        private Placement transactionPlacement(SheetView view) {
            XSSFSheet sheet = sheet(view);
            int first = view.headerRow() + 2;
            int[] cols = columns(view);
            List<String> keys = List.of("日期", "類型", LedgerWorkbook.TICKER, "股數", "成交價 (USD)",
                    "其他金額/股息 (USD)");
            int last = first - 1;
            for (Row row : sheet) {
                int r = row.getRowNum() + 1;
                if (r >= first && LedgerWorkbook.TRANSACTION_RESULTS.stream()
                        .allMatch(header -> view.cell(r - 1, header).formula())) {
                    last = r;
                }
            }
            IntPredicate isData = r -> keys.stream().anyMatch(header -> !view.cell(r - 1, header).isEmpty());
            IntPredicate within = r -> !isData.test(r) && LedgerTable.TRANSACTIONS.headers().stream()
                    .map(header -> view.cell(r - 1, header)).anyMatch(cell -> !cell.isEmpty() && !cell.formula());
            XSSFTable own = LedgerRegionExtender.tableAt(sheet, view.headerRow() + 1);
            IntPredicate beyond = r -> blocked(sheet, r, cols, own);
            return place(sheet, first, last, rows.get(LedgerTable.TRANSACTIONS).size(), isData, within, beyond);
        }

        private Placement stockPlacement(SheetView view) {
            XSSFSheet sheet = sheet(view);
            int first = view.headerRow() + 2;
            XSSFTable table = LedgerRegionExtender.tableAt(sheet, view.headerRow() + 1);
            int last = table != null ? LedgerFormulaText.area(table.getCTTable().getRef()).lastRow()
                    : Math.min(view.lastRow(), view.headerRow() + LedgerWorkbookReader.MAX_STOCK_ROWS) + 1;
            IntPredicate isData = r -> r <= last && !view.cell(r - 1, LedgerWorkbook.TICKER).isEmpty();
            IntPredicate within = r -> !isData.test(r) && LedgerTable.STOCKS.headers().stream()
                    .anyMatch(header -> !view.cell(r - 1, header).isEmpty());
            // 表格下面擋住時整段往下搬（4.3.1），不跳過
            return place(sheet, first, last, rows.get(LedgerTable.STOCKS).size(), isData, within, r -> false);
        }

        private Placement dailyPlacement(SheetView view) {
            XSSFSheet sheet = sheet(view);
            int first = view.headerRow() + 2;
            List<String> headers = LedgerTable.DAILY_ASSETS.headers();
            IntPredicate isData = r -> headers.subList(0, 3).stream()
                    .anyMatch(header -> !view.cell(r - 1, header).isEmpty());
            IntPredicate within = r -> !isData.test(r) && !view.cell(r - 1, headers.get(3)).isEmpty();
            int last = first - 1;
            Set<Integer> formulaCols = new HashSet<>();
            view.columns().forEach((header, col) -> {
                if (!headers.contains(header)) {
                    formulaCols.add(col);
                }
            });
            for (Row row : sheet) {
                int r = row.getRowNum() + 1;
                if (r < first) {
                    continue;
                }
                boolean formula = false;
                for (int col : formulaCols) {
                    formula |= view.cell(r - 1, col).formula();
                }
                if (formula || isData.test(r)) {
                    last = r;
                }
            }
            int[] cols = columns(view);
            XSSFTable own = LedgerRegionExtender.tableAt(sheet, view.headerRow() + 1);
            return place(sheet, first, last, rows.get(LedgerTable.DAILY_ASSETS).size(), isData, within,
                    r -> blocked(sheet, r, cols, own));
        }

        /** 4.3「依序放」：先放底稿的資料列，再放最後一個資料列下面的列；跳過不是資料但有內容的列。 */
        private Placement place(XSSFSheet sheet, int first, int last, int count, IntPredicate isData,
                                IntPredicate within, IntPredicate beyond) {
            List<Integer> data = new ArrayList<>();
            for (Row row : sheet) {
                int r = row.getRowNum() + 1;
                if (r >= first && isData.test(r)) {
                    data.add(r);
                }
            }
            // 底稿原本跳過的列（資料列中間的內容列）也不改公式
            int lastData = data.isEmpty() ? first - 1 : data.get(data.size() - 1);
            for (int r = first; r <= Math.min(lastData, last); r++) {
                if (within.test(r)) {
                    skippedRows.add(LedgerRegionExtender.key(sheet.getSheetName(), r));
                }
            }
            List<Integer> positions = new ArrayList<>(data.subList(0, Math.min(count, data.size())));
            List<Integer> unused = new ArrayList<>(data.subList(Math.min(count, data.size()), data.size()));
            List<Integer> skipped = new ArrayList<>();
            int r = lastData;
            while (positions.size() < count) {
                r++;
                boolean content = r <= last ? within.test(r) : beyond.test(r);
                if (content) {
                    skipped.add(r);
                    skippedRows.add(LedgerRegionExtender.key(sheet.getSheetName(), r));
                    continue;
                }
                positions.add(r);
            }
            int newLast = last;
            for (int p : positions) {
                newLast = Math.max(newLast, p);
            }
            if (!skipped.isEmpty()) {
                List<String> numbers = skipped.stream().map(String::valueOf).toList();
                skippedWarnings.add(sheet.getSheetName() + " 第 " + listed(numbers, "列") + " 列有內容、但不是資料，"
                        + "匯出時跳過、保留原樣（資料放在下一列）");
            }
            return new Placement(positions, unused, skipped, last, newLast);
        }

        /** 區域下面的列「有內容」：區域的欄裡有值或公式、合併儲存格、屬於其他表格。 */
        private boolean blocked(XSSFSheet sheet, int r, int[] cols, XSSFTable own) {
            return LedgerRegionExtender.hasContent(sheet, r, cols[0], cols[1])
                    || LedgerRegionExtender.merged(sheet, r, cols[0], cols[1])
                    || LedgerRegionExtender.otherTable(sheet, r, cols[0], cols[1], own);
        }

        // ---- 延伸（4.3.1）----

        private void extend(SheetView txView, Placement tx, SheetView stockView, Placement stocks,
                            SheetView dailyView, Placement daily) throws LedgerExportException {
            SheetView holdingView = layout.sheets().get(LedgerWorkbook.HOLDINGS);
            XSSFSheet holdingSheet = sheet(holdingView);
            int holdingFirst = holdingView.headerRow() + 2;
            XSSFTable holdingTable = LedgerRegionExtender.tableAt(holdingSheet, holdingView.headerRow() + 1);
            int tickerCol = holdingView.columns().get(LedgerWorkbook.TICKER) + 1;
            int holdingLast = holdingFirst - 1;
            if (holdingTable != null) {
                holdingLast = LedgerFormulaText.area(holdingTable.getCTTable().getRef()).lastRow();
            } else {
                for (Row row : holdingSheet) {
                    int r = row.getRowNum() + 1;
                    if (r >= holdingFirst && LedgerRegionExtender.formulaText(holdingSheet, r, tickerCol) != null) {
                        holdingLast = r;
                    }
                }
            }
            int n = stocks.newLast() - stocks.last();
            int holdingSource = 0;
            if (n > 0) {
                holdingSource = holdingSource(holdingSheet, holdingFirst, holdingLast, tickerCol, stocks.last());
                if (holdingSource == 0) {
                    throw holdingsMismatch(stocks.last());
                }
            }

            List<Region> regions = new ArrayList<>();
            List<Runnable> copies = new ArrayList<>();
            List<int[]> moves = new ArrayList<>();
            List<Use> uses = LedgerRegionExtender.uses(workbook);

            // Transactions
            if (tx.newLast() > tx.last()) {
                XSSFSheet sheet = sheet(txView);
                int[] cols = columns(txView);
                regions.add(region(TRANSACTIONS, sheet, txView, tx.last(), tx.newLast(), cols));
                int source = tx.last();
                for (int p : tx.positions()) {
                    if (p > source) {
                        copies.add(() -> LedgerRegionExtender.copyRow(sheet, source, p, cols[0], cols[1],
                                (c, text) -> LedgerFormulaText.shift(text, p - source, 0)));
                    }
                }
            }
            // 股票清單與 Holdings
            if (n > 0) {
                XSSFSheet sheet = sheet(stockView);
                int[] cols = columns(stockView);
                int source = stocks.last();
                moves.add(blockedMove(sheet, STOCKS, cols, source, stocks.newLast(), uses));
                regions.add(region(STOCKS, sheet, stockView, source, stocks.newLast(), cols));
                for (int r = source + 1; r <= stocks.newLast(); r++) {
                    int target = r;
                    copies.add(() -> LedgerRegionExtender.copyRow(sheet, source, target, cols[0], cols[1],
                            (c, text) -> LedgerFormulaText.shift(text, target - source, 0)));
                }
                int[] hCols = columns(holdingView);
                int hLast = holdingLast;
                int hSource = holdingSource;
                moves.add(blockedMove(holdingSheet, HOLDINGS, hCols, hLast, hLast + n, uses));
                regions.add(region(HOLDINGS, holdingSheet, holdingView, hLast, hLast + n, hCols));
                for (int k = 1; k <= n; k++) {
                    int shift = k;
                    int target = hLast + k;
                    copies.add(() -> LedgerRegionExtender.copyRow(holdingSheet, hSource, target, hCols[0], hCols[1],
                            (c, text) -> LedgerFormulaText.shiftHoldings(text, LedgerWorkbook.SETTINGS, shift,
                                    target - hSource)));
                }
            }
            // Daily Assets
            if (daily.newLast() > daily.last()) {
                XSSFSheet sheet = sheet(dailyView);
                int[] cols = columns(dailyView);
                regions.add(region(DAILY_ASSETS, sheet, dailyView, daily.last(), daily.newLast(), cols));
                Map<Integer, Integer> sources = dailySources(sheet, dailyView, daily.last(), cols);
                int formatRow = daily.last();
                for (int p : daily.positions()) {
                    if (p <= formatRow) {
                        continue;
                    }
                    copies.add(() -> {
                        LedgerRegionExtender.copyRow(sheet, formatRow, p, cols[0], cols[1], (c, text) -> null);
                        sources.forEach((col, row) -> {
                            XSSFCell cell = cell(sheet, p, col);
                            XSSFCell origin = cell(sheet, row, col);
                            LedgerRegionExtender.setFormula(cell,
                                    LedgerFormulaText.shift(origin.getCTCell().getF().getStringValue(), p - row, 0),
                                    origin.getCTCell().getF().isSetT() && origin.getCTCell().getF().getT()
                                            == org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellFormulaType.ARRAY);
                        });
                    });
                }
            }
            // Cash Flow、Performance 的月份
            List<int[]> monthChecks = new ArrayList<>();
            YearMonth start = data.startMonth();
            if (start != null) {
                YearMonth target = start.plusMonths(LedgerCalculator.months(data, start) - 1L);
                LedgerFormulaEngine engine = LedgerFormulaEngine.read(workbook, clock);
                for (String name : List.of(LedgerWorkbook.CASH_FLOW, LedgerWorkbook.PERFORMANCE)) {
                    SheetView view = layout.sheets().get(name);
                    XSSFSheet sheet = sheet(view);
                    int monthCol = view.columns().get(LedgerWorkbook.MONTH) + 1;
                    int last = lastFormulaRow(sheet, view.headerRow() + 2, monthCol);
                    if (last == 0) {
                        continue;
                    }
                    YearMonth lastMonth = engine.month(engine.get(name, last, monthCol));
                    if (lastMonth == null) {
                        throw monthsBroken(name, last);
                    }
                    int more = (int) lastMonth.until(target, java.time.temporal.ChronoUnit.MONTHS);
                    if (more <= 0) {
                        continue;
                    }
                    int[] cols = columns(view);
                    int newLast = last + more;
                    String area = name.equals(LedgerWorkbook.CASH_FLOW) ? CASH_FLOW : PERFORMANCE;
                    moves.add(blockedMove(sheet, area, cols, last, newLast, uses));
                    regions.add(region(area, sheet, view, last, newLast, cols));
                    for (int r = last + 1; r <= newLast; r++) {
                        int row = r;
                        copies.add(() -> LedgerRegionExtender.copyRow(sheet, last, row, cols[0], cols[1],
                                (c, text) -> LedgerFormulaText.shift(text, row - last, 0)));
                    }
                    monthChecks.add(new int[]{workbook.getSheetIndex(sheet), monthCol, last, newLast});
                }
            }

            // LivePrices（4.4）
            XSSFSheet live = workbook.getSheet(LIVE_PRICES);
            int liveLast = live == null || livePriceRows().isEmpty() ? 0 : livePriceRows().size() + 1;
            boolean any = !regions.isEmpty();

            // 先在底稿原本的公式與設定上套用規則，再搬、再複製新的列
            LedgerRegionExtender.Rules rules = new LedgerRegionExtender.Rules(regions, live == null ? null
                    : live.getSheetName(), liveLast);
            LedgerRegionExtender.visit(workbook, rules, skippedRows);
            for (int[] move : moves) {
                if (move != null) {
                    LedgerRegionExtender.moveDown(workbook.getSheetAt(move[0]), move[1], move[2]);
                }
            }
            copies.forEach(Runnable::run);

            if (n > 0) {
                for (int k = 1; k <= n; k++) {
                    String text = LedgerRegionExtender.formulaText(holdingSheet, holdingLast + k, tickerCol);
                    if (text == null || !refersTo(text, LedgerWorkbook.HOLDINGS, LedgerWorkbook.SETTINGS,
                            stocks.last() + k)) {
                        throw holdingsMismatch(stocks.last());
                    }
                }
            }
            if (!monthChecks.isEmpty()) {
                LedgerFormulaEngine engine = LedgerFormulaEngine.read(workbook, clock);
                for (int[] check : monthChecks) {
                    String name = workbook.getSheetName(check[0]);
                    YearMonth previous = engine.month(engine.get(name, check[2], check[1]));
                    for (int r = check[2] + 1; r <= check[3]; r++) {
                        YearMonth month = engine.month(engine.get(name, r, check[1]));
                        if (previous == null || !previous.plusMonths(1).equals(month)) {
                            throw monthsBroken(name, r);
                        }
                        previous = month;
                    }
                }
            }

            for (Region region : regions) {
                extended.add(new Extended(region.sheet(), region.area(), region.last(), region.newLast(),
                        rules.count(region.area())));
            }
            if (rules.count(LIVE_PRICES) > 0) {
                extended.add(new Extended(live.getSheetName(), LIVE_PRICES, rules.liveFrom, liveLast,
                        rules.count(LIVE_PRICES)));
            }
            warnings.addAll(skippedWarnings);
            warnings.addAll(movedWarnings);
            if (!rules.notExtended.isEmpty()) {
                warnings.add("這些範圍引用的區域在匯出檔往下延伸了，但起始列不在區域的開頭，沒有延伸："
                        + listed(rules.notExtended, "處") + "。需要的話請改 portfolio-now.xlsx 的範圍");
            }
            if (any && LedgerRegionExtender.hasPivotTables(workbook)) {
                warnings.add("底稿有樞紐分析表：樞紐分析表的範圍不會跟著延伸");
            }
        }

        private Region region(String area, XSSFSheet sheet, SheetView view, int last, int newLast, int[] cols) {
            int first = view.headerRow() + 2;
            int earliest = first;
            outer:
            for (Row row : sheet) {
                int r = row.getRowNum() + 1;
                if (r < first || r > last) {
                    continue;
                }
                for (int c = cols[0]; c <= cols[1]; c++) {
                    XSSFCell cell = (XSSFCell) row.getCell(c - 1);
                    if (cell != null && cell.getCTCell().isSetF()) {
                        earliest = r;
                        break outer;
                    }
                }
            }
            return new Region(area, sheet.getSheetName(), first, Math.max(first, earliest), last, newLast);
        }

        /**
         * 股票清單、Holdings、月份表下面擋住時（4.3.1「擋住的列」）：符合三個條件就整段往下搬，回傳要搬的
         * {工作表索引, 第一列, 列數}；沒有擋住回 null；不能搬丟出 409。
         */
        private int[] blockedMove(XSSFSheet sheet, String area, int[] cols, int last, int newLast, List<Use> uses)
                throws LedgerExportException {
            int first = 0;
            for (int r = last + 1; r <= newLast && first == 0; r++) {
                if (LedgerRegionExtender.hasContent(sheet, r, cols[0], cols[1])
                        || LedgerRegionExtender.merged(sheet, r, cols[0], cols[1])
                        || LedgerRegionExtender.otherTable(sheet, r, cols[0], cols[1], null)) {
                    first = r;
                }
            }
            if (first == 0) {
                return null;
            }
            List<Obstacle> obstacles = LedgerRegionExtender.obstacles(sheet, last + 1, uses);
            if (!obstacles.isEmpty()) {
                List<String> reasons = new ArrayList<>();
                List<String> locations = new ArrayList<>();
                for (Obstacle obstacle : obstacles) {
                    reasons.add(obstacle.reason().startsWith("被") ? obstacle.reason()
                            : obstacle.reason() + "（" + obstacle.location() + "）");
                    locations.add(obstacle.location());
                }
                throw LedgerExportException.conflict("cannot extend",
                        sheet.getSheetName() + " 第 " + first + " 列有內容，" + area + " 沒辦法往下延伸到第 " + newLast
                                + " 列：那些列" + listed(reasons, "處") + "，不能自動往下搬。請把那些內容移開後再匯出",
                        locations);
            }
            int n = newLast - last;
            int[] content = LedgerRegionExtender.contentRows(sheet, last + 1);
            if (content != null) {
                movedWarnings.add(sheet.getSheetName() + " 第 " + content[0] + "～" + content[1] + " 列的內容在匯出檔"
                        + "往下移了 " + n + " 列（現在是第 " + (content[0] + n) + "～" + (content[1] + n) + " 列），讓"
                        + area + "往下延伸");
            }
            return new int[]{workbook.getSheetIndex(sheet), last + 1, n};
        }

        /** Holdings「Ticker」欄的公式引用股票清單第 stockLast 列的那一列（有幾列時取最後一列）；沒有是 0。 */
        private int holdingSource(XSSFSheet sheet, int first, int last, int tickerCol, int stockLast) {
            int source = 0;
            for (int r = first; r <= last; r++) {
                String text = LedgerRegionExtender.formulaText(sheet, r, tickerCol);
                if (text != null && refersTo(text, sheet.getSheetName(), LedgerWorkbook.SETTINGS, stockLast)) {
                    source = r;
                }
            }
            return source;
        }

        private boolean refersTo(String formula, String own, String sheet, int row) {
            for (Ref ref : LedgerFormulaText.refs(formula)) {
                if (ref.kind() == Kind.CELL && !ref.external() && sheet.equalsIgnoreCase(ref.sheetOr(own))
                        && ref.a().row == row) {
                    return true;
                }
            }
            return false;
        }

        private LedgerExportException holdingsMismatch(int stockLast) {
            return LedgerExportException.conflict("cannot extend",
                    "Holdings 沒有一列對應股票清單的最後一列（Settings 第 " + stockLast + " 列），沒辦法延伸 Holdings",
                    List.of("Settings row " + stockLast));
        }

        private LedgerExportException monthsBroken(String sheet, int row) {
            return LedgerExportException.conflict("cannot extend",
                    sheet + " 的月份公式往下延伸後不是逐月增加（第 " + row + " 列）", List.of(sheet + " row " + row));
        }

        /** Daily Assets：每一欄上面最近一列有公式的那一格（跳過不是資料但有內容的列）。 */
        private Map<Integer, Integer> dailySources(XSSFSheet sheet, SheetView view, int last, int[] cols) {
            Map<Integer, Integer> sources = new TreeMap<>();
            int first = view.headerRow() + 2;
            for (int c = cols[0]; c <= cols[1]; c++) {
                for (int r = last; r >= first; r--) {
                    if (skippedRows.contains(LedgerRegionExtender.key(sheet.getSheetName(), r))) {
                        continue;
                    }
                    if (LedgerRegionExtender.formulaText(sheet, r, c) != null) {
                        sources.put(c, r);
                        break;
                    }
                }
            }
            return sources;
        }

        private int lastFormulaRow(XSSFSheet sheet, int first, int col) {
            int last = 0;
            for (Row row : sheet) {
                int r = row.getRowNum() + 1;
                if (r >= first && LedgerRegionExtender.formulaText(sheet, r, col) != null) {
                    last = r;
                }
            }
            return last;
        }

        // ---- 寫入輸入資料 ----

        private void write(SheetView view, Placement placement, LedgerTable table) {
            XSSFSheet sheet = sheet(view);
            List<List<Object>> values = rows.get(table);
            for (int i = 0; i < placement.positions().size(); i++) {
                writeRow(sheet, view, table, placement.positions().get(i), values.get(i));
            }
            for (int r : placement.unused()) {
                writeRow(sheet, view, table, r, null);
            }
        }

        private void writeRow(XSSFSheet sheet, SheetView view, LedgerTable table, int row, List<Object> values) {
            for (int k = 0; k < table.fields().size(); k++) {
                int col = view.columns().get(table.fields().get(k).header()) + 1;
                input(sheet, row, col, values == null ? null : values.get(k));
            }
        }

        /** 每月期末總資產：依 Performance 每一列的月份（延伸之後）寫入；資料庫沒有的月份寫空白。 */
        private void monthlyAssets() {
            SheetView view = layout.sheets().get(LedgerWorkbook.PERFORMANCE);
            XSSFSheet sheet = sheet(view);
            int monthCol = view.columns().get(LedgerWorkbook.MONTH) + 1;
            int endingCol = view.columns().get(LedgerTable.MONTHLY_ASSETS.headers().get(1)) + 1;
            int first = view.headerRow() + 2;
            XSSFTable table = LedgerRegionExtender.tableAt(sheet, view.headerRow() + 1);
            int last = table != null ? LedgerFormulaText.area(table.getCTTable().getRef()).lastRow()
                    : lastFormulaRow(sheet, first, monthCol);
            Map<YearMonth, Double> endings = new LinkedHashMap<>();
            for (List<Object> row : rows.get(LedgerTable.MONTHLY_ASSETS)) {
                endings.put((YearMonth) row.get(0), (Double) row.get(1));
            }
            Set<YearMonth> written = new HashSet<>();
            boolean started = data.startMonth() != null;
            LedgerFormulaEngine engine = started ? LedgerFormulaEngine.read(workbook, clock) : null;
            for (int r = first; r <= last; r++) {
                YearMonth month = started ? engine.month(engine.get(sheet.getSheetName(), r, monthCol)) : null;
                if (month != null && month.getYear() <= 1900) {
                    month = null;
                }
                Double value = month == null || written.contains(month) ? null : endings.get(month);
                if (value != null) {
                    written.add(month);
                }
                input(sheet, r, endingCol, value);
            }
            endings.keySet().stream().filter(month -> !written.contains(month)).forEach(unwrittenMonths::add);
            List<String> left = endings.keySet().stream().filter(month -> !written.contains(month))
                    .map(YearMonth::toString).toList();
            if (!left.isEmpty()) {
                warnings.add("這些月份的期末總資產在績效起始月份之前（或績效起始月份空白），Performance 沒有這一列，沒有匯出："
                        + String.join("、", left));
            }
        }

        // ---- LivePrices（4.4）----

        /** 要寫的現價：股票清單裡有價格的股票依清單順序在前，其他依 Ticker 排序。 */
        private List<LedgerDatabase.PriceRow> livePriceRows() {
            Map<String, LedgerDatabase.PriceRow> byKey = snapshot.priceRows();
            Set<String> done = new LinkedHashSet<>();
            List<LedgerDatabase.PriceRow> out = new ArrayList<>();
            for (LedgerData.Stock stock : data.stocks()) {
                String key = LedgerData.tickerKey(stock.ticker());
                LedgerDatabase.PriceRow row = key == null ? null : byKey.get(key);
                if (row != null && priced(row) && done.add(key)) {
                    out.add(row);
                }
            }
            List<LedgerDatabase.PriceRow> others = new ArrayList<>();
            for (LedgerDatabase.PriceRow row : snapshot.prices()) {
                String key = LedgerData.tickerKey(row.ticker());
                if (key != null && priced(row) && !done.contains(key)) {
                    others.add(row);
                }
            }
            others.sort(Comparator.comparing(LedgerDatabase.PriceRow::ticker));
            for (LedgerDatabase.PriceRow row : others) {
                if (done.add(LedgerData.tickerKey(row.ticker()))) {
                    out.add(row);
                }
            }
            return out;
        }

        private boolean priced(LedgerDatabase.PriceRow row) {
            return row.price() != null && Double.isFinite(row.price());
        }

        private void livePrices() {
            XSSFSheet sheet = workbook.getSheet(LIVE_PRICES);
            if (sheet == null) {
                warnings.add("底稿沒有 LivePrices 工作表，匯出檔沒有即時價格");
                return;
            }
            for (Row row : sheet) {
                for (Cell cell : row) {
                    XSSFCell each = (XSSFCell) cell;
                    if (each.getCTCell().isSetF()) {
                        each.removeFormula();
                    }
                    if (each.getCellType() != org.apache.poi.ss.usermodel.CellType.BLANK) {
                        each.setBlank();
                    }
                }
            }
            List<Object> header = List.of("Ticker", "CurrentPrice", "UpdatedAt");
            for (int c = 0; c < 3; c++) {
                setValue(cell(sheet, 1, c + 1), header.get(c));
            }
            int r = 2;
            for (LedgerDatabase.PriceRow row : livePriceRows()) {
                setValue(cell(sheet, r, 1), row.ticker());
                setValue(cell(sheet, r, 2), row.price());
                if (row.updatedAt() != null) {
                    setValue(cell(sheet, r, 3), row.updatedAt());
                }
                r++;
            }
        }

        // ---- 重算、存檔結果、核對 ----

        private List<Difference> finish() throws LedgerExportException {
            LedgerFormulaEngine engine = LedgerFormulaEngine.read(workbook, clock);
            for (Pending p : pending) {
                engine.override(p.sheet(), p.row(), p.col(), p.value());
            }
            engine.recalc();
            unsupported(engine);
            for (Pending p : pending) {
                XSSFCell cell = cell(workbook.getSheet(p.sheet()), p.row(), p.col());
                Object result = engine.formulaResult(p.sheet(), p.row(), p.col());
                if (!equalInput(result, p.value())) {
                    cell.removeFormula();
                    setValue(cell, p.value());
                }
            }
            engine.forEachFormula((sheetName, r, c, value) -> {
                XSSFRow row = workbook.getSheet(sheetName).getRow(r - 1);
                XSSFCell cell = row == null ? null : row.getCell(c - 1);
                if (cell != null && cell.getCTCell().isSetF()) {
                    cached(cell, value);
                }
            });
            byte[] bytes;
            try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                workbook.write(out);
                bytes = out.toByteArray();
            } catch (IOException e) {
                throw new IllegalStateException(e.getClass().getName());
            }
            this.bytes = bytes;
            return check(bytes);
        }

        private byte[] bytes;

        /**
         * 4.6：用階段 1 的讀取與核對比對匯出檔與資料庫。
         * <ul>
         *   <li>一般設定依標籤放（4.3），活頁簿讀回的順序是列的順序，所以資料庫的設定也照放的列排好再比。</li>
         *   <li>warnings 已經說明、沒有匯出的輸入資料（設定沒有位置、績效起始月份之前的月份）不算；它們不影響計算。</li>
         * </ul>
         */
        private List<Difference> check(byte[] bytes) {
            Map<LedgerTable, List<List<Object>>> expected = new EnumMap<>(rows);
            List<List<Object>> settings = new ArrayList<>();
            settingRows.entrySet().stream().sorted(Map.Entry.comparingByValue())
                    .forEach(entry -> settings.add(rows.get(LedgerTable.SETTINGS).get(entry.getKey())));
            expected.put(LedgerTable.SETTINGS, settings);
            expected.put(LedgerTable.MONTHLY_ASSETS, rows.get(LedgerTable.MONTHLY_ASSETS).stream()
                    .filter(row -> !unwrittenMonths.contains((YearMonth) row.get(0))).toList());
            try (LedgerWorkbook book = LedgerWorkbookReader.read(bytes)) {
                LedgerCheckResult result = LedgerChecker.check(book, expected);
                List<String> inputs = new ArrayList<>();
                for (Difference d : result.differences()) {
                    if (d.outcome() == Outcome.MISMATCHED && (LedgerChecker.INPUT_DIFFERENT.equals(d.note())
                            || LedgerChecker.COUNT_DIFFERENT.equals(d.note()))) {
                        // 只有位置，不含內容（非預期的例外，log 只記類別）
                        inputs.add(d.sheet() + "!" + d.cell() + " " + d.column());
                    }
                }
                if (!inputs.isEmpty()) {
                    throw new IllegalStateException("exported inputs differ from the database: "
                            + String.join(", ", inputs.subList(0, Math.min(MAX_LISTED, inputs.size()))));
                }
                return result.differences().stream().filter(d -> d.outcome() == Outcome.MISMATCHED
                        && !LedgerChecker.INPUT_DIFFERENT.equals(d.note())
                        && !LedgerChecker.COUNT_DIFFERENT.equals(d.note())).toList();
            } catch (LedgerImportException e) {
                throw new IllegalStateException("exported workbook cannot be read back");
            } catch (IOException e) {
                throw new IllegalStateException(e.getClass().getName());
            }
        }

        /** 4.7：先寫暫存檔，再改成正式檔名（同名加 -2、-3，不覆蓋）；失敗時不留下任何檔案。 */
        private Path save() throws LedgerExportException {
            if (Files.exists(reportDir) && !Files.isDirectory(reportDir)) {
                throw unwritable();
            }
            String stamp = FILE_TIME.format(clock.instant().atZone(LedgerCheckReport.TAIPEI));
            Path temp = null;
            try {
                Files.createDirectories(reportDir);
                temp = Files.createTempFile(reportDir, "." + FILE_PREFIX, ".tmp");
                Files.write(temp, bytes);
                for (int k = 1; ; k++) {
                    Path target = reportDir.resolve(FILE_PREFIX + stamp + (k == 1 ? "" : "-" + k) + ".xlsx");
                    try {
                        Files.move(temp, target);
                        temp = null;
                        return target;
                    } catch (FileAlreadyExistsException e) {
                        if (k > 999) {
                            throw e;
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                throw unwritable();
            } finally {
                if (temp != null) {
                    try {
                        Files.deleteIfExists(temp);
                    } catch (IOException e) {
                        // 盡量清掉
                    }
                }
            }
        }

        private LedgerExportException unwritable() {
            return LedgerExportException.unavailable("report dir unwritable",
                    "報表資料夾寫不進去：" + reportDir + "（設定 stock.report.dir）");
        }

        // ---- 儲存格 ----

        private XSSFSheet sheet(SheetView view) {
            return workbook.getSheet(view.sheetName());
        }

        /** 區域的欄：第一個到最後一個有表頭的欄（從 1 開始）。 */
        private int[] columns(SheetView view) {
            int min = Integer.MAX_VALUE;
            int max = 0;
            for (int col : view.columns().values()) {
                min = Math.min(min, col + 1);
                max = Math.max(max, col + 1);
            }
            return new int[]{min, max};
        }

        private XSSFCell cell(XSSFSheet sheet, int row, int col) {
            XSSFRow r = sheet.getRow(row - 1);
            if (r == null) {
                r = sheet.createRow(row - 1);
            }
            XSSFCell cell = r.getCell(col - 1);
            return cell == null ? r.createCell(col - 1) : cell;
        }

        /** 寫輸入格：有公式時先記下，重算後再決定；沒有公式就直接寫值。 */
        private void input(XSSFSheet sheet, int row, int col, Object value) {
            Object cellValue = cellValue(value);
            XSSFRow r = sheet.getRow(row - 1);
            XSSFCell existing = r == null ? null : r.getCell(col - 1);
            if (existing != null && existing.getCTCell().isSetF()) {
                pending.removeIf(p -> p.sheet().equals(sheet.getSheetName()) && p.row() == row && p.col() == col);
                pending.add(new Pending(sheet.getSheetName(), row, col, cellValue));
                return;
            }
            if (cellValue == null && (existing == null
                    || existing.getCellType() == org.apache.poi.ss.usermodel.CellType.BLANK)) {
                return;
            }
            setValue(cell(sheet, row, col), cellValue);
        }

        /** 資料庫的值 → 儲存格的值：日期、月份是日期序號。 */
        private Object cellValue(Object value) {
            if (value instanceof LocalDate date) {
                return LedgerFormulaEngine.serial(date, date1904);
            }
            if (value instanceof YearMonth month) {
                return LedgerFormulaEngine.serial(month.atDay(1), date1904);
            }
            return value;
        }

        private void setValue(XSSFCell cell, Object value) {
            Object v = cellValue(value);
            if (v == null) {
                cell.setBlank();
            } else if (v instanceof Double d) {
                cell.setCellValue(d);
            } else if (v instanceof Number number) {
                cell.setCellValue(number.doubleValue());
            } else {
                cell.setCellValue(v.toString());
            }
        }

        /** 公式格的存檔結果，型別照計算結果。 */
        private void cached(XSSFCell cell, Object value) {
            if (value instanceof Double d) {
                cell.setCellValue(d == 0 ? 0.0 : d);
            } else if (value instanceof String s) {
                cell.setCellValue(s);
            } else if (value instanceof Boolean b) {
                cell.setCellValue(b);
            } else if (value instanceof LedgerFormulaEngine.XlError error) {
                FormulaError known = null;
                try {
                    known = FormulaError.forString(error.code());
                } catch (IllegalArgumentException e) {
                    // 不認得的錯誤代碼，原樣寫入
                }
                if (known != null) {
                    cell.setCellErrorValue(known);
                } else {
                    cell.getCTCell().setT(STCellType.E);
                    cell.getCTCell().setV(error.code());
                }
            } else {
                cell.setCellValue("");
            }
        }

        /** 「等於」：數字差 ≤ 1e-9；文字完全相同；要寫空白時，公式的結果是空白或空字串。 */
        private boolean equalInput(Object result, Object value) {
            if (value == null) {
                return result == null || "".equals(result);
            }
            if (value instanceof Double v && result instanceof Double r) {
                return Math.abs(v - r) <= INPUT_TOLERANCE;
            }
            return value instanceof String && Objects.equals(value, result);
        }
    }
}
