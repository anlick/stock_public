package idv.anlick.stock.service.ledger;

import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.util.AreaReference;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

/**
 * 規格的「共同範例帳本」（全部是虛構資料），版面依公開範本。
 * 公式格的存檔結果都是手寫的數字，不用 POI 的 FormulaEvaluator（它對這本帳本會算錯）。
 */
public final class LedgerFixtures {

    public static final String TX = "Transactions";
    public static final String HOLDINGS = "Holdings";
    public static final String DASHBOARD = "Dashboard";
    public static final String CASH_FLOW = "Cash Flow";
    public static final String PERFORMANCE = "Performance";
    public static final String SETTINGS = "Settings";
    public static final String DAILY = "Daily Assets";

    private static final double AVG = 10.677333333;

    /** 日期、類型、Ticker、股數、成交價、金額、手續費、稅額 → 股數變動、交易前股數、交易前均價、交易後均價、交易後股數、已實現損益、現金流。 */
    private static final Object[][] TRANSACTIONS = {
            {"2026-01-02", "DEPOSIT", null, null, null, 10000, null, null, 0, 0, 0, null, 0, 0, 10000},
            {"2026-01-05", "BUY", "AAA", 100, 10, null, 1, null, 100, 0, 0, 10.01, 100, 0, -1001},
            {"2026-01-12", "BUY", "AAA", 50, 12, null, 0.6, null, 50, 100, 10.01, AVG, 150, 0, -600.6},
            {"2026-01-20", "SELL", "AAA", 60, 13, null, 0.78, 0.02, -60, 150, AVG, AVG, 90, 138.56, 779.2},
            {"2026-02-03", "DIVIDEND", "AAA", null, null, 9, null, 2.7, 0, 90, AVG, AVG, 90, 0, 6.3},
            {"2026-02-10", "BUY", "BBB", 10.5, 20, null, 0.21, null, 10.5, 0, 0, 20.02, 10.5, 0, -210.21},
            {"2026-02-17", "WITHDRAW", null, null, null, 500, null, null, 0, null, null, null, null, 0, -500},
            {"2026-02-20", "FEE", null, null, null, 5, null, null, 0, null, null, null, null, 0, -5},
            {"2026-02-23", "TAX", null, null, null, -3, null, null, 0, null, null, null, null, 0, -3},
            {"2026-02-25", "INTEREST", null, null, null, 1.5, null, null, 0, null, null, null, null, 0, 1.5},
            {"2026-03-02", "BUY", "CCC", 10, 5, null, 0.05, null, 10, 0, 0, 5.005, 10, 0, -50.05},
            {"2026-03-03", "SELL", "CCC", 10, 6, null, 0.06, null, -10, 10, 5.005, 0, 0, 9.89, 59.94},
            {"2026-03-05", "SELL", "BBB", 10.5, 22, null, 0.231, null, -10.5, 10.5, 20.02, 0, 0, 20.559, 230.769}};

    private LedgerFixtures() {
    }

    /** 全部正確的共同範例帳本（沒有每日總資產）。 */
    public static XSSFWorkbook common() {
        XSSFWorkbook workbook = new XSSFWorkbook();
        dashboard(workbook);
        holdings(workbook);
        transactions(workbook);
        cashFlow(workbook);
        performance(workbook);
        settings(workbook);
        workbook.createSheet("LivePrices").createRow(0).createCell(0).setCellValue("Ticker");
        Sheet daily = workbook.createSheet(DAILY);
        headers(daily, 5, "日期", "收盤總資產 (USD)", "收盤總資產 (TWD)", "較前一日增減 (USD)", "較前一日增減 (%)", "備註");
        for (int r = 7; r <= 30; r++) {
            saved(workbook, DAILY, "D" + r, "");
            saved(workbook, DAILY, "E" + r, "");
        }
        return workbook;
    }

    /** 只有表頭、一般設定與股票清單，沒有交易；測試自己填交易時用。 */
    public static XSSFWorkbook withoutTransactions() {
        XSSFWorkbook workbook = common();
        for (int r = 6; r <= 18; r++) {
            clearRow(workbook, TX, r);
        }
        return workbook;
    }

