package idv.anlick.stock.service.ledger;

import org.slf4j.Logger;

import java.nio.file.Path;

/**
 * 帳本資料庫的 log 不洗版：同一個原因連續失敗只記一次 WARN，恢復時記一次 INFO。
 * 訊息只有原因與檔案路徑，不印金額、股數、價格。
 */
public final class LedgerProblemLog {

    private static final String MISSING = "\u0000missing";

    private final Logger log;
    private final String subject;
    /** 目前的問題；null = 正常。 */
    private String problem;

    /** @param subject log 開頭的主詞，例如「Ledger price write」 */
    public LedgerProblemLog(Logger log, String subject) {
        this.log = log;
        this.subject = subject;
    }

    /** 失敗：和上一次的原因不同才記 WARN。 */
    public synchronized void failed(String reason) {
        if (!reason.equals(problem)) {
            log.warn("{} failed: {}", subject, reason);
            problem = reason;
        }
    }

    /** 資料庫不存在（還沒匯入，是正常狀態）：連續發生只記一次 INFO。 */
    public synchronized void missing(String reason) {
        if (!MISSING.equals(problem)) {
            log.info("{} skipped: {}", subject, reason);
            problem = MISSING;
        }
    }

    /** 成功：之前失敗或不存在時記一次 INFO。 */
    public synchronized void succeeded(Path file) {
        if (problem != null) {
            log.info("{} resumed: {}", subject, file);
            problem = null;
        }
    }
}
