package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerTable.Field;
import idv.anlick.stock.service.ledger.LedgerTable.Kind;
import idv.anlick.stock.service.ledger.LedgerWorkbook.InputRow;
import idv.anlick.stock.service.ledger.LedgerWorkbook.SheetView;
import idv.anlick.stock.service.ledger.LedgerWorkbook.Warning;
import idv.anlick.stock.service.ledger.SavedCell.State;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 讀 portfolio-now.xlsx 的輸入資料與存檔結果。依表頭名稱找欄位；公式一律取上次存檔的結果，不重算。
 * 有問題的資料一次列出全部，然後中止（{@link LedgerImportException}），不猜。
 */
final class LedgerWorkbookReader {

    static final String SAVE_HINT = "公式沒有存檔結果，請用 Calc 開啟並存檔";
    static final String MONTH_HINT = "期末總資產不知道是哪個月份，請在 Settings 填績效起始月份，用 Calc 存檔後重跑";
    static final String SETTING_LABEL = "設定項目";
    static final String SETTING_VALUE = "值";
    static final String STOCK_SECTION = "股票清單";
    private static final int HEADER_SEARCH_ROWS = 60;
    /** 沒有表格範圍時最多往下讀幾列，和 PortfolioSheetReader 相同。 */
    static final int MAX_STOCK_ROWS = 60;

    private final XSSFWorkbook workbook;
    private final boolean date1904;
    private final List<String> problems = new ArrayList<>();
    private final List<Warning> warnings = new ArrayList<>();
    private final Map<String, SheetView> sheets = new HashMap<>();
    private final Map<LedgerTable, List<InputRow>> inputs = new EnumMap<>(LedgerTable.class);
    private final Map<String, Double> livePrices = new HashMap<>();

    private LedgerWorkbookReader(XSSFWorkbook workbook) {
        this.workbook = workbook;
        this.date1904 = workbook.isDate1904();
        for (LedgerTable table : LedgerTable.values()) {
            inputs.put(table, new ArrayList<>());
        }
    }