    private static void dashboard(XSSFWorkbook workbook) {
        Sheet sheet = workbook.createSheet(DASHBOARD);
        put(sheet, "A1", "投資帳本");
        Object[][] items = {{"A4", "持倉市值 (USD)", 1170}, {"D4", "現金餘額 (USD)", 8707.849},
                {"G4", "總資產 (USD)", 9877.849}, {"J4", "累計淨投入", 9500}, {"M4", "總損益", 377.849},
                {"A8", "未實現損益", 209.04}, {"D8", "已實現損益", 159.119}, {"G8", "股息淨額", 6.3},
                {"J8", "總報酬率", 0.039773579}, {"M8", "總資產 (TWD)", 316091.168}};
        for (Object[] item : items) {
            CellReference label = new CellReference((String) item[0]);
            put(sheet, (String) item[0], item[1]);
            saved(workbook, DASHBOARD, new CellReference(label.getRow() + 1, label.getCol()).formatAsString(),
                    item[2]);
        }
        saved(workbook, DASHBOARD, "N3", 46000);
    }

    private static void holdings(XSSFWorkbook workbook) {
        Sheet sheet = workbook.createSheet(HOLDINGS);
        headers(sheet, 5, "Ticker", "Exchange", "名稱/分類", "持有股數", "平均成本 (USD)", "現價 (USD)", "成本基礎 (USD)",
                "市值 (USD)", "未實現損益", "實質未實現損益", "未實現報酬", "已實現損益", "股息淨額", "總損益", "配置比例",
                "目標配置", "配置差異", "策略", "台幣市值", "備註");
        holding(workbook, 6, "AAA", 90, AVG, 13, 960.96, 1170, 209.04, 207.87, 0.217532468, 138.56, 6.3, 353.9, 1,
                0.6, 0.4, 37440);
        holding(workbook, 7, "BBB", 0, 0, 21, 0, 0, 0, 0, 0, 20.559, 0, 20.559, 0, 0.4, -0.4, 0);
        for (int r = 8; r <= 12; r++) {
            emptyHolding(workbook, r);
        }
    }

    /** 沒有對應股票的列：預先填好公式，結果是空字串或 0（和範本相同）。 */
    public static void emptyHolding(XSSFWorkbook workbook, int row) {
        for (char column = 'A'; column <= 'T'; column++) {
            saved(workbook, HOLDINGS, column + "" + row, column == 'K' || column == 'O' ? 0 : "");
        }
        error(workbook, HOLDINGS, "Q" + row, FormulaError.VALUE);
    }

    /** 持有股數、均價、現價、成本基礎、市值、未實現、實質未實現、報酬、已實現、股息、總損益、配置、目標、差異、台幣市值。 */
    public static void holding(XSSFWorkbook workbook, int row, String ticker, Object... values) {
        saved(workbook, HOLDINGS, "A" + row, ticker);
        saved(workbook, HOLDINGS, "B" + row, "X");
        String columns = "DEFGHIJKLMNOPQS";
        for (int i = 0; i < columns.length(); i++) {
            saved(workbook, HOLDINGS, columns.charAt(i) + "" + row, values[i]);
        }
    }

    private static void transactions(XSSFWorkbook workbook) {
        Sheet sheet = workbook.createSheet(TX);
        headers(sheet, 5, "日期", "帳戶", "類型", "Ticker", "Exchange", "股數", "成交價 (USD)", "其他金額/股息 (USD)",
                "手續費 (USD)", "稅額 (USD)", "成交匯率 TWD/USD", "備註", "Order ID", "股數變動", "交易前股數", "交易前均價",
                "交易後均價", "已實現損益 (USD)", "現金流 (USD)", "交易後股數", "檢查");
        for (int i = 0; i < TRANSACTIONS.length; i++) {
            Object[] t = TRANSACTIONS[i];
            transaction(workbook, 6 + i, (String) t[0], (String) t[1], (String) t[2], t[3], t[4], t[5], t[6], t[7]);
            results(workbook, 6 + i, t[8], t[9], t[10], t[11], t[12], t[13], t[14], null);
        }
        for (int r = 19; r <= 30; r++) {
            emptyTransaction(workbook, r);
        }
    }

    /** 預先填好公式的空白列（和範本相同）。 */
    public static void emptyTransaction(XSSFWorkbook workbook, int row) {
        saved(workbook, TX, "I" + row, 0);
        results(workbook, row, 0, null, null, null, null, 0, 0, null);
    }

