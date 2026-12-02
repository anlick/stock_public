package idv.anlick.stock.service.backtest;

import java.nio.file.Path;
import java.time.Duration;

/**
 * 回測參數（application-backtest.yml 的 stock.backtest.*，以及沿用的設定檔路徑、報表資料夾）。
 * 日期與金額保留原始文字，由 {@link BacktestService} 檢查格式，錯誤時寫出是哪個參數。
 *
 * @param validationStart 空白 = 不跑驗證期
 * @param validationEnd   空白 = 最後一個完整交易日
 * @param symbolsFile     空白 = 主程式觀察清單（由呼叫端決定 {@link SymbolScopes}，這裡只用來寫報表）
 * @param finnhubKey      有沒有 FINNHUB_API_KEY；沒有時不查財報
 */
public record BacktestParams(String initialCapital, String tuningStart, String tuningEnd,
                             String validationStart, String validationEnd, String symbolsFile,
                             Path cacheDir, int warmupCalendarDays, String benchmark,
                             Duration finnhubPause, Duration finnhubRetryDelay,
                             Path settingsFile, Path reportDir, boolean finnhubKey,
                             MarketSignals.Rules rules) {
}
