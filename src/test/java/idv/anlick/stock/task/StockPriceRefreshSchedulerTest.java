package idv.anlick.stock.task;

import com.github.benmanes.caffeine.cache.Caffeine;
import idv.anlick.stock.api.FinnhubApi;
import idv.anlick.stock.api.FinnhubQuote;
import idv.anlick.stock.model.StockPrice;
import idv.anlick.stock.service.StockPriceCacheService;
import idv.anlick.stock.service.StockSymbolFileLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StockPriceRefreshSchedulerTest {

    @TempDir
    Path tempDir;

    @Test
    void updatesSuccessfulQuotesAndKeepsLastValueOnFailure() throws Exception {
        Path symbolsFile = tempDir.resolve("stock-symbols.txt");
        Files.writeString(symbolsFile, "SMCI\nGLW\n", StandardCharsets.UTF_8);
        StockSymbolFileLoader loader = new StockSymbolFileLoader(symbolsFile.toString());
        StockPriceCacheService cache = new StockPriceCacheService(
                Caffeine.newBuilder().maximumSize(10).build());
        cache.put(new StockPrice("GLW", new BigDecimal("45.00"), Instant.now()));

        FinnhubApi finnhubApi = mock(FinnhubApi.class);
        when(finnhubApi.getQuote("SMCI"))
                .thenReturn(Optional.of(new FinnhubQuote(new BigDecimal("50.25"), 0L)));
        when(finnhubApi.getQuote("GLW")).thenReturn(Optional.empty());

        StockPriceRefreshScheduler scheduler =
                new StockPriceRefreshScheduler(loader, finnhubApi, cache);
        scheduler.refreshPrices();

        assertEquals(new BigDecimal("50.25"),
                cache.get("SMCI").orElseThrow().currentPrice());
        assertEquals(new BigDecimal("45.00"),
                cache.get("GLW").orElseThrow().currentPrice());
    }

    @Test
    void preservesExistingCacheWhenSymbolFileIsEmpty() throws Exception {
        Path symbolsFile = tempDir.resolve("empty-symbols.txt");
        Files.writeString(symbolsFile, "# temporarily empty\n", StandardCharsets.UTF_8);
        StockSymbolFileLoader loader = new StockSymbolFileLoader(symbolsFile.toString());
        StockPriceCacheService cache = new StockPriceCacheService(
                Caffeine.newBuilder().maximumSize(10).build());
        cache.put(new StockPrice("GLW", new BigDecimal("45.00"), Instant.now()));
        FinnhubApi finnhubApi = mock(FinnhubApi.class);

        new StockPriceRefreshScheduler(loader, finnhubApi, cache).refreshPrices();

        assertEquals(new BigDecimal("45.00"),
                cache.get("GLW").orElseThrow().currentPrice());
        verifyNoInteractions(finnhubApi);
    }
}
