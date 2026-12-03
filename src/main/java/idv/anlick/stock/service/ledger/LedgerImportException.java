package idv.anlick.stock.service.ledger;

import java.util.List;

/**
 * 帳本不能匯入：結束碼 1，不建立資料庫。訊息給使用者看，只寫工作表、儲存格與路徑，不寫儲存格內容。
 */
public class LedgerImportException extends Exception {

    private final List<String> problems;

    public LedgerImportException(String problem) {
        this(List.of(problem));
    }

    public LedgerImportException(List<String> problems) {
        super(String.join(System.lineSeparator(), problems));
        this.problems = List.copyOf(problems);
    }

    public List<String> problems() {
        return problems;
    }
}
