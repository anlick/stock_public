package idv.anlick.stock.api;

import java.math.BigDecimal;

public record FinnhubQuote(BigDecimal currentPrice, long providerTimestamp) {
}
