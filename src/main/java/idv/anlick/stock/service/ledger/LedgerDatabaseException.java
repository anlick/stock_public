package idv.anlick.stock.service.ledger;

/**
 * 主程式讀寫 SQLite 帳本失敗。訊息給人看（網頁會直接顯示），只寫原因與檔案路徑，不寫帳本內容。
 */
public class LedgerDatabaseException extends Exception {

    private final boolean missing;

    LedgerDatabaseException(String message, boolean missing) {
        super(message);
        this.missing = missing;
    }

    /** 資料庫還不存在（還沒匯入），是正常狀態。 */
    public boolean isMissing() {
        return missing;
    }
}
