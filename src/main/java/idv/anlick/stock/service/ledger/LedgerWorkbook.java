package idv.anlick.stock.service.ledger;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFTable;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 解析後的活頁簿：輸入資料（含每一格的位置），以及核對要用的存檔結果。
 *
 * @param source     存檔結果要從這裡讀，核對完才能關（關閉後文字儲存格可能讀不到）
 * @param livePrices 代號（大寫、去空白）→「即時價格」的存檔結果；只給核對用，不存進資料庫
 */
record LedgerWorkbook(XSSFWorkbook source, Map<LedgerTable, List<InputRow>> inputs, Map<String, SheetView> sheets,
                      Map<String, Double> livePrices, List<Warning> warnings) implements Closeable {

    static final String TRANSACTIONS = "Transactions";
    static final String HOLDINGS = "Holdings";
    static final String DASHBOARD = "Dashboard";
    static final String CASH_FLOW = "Cash Flow";
    static final String PERFORMANCE = "Performance";
    static final String SETTINGS = "Settings";
    static final String DAILY_ASSETS = "Daily Assets";
    static final List<String> SHEETS = List.of(TRANSACTIONS, HOLDINGS, DASHBOARD, CASH_FLOW, PERFORMANCE, SETTINGS,
            DAILY_ASSETS);

    static final String TICKER = "Ticker";
    static final String MONTH = "月份";
    static final String LIVE_PRICE = "即時價格";
    static final String EFFECTIVE_RATE = "有效匯率";
    static final String DAILY_CHANGE = "較前一日增減 (USD)";

    static final List<String> TRANSACTION_RESULTS = List.of("股數變動", "交易前股數", "交易前均價", "交易後均價",
            "已實現損益 (USD)", "現金流 (USD)", "交易後股數", "檢查");
    static final List<String> HOLDING_RESULTS = List.of("持有股數", "平均成本 (USD)", "現價 (USD)", "成本基礎 (USD)",
            "市值 (USD)", "未實現損益", "實質未實現損益", "未實現報酬", "已實現損益", "股息淨額", "總損益", "配置比例",
            "配置差異", "台幣市值");
    static final List<String> CASH_FLOW_RESULTS = List.of("入金", "出金", "買入支出", "賣出收入", "股息淨額", "費用與稅",
            "淨現金流", "累計淨投入");
    static final List<String> PERFORMANCE_RESULTS = List.of("淨投入", "投資損益", "月報酬率");
    static final List<String> DASHBOARD_LABELS = List.of("持倉市值 (USD)", "現金餘額 (USD)", "總資產 (USD)", "累計淨投入",
            "總損益", "總報酬率", "未實現損益", "已實現損益", "股息淨額", "總資產 (TWD)");

    @Override
    public void close() throws IOException {
        source.close();
    }

    /** 輸入資料，給資料庫寫入用。 */
    Map<LedgerTable, List<List<Object>>> rows() {
        Map<LedgerTable, List<List<Object>>> rows = new EnumMap<>(LedgerTable.class);
        inputs.forEach((table, list) -> rows.put(table, list.stream().map(InputRow::values).toList()));
        return rows;
    }

    /** 報表「警告」工作表的一列。 */
    record Warning(String category, String sheet, String message) {
    }

    /**
     * 匯入的一列。
     *
     * @param addresses 每一格的儲存格位址，和 values 同順序
     */
    record InputRow(int row, List<Object> values, List<String> addresses) {
    }

    /** 一張工作表的表頭位置與存檔內容（列號、欄號都從 0 開始）。 */
    static final class SheetView {

        private final XSSFSheet sheet;
        /** Dashboard 沒有表頭列，是 -1。 */
        private final int headerRow;
        private final Map<String, Integer> columns;
        private final Map<String, int[]> labels = new HashMap<>();

        SheetView(XSSFSheet sheet, int headerRow, Map<String, Integer> columns) {
            this.sheet = sheet;
            this.headerRow = headerRow;
            this.columns = columns;
        }

        String sheetName() {
            return sheet.getSheetName();
        }

        int headerRow() {
            return headerRow;
        }

        /** 表頭 → 欄號，依欄的順序。 */
        Map<String, Integer> columns() {
            return columns;
        }

        /** 標籤（Dashboard 各項、Settings 的有效匯率）→ 值的位置。 */
        Map<String, int[]> labels() {
            return labels;
        }

        SavedCell cell(int row, String header) {
            return cell(row, columns.get(header));
        }

        SavedCell cell(int row, int column) {
            Row cells = sheet.getRow(row);
            return SavedCell.of(cells == null ? null : cells.getCell(column), row, column);
        }

        SavedCell label(String label) {
            int[] position = labels.get(label);
            return cell(position[0], position[1]);
        }

        int lastRow() {
            return sheet.getLastRowNum();
        }

        /** 表格（Calc 的表格範圍）從表頭列開始時，以表格最後一列為界；沒有表格時是 fallback。 */
        int lastTableRow(int fallback) {
            for (XSSFTable table : sheet.getTables()) {
                if (table.getStartCellReference() != null && table.getEndCellReference() != null
                        && table.getStartCellReference().getRow() == headerRow) {
                    return table.getEndCellReference().getRow();
                }
            }
            return fallback;
        }

        /** 整張工作表所有公式格的位置（列、欄）。 */
        List<int[]> formulas() {
            List<int[]> positions = new ArrayList<>();
            for (Row row : sheet) {
                for (Cell cell : row) {
                    if (cell.getCellType() == CellType.FORMULA) {
                        positions.add(new int[]{cell.getRowIndex(), cell.getColumnIndex()});
                    }
                }
            }
            return positions;
        }

        static Map<String, Integer> headers(Row row) {
            Map<String, Integer> headers = new LinkedHashMap<>();
            for (Cell cell : row) {
                SavedCell saved = SavedCell.of(cell, row.getRowNum(), cell.getColumnIndex());
                if (saved.state() == SavedCell.State.TEXT && !saved.isEmpty()) {
                    headers.putIfAbsent(((String) saved.value()).strip(), cell.getColumnIndex());
                }
            }
            return headers;
        }
    }
}
