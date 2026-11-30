package idv.anlick.stock.model;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 盤前 / 盤後時段摘要的資料（和 Telegram 摘要訊息同一份），供輸出到 Excel。
 *
 * @param time 產生摘要的時間
 * @param rows 時段內所有標的，包含尚無成交的（lastPrice 為 null）
 */
public record SessionSummary(MarketSession session, LocalDate sessionDate, Instant time, List<Row> rows) {

    /**
     * @param changeRatio 相對基準收盤的漲跌比例；尚無成交時為 null
     * @param atrPercent  14 日 ATR%；沒有資料時為 null
     */
    public record Row(String symbol, BigDecimal lastPrice, BigDecimal referencePrice,
                      BigDecimal changeRatio, BigDecimal atrPercent, Instant lastTradeTime) {

        /** 漲跌幅是 ATR% 的幾倍（帶正負號）；缺資料時為 null。 */
        public BigDecimal atrMultiple() {
            if (changeRatio == null || atrPercent == null || atrPercent.signum() <= 0) {
                return null;
            }
            return changeRatio.divide(atrPercent, MathContext.DECIMAL64);
        }
    }
}