    public static void transaction(XSSFWorkbook workbook, int row, String date, String type, String ticker,
                                   Object shares, Object price, Object amount, Object fee, Object tax) {
        input(workbook, TX, "A" + row, date == null ? null : LocalDate.parse(date));
        input(workbook, TX, "C" + row, type);
        input(workbook, TX, "D" + row, ticker);
        input(workbook, TX, "F" + row, shares);
        input(workbook, TX, "G" + row, price);
        input(workbook, TX, "H" + row, amount);
        input(workbook, TX, "I" + row, fee);
        input(workbook, TX, "J" + row, tax);
    }

    /** 計算欄的存檔結果；null 是空字串。 */
    public static void results(XSSFWorkbook workbook, int row, Object change, Object before, Object averageBefore,
                               Object averageAfter, Object after, Object realized, Object cashFlow, Object check) {
        Object[] values = {change, before, averageBefore, averageAfter, realized, cashFlow, after, check};
        for (int i = 0; i < values.length; i++) {
            saved(workbook, TX, "NOPQRSTU".charAt(i) + "" + row, values[i] == null ? "" : values[i]);
        }
    }

    private static void cashFlow(XSSFWorkbook workbook) {
        headers(workbook.createSheet(CASH_FLOW), 5, "月份", "入金", "出金", "買入支出", "賣出收入", "股息淨額", "費用與稅",
                "淨現金流", "累計淨投入");
        Object[][] months = {{10000, 0, 1601.6, 779.2, 0, 0, 9177.6, 10000}, {0, 500, 210.21, 0, 6.3, 8, -710.41, 9500},
                {0, 0, 50.05, 290.709, 0, 0, 240.659, 9500}};
        for (int i = 0; i < 24; i++) {
            month(workbook, CASH_FLOW, i);
            for (int c = 0; c < 8; c++) {
                saved(workbook, CASH_FLOW, "BCDEFGHI".charAt(c) + "" + (6 + i),
                        i < 3 ? months[i][c] : c == 7 ? 9500 : 0);
            }
        }
    }

    private static void performance(XSSFWorkbook workbook) {
        headers(workbook.createSheet(PERFORMANCE), 5, "月份", "期末總資產 (USD)", "當月入金", "當月出金", "淨投入",
                "投資損益", "月報酬率", "累計淨投入");
        Object[][] months = {{10000, 200, 0.02}, {-500, 100, 0.010309278}, {0, "", 0}};
        for (int i = 0; i < 24; i++) {
            month(workbook, PERFORMANCE, i);
            saved(workbook, PERFORMANCE, "C" + (6 + i), 0);
            for (int c = 0; c < 3; c++) {
                saved(workbook, PERFORMANCE, "EFG".charAt(c) + "" + (6 + i), months[Math.min(i, 2)][c]);
            }
        }
        input(workbook, PERFORMANCE, "B6", 10200);
        input(workbook, PERFORMANCE, "B7", 9800);
    }

    private static void month(XSSFWorkbook workbook, String sheet, int index) {
        saved(workbook, sheet, "A" + (6 + index), YearMonth.of(2026, 1).plusMonths(index).atDay(1));
    }

    private static void settings(XSSFWorkbook workbook) {
        Sheet sheet = workbook.createSheet(SETTINGS);
        put(sheet, "A4", "一般設定");
        put(sheet, "F4", "有效匯率");
        headers(sheet, 5, "設定項目", "值", "說明", "資料來源");
        saved(workbook, SETTINGS, "F5", 32);
        Object[][] items = {{"基準幣別", "USD"}, {"換算幣別", "TWD"}, {"USD/TWD 目前匯率", 31}, {"USD/TWD 手動匯率", 32},
                {"績效起始月份", LocalDate.of(2026, 1, 1)}, {"手續費率（單邊）", 0.001}};
        for (int i = 0; i < items.length; i++) {
            put(sheet, "A" + (6 + i), items[i][0]);
            input(workbook, SETTINGS, "B" + (6 + i), items[i][1]);
        }
        put(sheet, "A12", "股票清單（最多 50 檔）");
        headers(sheet, 13, "Ticker", "Exchange", "Google Ticker", "名稱/分類", "策略", "目標配置", "手動價格", "即時價格",
                "有效價格", "備註");
        for (int r = 14; r <= 63; r++) {
            saved(workbook, SETTINGS, "C" + r, "");
            saved(workbook, SETTINGS, "H" + r, "");
            saved(workbook, SETTINGS, "I" + r, "");
        }
        stock(workbook, 14, "AAA", 0.6, null, 13);
        stock(workbook, 15, "BBB", 0.4, 21, 20);
        put(sheet, "A66", "資料來源與限制");
        put(sheet, "B67", "表格下方的說明文字不是股票");
        workbook.getSheet(SETTINGS).createTable(new AreaReference("A13:J63", SpreadsheetVersion.EXCEL2007));
    }

