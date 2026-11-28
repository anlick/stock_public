package idv.anlick.stock.model;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 依日 K 線計算的波動度。
 *
 * @param atr        14 日平均真實波幅（價格）
 * @param atrPercent atr / lastClose（0.03 = 3%）
 * @param high10     近 10 個交易日最高價
 * @param low10      近 10 個交易日最低價
 * @param asOf       用到的最後一根日 K 的日期
 */
public record VolatilityStats(
        String symbol,
        BigDecimal atr,
        BigDecimal atrPercent,
        BigDecimal lastClose,
        BigDecimal high10,
        BigDecimal low10,
        LocalDate asOf) {
}
