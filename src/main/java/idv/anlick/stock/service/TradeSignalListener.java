package idv.anlick.stock.service;

import java.time.Instant;
import java.util.List;

/**
 * 收到實際送出的買賣訊號（由 {@code SignalLog#record} 轉交，不受 stock.report.enabled 影響）。
 * 被靜音而沒有送出的訊號不會進來。實作要能同時被不同排程的執行緒呼叫。
 */
public interface TradeSignalListener {

    /** @param sentAt 訊號送出的時間 */
    void onSignals(List<TradeSignal> signals, Instant sentAt);
}