    public static void stock(XSSFWorkbook workbook, int row, String ticker, Object target, Object manual,
                             Object live) {
        input(workbook, SETTINGS, "A" + row, ticker);
        input(workbook, SETTINGS, "F" + row, target);
        input(workbook, SETTINGS, "G" + row, manual);
        saved(workbook, SETTINGS, "H" + row, live == null ? "" : live);
        saved(workbook, SETTINGS, "I" + row, manual != null ? manual : live == null ? "" : live);
    }

    /** AC-8 的每日總資產：三筆，備註是空白、數字 −500、文字「加碼」；存檔結果預設是正確值。 */
    public static void addDailyAssets(XSSFWorkbook workbook) {
        daily(workbook, 6, "2026-02-13", 10000, null, null);
        daily(workbook, 7, "2026-02-17", 9550, -500, 50);
        daily(workbook, 8, "2026-02-18", 9600, "加碼", 50);
    }

    public static void daily(XSSFWorkbook workbook, int row, String date, Object total, Object note, Object change) {
        input(workbook, DAILY, "A" + row, date == null ? null : LocalDate.parse(date));
        input(workbook, DAILY, "B" + row, total);
        input(workbook, DAILY, "F" + row, note);
        saved(workbook, DAILY, "D" + row, change == null ? "" : change);
    }

    // ---- 儲存格 ----

    public static Cell cell(XSSFWorkbook workbook, String sheet, String address) {
        return cell(workbook.getSheet(sheet), address);
    }

    private static Cell cell(Sheet sheet, String address) {
        CellReference reference = new CellReference(address);
        Row row = sheet.getRow(reference.getRow());
        if (row == null) {
            row = sheet.createRow(reference.getRow());
        }
        return row.getCell(reference.getCol(), Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
    }

    /** 手動輸入的格子（沒有公式）；null 是空白。 */
    public static void input(XSSFWorkbook workbook, String sheet, String address, Object value) {
        Cell cell = cell(workbook, sheet, address);
        cell.removeFormula();
        put(workbook.getSheet(sheet), address, value);
    }

    /** 公式格與它的存檔結果。 */
    public static void saved(XSSFWorkbook workbook, String sheet, String address, Object value) {
        cell(workbook, sheet, address).setCellFormula("1+1");
        put(workbook.getSheet(sheet), address, value);
    }

    /** 公式格，存檔結果是錯誤值。 */
    public static void error(XSSFWorkbook workbook, String sheet, String address, FormulaError error) {
        Cell cell = cell(workbook, sheet, address);
        cell.setCellFormula("1+1");
        cell.setCellErrorValue(error.getCode());
    }

    /** 公式格，沒有存檔結果。 */
    public static void noResult(XSSFWorkbook workbook, String sheet, String address) {
        Cell cell = cell(workbook, sheet, address);
        cell.removeFormula();
        cell.setBlank();
        cell.setCellFormula("1+1");
    }

    private static void put(Sheet sheet, String address, Object value) {
        Cell cell = cell(sheet, address);
        if (value == null) {
            cell.setBlank();
        } else if (value instanceof Number number) {
            cell.setCellValue(number.doubleValue());
        } else if (value instanceof LocalDate date) {
            cell.setCellValue(date);
        } else {
            cell.setCellValue(value.toString());
        }
    }

    private static void headers(Sheet sheet, int row, String... headers) {
        for (int c = 0; c < headers.length; c++) {
            put(sheet, new CellReference(row - 1, c).formatAsString(), headers[c]);
        }
    }

    public static void clearRow(XSSFWorkbook workbook, String sheet, int row) {
        Row existing = workbook.getSheet(sheet).getRow(row - 1);
        if (existing != null) {
            workbook.getSheet(sheet).removeRow(existing);
        }
    }

    public static Path save(XSSFWorkbook workbook, Path file) throws IOException {
        try (workbook; OutputStream output = Files.newOutputStream(file)) {
            workbook.write(output);
        }
        return file;
    }

    /** 把工作表某一欄起的多格設成同一種錯誤值。 */
    public static void errors(XSSFWorkbook workbook, String sheet, FormulaError error, List<String> addresses) {
        addresses.forEach(address -> error(workbook, sheet, address, error));
    }
}
