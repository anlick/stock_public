package idv.anlick.stock.model;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 一根日 K 線（紐約時間的交易日）。volume 缺資料時為 0。 */
public record DailyBar(LocalDate date, BigDecimal high, BigDecimal low, BigDecimal close, long volume) {
}
