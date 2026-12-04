package idv.anlick.stock.service.ledger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 網頁記帳的請求不能存（資料庫完全不變）：400 格式或內容不對、409 同時修改、超賣沒有確認、還有持股的股票被移出清單。
 * 訊息給人看，可以含使用者輸入的值（只會出現在本機瀏覽器），不寫進 log。
 */
public class LedgerEditException extends Exception {

    private final int status;
    private final Map<String, Object> details;

    private LedgerEditException(int status, String message, Map<String, Object> details) {
        super(message);
        this.status = status;
        this.details = details;
    }

    static LedgerEditException invalid(String message) {
        return new LedgerEditException(400, message, Map.of());
    }

    /** 請求的 revision 不是資料庫目前的值。 */
    static LedgerEditException conflict(String message) {
        return new LedgerEditException(409, message, Map.of("conflict", true));
    }

    /** @param rows 寫入後這些 Ticker 全部的超賣列（seq、date、ticker） */
    static LedgerEditException oversold(String message, List<Map<String, Object>> rows) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("oversold", rows);
        return new LedgerEditException(409, message, details);
    }

    /** 規則不允許，例如還有持股的股票被刪除或改代號。 */
    static LedgerEditException refused(String message) {
        return new LedgerEditException(409, message, Map.of());
    }

    /** HTTP 狀態碼：400 或 409。 */
    public int status() {
        return status;
    }

    /** 回應 JSON 除了 error 以外的欄位，例如 {@code "conflict": true}、{@code "oversold": [...]}。 */
    public Map<String, Object> details() {
        return details;
    }
}