    /**
     * @param bytes 整份活頁簿（呼叫端先讀進記憶體，解析時不佔用檔案）
     * @return 核對完由呼叫端關閉
     */
    static LedgerWorkbook read(byte[] bytes) throws IOException, LedgerImportException {
        XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes));
        try {
            return new LedgerWorkbookReader(workbook).read();
        } catch (LedgerImportException | RuntimeException e) {
            workbook.close();
            throw e;
        }
    }

    /**
     * 匯出 xlsx 用的版面（規格階段 3 4.3「找欄位」）：各工作表的表頭列與欄位，找法和 {@link #read} 相同，不讀資料。
     *
     * @param sheets   工作表名稱 → 表頭（Settings 是股票清單的表頭；Dashboard 只有標籤）
     * @param settings Settings 一般設定區（「設定項目」「值」）的表頭
     */
    record Layout(Map<String, SheetView> sheets, SheetView settings) {
    }

    /** 缺工作表、表頭、標籤或必要的設定項目時丟出例外，列出全部問題。 */
    static Layout layout(XSSFWorkbook workbook) throws LedgerImportException {
        LedgerWorkbookReader reader = new LedgerWorkbookReader(workbook);
        SheetView[] views = reader.locate();
        SheetView settings = null;
        if (views[2] != null) {
            settings = reader.settingsView(views[2]);
            if (settings != null) {
                reader.requireSettings(settings, views[2]);
            }
        }
        if (!reader.problems.isEmpty()) {
            throw new LedgerImportException(reader.problems);
        }
        return new Layout(Map.copyOf(reader.sheets), settings);
    }

    /** 找各工作表的表頭；回傳 Transactions、Performance、Settings（股票清單）、Daily Assets 的表頭。 */
    private SheetView[] locate() {
        SheetView transactions = table(LedgerWorkbook.TRANSACTIONS, LedgerTable.TRANSACTIONS.headers(),
                LedgerWorkbook.TRANSACTION_RESULTS);
        table(LedgerWorkbook.HOLDINGS, List.of(LedgerWorkbook.TICKER), LedgerWorkbook.HOLDING_RESULTS);
        dashboard();
        table(LedgerWorkbook.CASH_FLOW, List.of(LedgerWorkbook.MONTH), LedgerWorkbook.CASH_FLOW_RESULTS);
        SheetView performance = table(LedgerWorkbook.PERFORMANCE, LedgerTable.MONTHLY_ASSETS.headers(),
                LedgerWorkbook.PERFORMANCE_RESULTS);
        SheetView stocks = table(LedgerWorkbook.SETTINGS, LedgerTable.STOCKS.headers(),
                List.of(LedgerWorkbook.LIVE_PRICE));
        SheetView daily = table(LedgerWorkbook.DAILY_ASSETS, LedgerTable.DAILY_ASSETS.headers(),
                List.of(LedgerWorkbook.DAILY_CHANGE));
        return new SheetView[]{transactions, performance, stocks, daily};
    }

    private LedgerWorkbook read() throws LedgerImportException {
        SheetView[] views = locate();
        SheetView transactions = views[0];
        SheetView performance = views[1];
        SheetView stocks = views[2];
        SheetView daily = views[3];

        if (transactions != null) {
            readTransactions(transactions);
        }
        LocalDate start = null;
        if (stocks != null) {
            start = readSettings(stocks);
            readStocks(stocks);
        }
        if (performance != null) {
            readMonthlyAssets(performance, start);
        }
        if (daily != null) {
            readDailyAssets(daily);
        }
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            if (!LedgerWorkbook.SHEETS.contains(workbook.getSheetName(i))) {
                warnings.add(new Warning("沒有匯入的工作表", workbook.getSheetName(i), "整張工作表沒有匯入"));
            }
        }
        if (!problems.isEmpty()) {
            throw new LedgerImportException(problems);
        }
        return new LedgerWorkbook(workbook, inputs, sheets, livePrices, warnings);
    }

    // ---- 找工作表、表頭、標籤 ----

    private XSSFSheet sheet(String name) {
        XSSFSheet sheet = workbook.getSheet(name);
        if (sheet == null) {
            problems.add("缺工作表：" + name);
        }
        return sheet;
    }

    /** 找表頭列（符合最多表頭的那一列）；缺任何表頭就記下問題並回 null。 */
    private SheetView table(String name, List<String> inputHeaders, List<String> resultHeaders) {
        XSSFSheet sheet = sheet(name);
        if (sheet == null) {
            return null;
        }
        List<String> required = new ArrayList<>(inputHeaders);
        required.addAll(resultHeaders);
        SheetView best = null;
        long bestCount = 1;
        for (int r = 0; r <= Math.min(sheet.getLastRowNum(), HEADER_SEARCH_ROWS); r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            Map<String, Integer> headers = SheetView.headers(row);
            long count = required.stream().filter(headers::containsKey).count();
            if (count > bestCount) {
                best = new SheetView(sheet, r, headers);
                bestCount = count;
            }
        }
        if (best == null) {
            problems.add(name + "：找不到表頭列（" + String.join("、", required) + "）");
            return null;
        }
        boolean complete = true;
        for (String header : required) {
            if (!best.columns().containsKey(header)) {
                problems.add(name + " 第 " + (best.headerRow() + 1) + " 列：缺表頭「" + header + "」");
                complete = false;
            }
        }
        if (!complete) {
            return null;
        }
        sheets.put(name, best);
        return best;
    }

    private void dashboard() {
        XSSFSheet sheet = sheet(LedgerWorkbook.DASHBOARD);
        if (sheet == null) {
            return;
        }
        SheetView view = new SheetView(sheet, -1, Map.of());
        for (String label : LedgerWorkbook.DASHBOARD_LABELS) {
            findLabel(view, sheet, label, sheet.getLastRowNum());
        }
        sheets.put(LedgerWorkbook.DASHBOARD, view);
    }

    /** 找文字完全等於 label 的第一格，值在正下方。 */
    private void findLabel(SheetView view, XSSFSheet sheet, String label, int lastRow) {
        for (Row row : sheet) {
            for (Cell cell : row) {
                SavedCell saved = SavedCell.of(cell, cell.getRowIndex(), cell.getColumnIndex());
                if (row.getRowNum() <= lastRow && saved.state() == State.TEXT
                        && label.equals(((String) saved.value()).strip())) {
                    view.labels().put(label, new int[]{cell.getRowIndex() + 1, cell.getColumnIndex()});
                    return;
                }
            }
        }
        problems.add(sheet.getSheetName() + "：缺標籤「" + label + "」");
    }

    // ---- 各資料表 ----

    private void readTransactions(SheetView view) {
        List<String> keys = List.of("日期", "類型", LedgerWorkbook.TICKER, "股數", "成交價 (USD)", "其他金額/股息 (USD)");
        for (int r = view.headerRow() + 1; r <= view.lastRow(); r++) {
            int row = r;
            if (keys.stream().allMatch(header -> view.cell(row, header).isEmpty())) {
                // 手續費欄預先填好公式，只有手動輸入的內容才提醒
                boolean leftover = LedgerTable.TRANSACTIONS.headers().stream().map(header -> view.cell(row, header))
                        .anyMatch(cell -> !cell.isEmpty() && !cell.formula());
                if (leftover) {
                    notImported(LedgerWorkbook.TRANSACTIONS, r, "只填了帳戶、手續費、稅額、匯率或備註等欄位，不是一筆交易");
                }
                continue;
            }
            require(view, r, "日期", "缺日期");
            require(view, r, "類型", "缺類型");
            inputs.get(LedgerTable.TRANSACTIONS).add(inputRow(LedgerWorkbook.TRANSACTIONS, view,
                    LedgerTable.TRANSACTIONS, r));
        }
    }

    /** Settings 一般設定區的表頭（「設定項目」「值」），順便找有效匯率的標籤；缺的時候記下問題並回 null。 */
    private SheetView settingsView(SheetView stocks) {
        XSSFSheet sheet = workbook.getSheet(LedgerWorkbook.SETTINGS);
        findLabel(stocks, sheet, LedgerWorkbook.EFFECTIVE_RATE, stocks.headerRow() - 1);
        SheetView view = null;
        for (int r = 0; r < stocks.headerRow() && view == null; r++) {
            Map<String, Integer> headers = sheet.getRow(r) == null ? Map.of() : SheetView.headers(sheet.getRow(r));
            if (headers.containsKey(SETTING_LABEL) && headers.containsKey(SETTING_VALUE)) {
                view = new SheetView(sheet, r, headers);
            }
        }
        if (view == null) {
            problems.add(LedgerWorkbook.SETTINGS + "：缺表頭「" + SETTING_LABEL + "」「" + SETTING_VALUE + "」");
        }
        return view;
    }

    /** 匯出用：四個必要的設定項目在底稿都要有一列（標籤含那個名稱）。 */
    private void requireSettings(SheetView view, SheetView stocks) {
        List<String> missing = new ArrayList<>(List.of(LedgerData.FEE_RATE, LedgerData.MANUAL_RATE,
                LedgerData.CURRENT_RATE, LedgerData.START_MONTH));
        for (int r = view.headerRow() + 1; r < stocks.headerRow(); r++) {
            SavedCell label = view.cell(r, SETTING_LABEL);
            if (label.state() == State.TEXT) {
                String name = (String) label.value();
                missing.removeIf(name::contains);
            }
        }
        missing.forEach(name -> problems.add(LedgerWorkbook.SETTINGS + "：缺設定項目「" + name + "」"));
    }

    /** 一般設定：「設定項目」「值」表頭以下、股票清單以上；回傳績效起始月份。 */
    private LocalDate readSettings(SheetView stocks) {
        SheetView view = settingsView(stocks);
        if (view == null) {
            return null;
        }
        LocalDate start = null;
        List<String> missing = new ArrayList<>(List.of(LedgerData.FEE_RATE, LedgerData.MANUAL_RATE,
                LedgerData.CURRENT_RATE, LedgerData.START_MONTH));
        for (int r = view.headerRow() + 1; r < stocks.headerRow(); r++) {
            SavedCell label = view.cell(r, SETTING_LABEL);
            SavedCell value = view.cell(r, SETTING_VALUE);
            if (label.isEmpty()) {
                if (!value.isEmpty()) {
                    notImported(LedgerWorkbook.SETTINGS, r, "有值但沒有設定項目的名稱");
                }
                continue;
            }
            Object text = input(LedgerWorkbook.SETTINGS, label, Kind.TEXT);
            if (!(text instanceof String name) || name.strip().startsWith(STOCK_SECTION)) {
                continue;
            }
            boolean month = name.contains(LedgerData.START_MONTH);
            boolean number = name.contains(LedgerData.FEE_RATE) || name.contains(LedgerData.MANUAL_RATE)
                    || name.contains(LedgerData.CURRENT_RATE);
            Object converted = input(LedgerWorkbook.SETTINGS, value, month ? Kind.DATE : number ? Kind.NUMBER : Kind.ANY);
            if (month && converted instanceof LocalDate date) {
                start = date;
            }
            missing.removeIf(name::contains);
            List<Object> values = new ArrayList<>();
            values.add(name);
            values.add(converted);
            inputs.get(LedgerTable.SETTINGS).add(new InputRow(r, values, List.of(label.address(), value.address())));
        }
        missing.forEach(name -> problems.add(LedgerWorkbook.SETTINGS + "：缺設定項目「" + name + "」"));
        return start;
    }

    private void readStocks(SheetView view) {
        Map<String, String> seen = new HashMap<>();
        int last = view.lastTableRow(Math.min(view.lastRow(), view.headerRow() + MAX_STOCK_ROWS));
        for (int r = view.headerRow() + 1; r <= last; r++) {
            int row = r;
            SavedCell ticker = view.cell(r, LedgerWorkbook.TICKER);
            if (ticker.isEmpty()) {
                if (LedgerTable.STOCKS.headers().stream().anyMatch(header -> !view.cell(row, header).isEmpty())) {
                    notImported(LedgerWorkbook.SETTINGS, r, "股票清單這一列沒有 Ticker");
                }
                continue;
            }
            InputRow input = inputRow(LedgerWorkbook.SETTINGS, view, LedgerTable.STOCKS, r);
            inputs.get(LedgerTable.STOCKS).add(input);
            String key = LedgerData.tickerKey((String) input.values().get(0));
            if (key == null) {
                continue;
            }
            String first = seen.putIfAbsent(key, ticker.address());
            if (first != null) {
                problems.add(at(LedgerWorkbook.SETTINGS, ticker) + "Ticker 和 " + first + " 重複");
            }
            // 公式欄，不是輸入欄：錯誤值、文字、沒有存檔結果都當作沒有即時價格，不中止
            Double live = view.cell(r, LedgerWorkbook.LIVE_PRICE).number();
            if (live != null) {
                livePrices.put(key, live);
            }
        }
    }

    private void readMonthlyAssets(SheetView view, LocalDate start) {
        String ending = LedgerTable.MONTHLY_ASSETS.headers().get(1);
        Map<YearMonth, String> seen = new HashMap<>();
        for (int r = view.headerRow() + 1; r <= view.lastTableRow(view.lastRow()); r++) {
            SavedCell cell = view.cell(r, ending);
            if (cell.isEmpty() || !(input(LedgerWorkbook.PERFORMANCE, cell, Kind.NUMBER) instanceof Double total)) {
                continue;
            }
            SavedCell monthCell = view.cell(r, LedgerWorkbook.MONTH);
            YearMonth month = start == null ? null : month(monthCell);
            if (month == null) {
                problems.add(at(LedgerWorkbook.PERFORMANCE, cell) + MONTH_HINT);
                continue;
            }
            String first = seen.putIfAbsent(month, monthCell.address());
            if (first != null) {
                problems.add(at(LedgerWorkbook.PERFORMANCE, monthCell) + "月份和 " + first + " 重複。" + MONTH_HINT);
                continue;
            }
            inputs.get(LedgerTable.MONTHLY_ASSETS).add(new InputRow(r, List.of(month, total),
                    List.of(monthCell.address(), cell.address())));
        }
    }

    private void readDailyAssets(SheetView view) {
        Map<LocalDate, String> seen = new HashMap<>();
        List<String> headers = LedgerTable.DAILY_ASSETS.headers();
        for (int r = view.headerRow() + 1; r <= view.lastRow(); r++) {
            int row = r;
            if (headers.subList(0, 3).stream().allMatch(header -> view.cell(row, header).isEmpty())) {
                if (!view.cell(r, headers.get(3)).isEmpty()) {
                    notImported(LedgerWorkbook.DAILY_ASSETS, r, "只有備註，沒有日期與總資產");
                }
                continue;
            }
            require(view, r, headers.get(0), "缺日期");
            InputRow input = inputRow(LedgerWorkbook.DAILY_ASSETS, view, LedgerTable.DAILY_ASSETS, r);
            inputs.get(LedgerTable.DAILY_ASSETS).add(input);
            if (input.values().get(0) instanceof LocalDate date) {
                String first = seen.putIfAbsent(date, input.addresses().get(0));
                if (first != null) {
                    problems.add(LedgerWorkbook.DAILY_ASSETS + "!" + input.addresses().get(0) + "：日期和 " + first
                            + " 重複");
                }
            }
        }
    }

    // ---- 儲存格 ----

    private InputRow inputRow(String sheet, SheetView view, LedgerTable table, int row) {
        List<Object> values = new ArrayList<>();
        List<String> addresses = new ArrayList<>();
        for (Field field : table.fields()) {
            SavedCell cell = view.cell(row, field.header());
            values.add(input(sheet, cell, field.kind()));
            addresses.add(cell.address());
        }
        return new InputRow(row, values, addresses);
    }

    private void require(SheetView view, int row, String header, String problem) {
        SavedCell cell = view.cell(row, header);
        if (cell.isEmpty()) {
            problems.add(at(view.sheetName(), cell) + problem);
        }
    }

    /** 輸入格的值；不能用的內容記下問題並回 null。 */
    private Object input(String sheet, SavedCell cell, Kind kind) {
        String problem = null;
        switch (cell.state()) {
            case BLANK -> {
                return null;
            }
            case NO_RESULT -> problem = SAVE_HINT;
            case ERROR -> problem = "是錯誤值";
            case BOOLEAN -> problem = "是邏輯值（TRUE / FALSE），請改成文字或數字";
            case TEXT -> {
                String text = (String) cell.value();
                if (text.isEmpty()) {
                    return null;
                }
                if (kind == Kind.DATE) {
                    problem = "應該是日期，卻是文字";
                } else if (kind == Kind.NUMBER) {
                    problem = "應該是數字，卻是文字";
                } else {
                    return text;
                }
            }
            case NUMBER -> {
                if (kind == Kind.TEXT) {
                    problem = "應該是文字，卻是數字";
                } else if (kind == Kind.DATE) {
                    LocalDateTime time = dateTime(cell);
                    if (time != null && time.toLocalTime().equals(LocalTime.MIDNIGHT)) {
                        return time.toLocalDate();
                    }
                    problem = time == null ? "不是有效的日期" : "日期帶有時間";
                } else {
                    return cell.value();
                }
            }
        }
        problems.add(at(sheet, cell) + problem);
        return null;
    }

    private LocalDateTime dateTime(SavedCell cell) {
        double serial = cell.number();
        return DateUtil.isValidExcelDate(serial) ? DateUtil.getLocalDateTime(serial, date1904) : null;
    }

    /** 「月份」欄的存檔結果。1899、1900 年是起始月份空白時算出來的，不能用。 */
    private YearMonth month(SavedCell cell) {
        LocalDateTime time = cell.state() == State.NUMBER ? dateTime(cell) : null;
        return time == null || time.getYear() <= 1900 ? null : YearMonth.from(time);
    }

    private void notImported(String sheet, int row, String reason) {
        warnings.add(new Warning("沒有匯入的列", sheet, "第 " + (row + 1) + " 列：" + reason));
    }

    private static String at(String sheet, SavedCell cell) {
        return sheet + "!" + cell.address() + "：";
    }
}
