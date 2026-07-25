package idv.anlick.stock.task;

import idv.anlick.stock.api.FinnhubApi;
import idv.anlick.stock.model.StockPrice;
import idv.anlick.stock.service.StockPriceCacheService;
import idv.anlick.stock.service.StockSymbolFileLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Set;

@Component
public class StockPriceRefreshScheduler {

    private static final Logger log = LoggerFactory.getLogger(StockPriceRefreshScheduler.class);

    private final StockSymbolFileLoader symbolFileLoader;
    private final FinnhubApi finnhubApi;
    private final StockPriceCacheService stockPriceCache;

    public StockPriceRefreshScheduler(
            StockSymbolFileLoader symbolFileLoader,
            FinnhubApi finnhubApi,
            StockPriceCacheService stockPriceCache) {
        this.symbolFileLoader = symbolFileLoader;
        this.finnhubApi = finnhubApi;
        this.stockPriceCache = stockPriceCache;
    }

    @Scheduled(
            fixedDelayString = "${stock.price.refresh-delay-ms:120000}",
            initialDelayString = "${stock.price.initial-delay-ms:0}")
    public void refreshPrices() {
        Set<String> symbols;
        try {
            symbols = symbolFileLoader.load();
        } catch (IOException e) {
            log.error("Cannot read stock symbols from {}: {}",
                    symbolFileLoader.getSymbolsFile(), e.getMessage());
            return;
        }

        if (symbols.isEmpty()) {
            log.warn("No stock symbols found in {}; existing cache is preserved",
                    symbolFileLoader.getSymbolsFile());
            return;
        }

        stockPriceCache.retainOnly(symbols);

        int refreshedCount = 0;
        for (String symbol : symbols) {
            var quote = finnhubApi.getQuote(symbol);
            if (quote.isEmpty()
                    || quote.get().currentPrice().compareTo(BigDecimal.ZERO) <= 0) {
                log.warn("No valid current price returned for {}; keeping the previous value", symbol);
                continue;
            }

            stockPriceCache.put(new StockPrice(
                    symbol, quote.get().currentPrice(), Instant.now()));
            refreshedCount++;
        }

        log.info("Stock price refresh completed: {}/{} symbols updated",
                refreshedCount, symbols.size());
    }
}
