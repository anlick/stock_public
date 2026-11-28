package idv.anlick.stock.model;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 財報公布日。
 *
 * @param hour Finnhub 的時段代碼：bmo = 盤前、amc = 盤後、dmh = 盤中，空白 = 未公布
 */
public record EarningsEvent(String symbol, LocalDate date, String hour, BigDecimal epsEstimate) {

    public String hourLabel() {
        if (hour == null) {
            return "時段未定";
        }
        return switch (hour) {
            case "bmo" -> "盤前";
            case "amc" -> "盤後";
            case "dmh" -> "盤中";
            default -> "時段未定";
        };
    }
}
