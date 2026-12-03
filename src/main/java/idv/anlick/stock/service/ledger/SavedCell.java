package idv.anlick.stock.service.ledger;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFCell;

/**
 * 活頁簿一格存檔的內容（公式取上次存檔的結果，不重算）。
 *
 * @param value NUMBER 是 Double、TEXT 是 String、ERROR 是錯誤代碼（例如 #VALUE!），其他為 null
 */
record SavedCell(String address, boolean formula, State state, Object value) {

    enum State {
        BLANK, NUMBER, TEXT, BOOLEAN, ERROR,
        /** 公式沒有存檔結果。POI 的 getNumericCellValue() 這時會回 0，不會報錯，所以另外判斷。 */
        NO_RESULT
    }

    static SavedCell of(Cell cell, int row, int column) {
        String address = CellReference.convertNumToColString(column) + (row + 1);
        if (cell == null || cell.getCellType() == CellType.BLANK) {
            return new SavedCell(address, false, State.BLANK, null);
        }
        boolean formula = cell.getCellType() == CellType.FORMULA;
        CellType type = formula ? cell.getCachedFormulaResultType() : cell.getCellType();
        if (formula) {
            // 結果是空字串時 Calc 會寫空的 <v>；完全沒有 <v>，或數字型別卻是空的 <v>，才是沒有結果
            String raw = ((XSSFCell) cell).getCTCell().getV();
            if (raw == null || raw.isEmpty() && type != CellType.STRING) {
                return new SavedCell(address, true, State.NO_RESULT, null);
            }
        }
        return switch (type) {
            case NUMERIC -> new SavedCell(address, formula, State.NUMBER, cell.getNumericCellValue());
            case STRING -> new SavedCell(address, formula, State.TEXT, cell.getStringCellValue());
            case BOOLEAN -> new SavedCell(address, formula, State.BOOLEAN, null);
            case ERROR -> new SavedCell(address, formula, State.ERROR,
                    FormulaError.forInt(cell.getErrorCellValue()).getString());
            default -> new SavedCell(address, formula, State.BLANK, null);
        };
    }

    /** 空白、空字串或只有空白字元。 */
    boolean isEmpty() {
        return state == State.BLANK || state == State.TEXT && ((String) value).isBlank();
    }

    Double number() {
        return state == State.NUMBER ? (Double) value : null;
    }

    /** 報表顯示用的存檔值；空白為 null。 */
    Object display() {
        return switch (state) {
            case BLANK -> null;
            case NO_RESULT -> "（沒有存檔結果）";
            case BOOLEAN -> "（邏輯值）";
            case TEXT -> isEmpty() ? null : value;
            default -> value;
        };
    }
}
