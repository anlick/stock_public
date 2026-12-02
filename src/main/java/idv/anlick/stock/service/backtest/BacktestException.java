package idv.anlick.stock.service.backtest;

/** 回測不能執行（參數錯、設定檔有誤、抓不到任何日 K）：結束碼 1，不產生報表。訊息給使用者看。 */
public class BacktestException extends Exception {

    public BacktestException(String message) {
        super(message);
    }
}
