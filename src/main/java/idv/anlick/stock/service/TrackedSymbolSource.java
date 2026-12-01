package idv.anlick.stock.service;

import java.util.Set;

/**
 * 觀察清單以外、仍要每天更新 ATR 與財報日的代號（例如模擬交易的持倉）。
 */
public interface TrackedSymbolSource {

    /** @return 大寫代號 */
    Set<String> trackedSymbols();
}
