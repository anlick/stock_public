package idv.anlick.stock.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;

/**
 * 某檔股票在目前交易時段的報價。
 *
 * @param referencePrice 比較基準：盤前 / 盤後都是「最近一次正常交易時段收盤價」，
 *                       盤中則是前一日收盤價
 * @param lastPrice      本時段最後一筆成交價；本時段尚無成交時為 null
 * @param lastTradeTime  lastPrice 的成交時間；無成交時為 null
 */
public record ExtendedHoursQuote(
        String symbol,
        MarketSession session,
        Instant sessionStart,
        Instant sessionEnd,
        BigDecimal referencePrice,
        BigDecimal lastPrice,
        Instant lastTradeTime) {

    public static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    /** 相對 referencePrice 的漲跌比例（0.05 = +5%）；本時段無成交時為 empty。 */
    public Optional<BigDecimal> changeRatio() {
        if (lastPrice == null || referencePrice == null
                || referencePrice.compareTo(BigDecimal.ZERO) <= 0) {
            return Optional.empty();
        }
        return Optional.of(lastPrice.subtract(referencePrice)
                .divide(referencePrice, 6, RoundingMode.HALF_UP));
    }

    /** 以紐約時間計的交易日，用來區分「哪一天的盤前 / 盤後」。 */
    public LocalDate sessionDate() {
        return sessionStart == null ? null : sessionStart.atZone(NEW_YORK).toLocalDate();
    }
}
