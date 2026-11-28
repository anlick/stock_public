package idv.anlick.stock.model;

import java.math.BigDecimal;

/**
 * portfolio.xlsx 中某檔股票的買入 / 賣出價設定。
 *
 * @param percentage 超過買入 / 賣出價多少比例才告警（0.005 = 0.5%）
 * @param buyPrice   買入價；未設定為 null
 * @param sellPrice  賣出價；未設定為 null
 */
public record PriceTarget(
        String symbol,
        BigDecimal percentage,
        BigDecimal buyPrice,
        BigDecimal sellPrice) {

    public boolean hasBuyPrice() {
        return buyPrice != null && buyPrice.compareTo(BigDecimal.ZERO) > 0;
    }

    public boolean hasSellPrice() {
        return sellPrice != null && sellPrice.compareTo(BigDecimal.ZERO) > 0;
    }
}
