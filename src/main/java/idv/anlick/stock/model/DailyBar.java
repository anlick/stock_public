package idv.anlick.stock.model;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 一根日 K 線（紐約時間的交易日）。volume 缺資料時為 0。
 *
 * @param open 開盤價；舊的建構子（只有高低收）建立的為 null
 */
public record DailyBar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close,
                       long volume) {

    /** 沒有開盤價的日 K（open 為 null）。 */
    public DailyBar(LocalDate date, BigDecimal high, BigDecimal low, BigDecimal close, long volume) {
        this(date, null, high, low, close, volume);
    }
}
