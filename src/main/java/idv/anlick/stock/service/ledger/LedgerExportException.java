package idv.anlick.stock.service.ledger;

import java.util.List;

/**
 * 不能匯出 xlsx（規格階段 3 第 5 節）：409 是底稿不能用，503 是底稿或報表資料夾讀寫不到。
 * 訊息給人看（可以含儲存格位址與路徑）；log 只記類別與位置，不記儲存格內容。
 */
public class LedgerExportException extends Exception {

    private final int status;
    private final String category;
    private final List<String> locations;

    LedgerExportException(int status, String category, String message, List<String> locations) {
        super(message);
        this.status = status;
        this.category = category;
        this.locations = List.copyOf(locations);
    }

    /** 409：底稿不能用。 */
    static LedgerExportException conflict(String category, String message, List<String> locations) {
        return new LedgerExportException(409, category, message, locations);
    }

    /** 503：底稿或報表資料夾讀寫不到。 */
    static LedgerExportException unavailable(String category, String message) {
        return new LedgerExportException(503, category, message, List.of());
    }

    public int status() {
        return status;
    }

    /** 原因類別（log 用）。 */
    public String category() {
        return category;
    }

    /** 儲存格位址或列號（log 用，不含內容）。 */
    public List<String> locations() {
        return locations;
    }
}
