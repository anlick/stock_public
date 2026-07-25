package idv.anlick.stock.service;

import com.github.benmanes.caffeine.cache.Caffeine;
import idv.anlick.stock.model.StockPrice;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StockPriceCacheServiceTest {

    @Test
    void normalizesKeysAndRemovesSymbolsNoLongerWatched() {
        StockPriceCacheService service = new StockPriceCacheService(
                Caffeine.newBuilder().maximumSize(10).build());
        service.put(new StockPrice("SMCI", new BigDecimal("50.25"), Instant.now()));
        service.put(new StockPrice("GLW", new BigDecimal("48.10"), Instant.now()));

        assertEquals(new BigDecimal("50.25"),
                service.getCurrentPrice(" smci ").orElseThrow());

        service.retainOnly(Set.of("GLW"));

        assertFalse(service.get("SMCI").isPresent());
        assertTrue(service.get("glw").isPresent());
        assertEquals(1, service.snapshot().size());
    }
}
