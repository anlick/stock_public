package idv.anlick.stock.service;

import idv.anlick.stock.model.StockPrice;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

public interface StockPriceProvider {

    Optional<StockPrice> get(String symbol);

    default Optional<BigDecimal> getCurrentPrice(String symbol) {
        return get(symbol).map(StockPrice::currentPrice);
    }

    Map<String, StockPrice> snapshot();
}
