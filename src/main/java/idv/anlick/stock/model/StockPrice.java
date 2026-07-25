package idv.anlick.stock.model;

import java.math.BigDecimal;
import java.time.Instant;

public record StockPrice(String symbol, BigDecimal currentPrice, Instant fetchedAt) {
}
