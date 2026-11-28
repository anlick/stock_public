package idv.anlick.stock.model;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 依日 K 線計算的波動度與流動性。
 *
 * @param atr                14 日平均真實波幅（價格）
 * @param atrPercent         atr / lastClose（0.03 = 3%）
 * @param atrPercentile      目前 ATR% 在近一年每日 ATR% 中的百分位（0～1）；資料不足一年約 3 個月時為 null
 * @param rangeHigh          近 20 個交易日最高價
 * @param rangeLow           近 20 個交易日最低價
 * @param avgDollarVolume20  近 20 個交易日平均成交金額（收盤價 × 成交量）；無成交量資料時為 null
 * @param asOf               用到的最後一根日 K 的日期
 */
public record VolatilityStats(
        String symbol,
        BigDecimal atr,
        BigDecimal atrPercent,
        BigDecimal atrPercentile,
        BigDecimal lastClose,
        BigDecimal rangeHigh,
        BigDecimal rangeLow,
        BigDecimal avgDollarVolume20,
        LocalDate asOf) {
}
