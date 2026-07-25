package idv.anlick.stock.service;

import com.github.benmanes.caffeine.cache.Cache;
import idv.anlick.stock.model.StockPrice;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

@Service
public class StockPriceCacheService implements StockPriceProvider {

    private final Cache<String, StockPrice> cache;

    public StockPriceCacheService(Cache<String, StockPrice> cache) {
        this.cache = cache;
    }

    @Override
    public Optional<StockPrice> get(String symbol) {
        String normalizedSymbol = normalize(symbol);
        if (normalizedSymbol == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(cache.getIfPresent(normalizedSymbol));
    }

    @Override
    public Map<String, StockPrice> snapshot() {
        return Map.copyOf(cache.asMap());
    }

    public void put(StockPrice stockPrice) {
        Objects.requireNonNull(stockPrice, "stockPrice must not be null");
        String normalizedSymbol = normalize(stockPrice.symbol());
        if (normalizedSymbol == null) {
            throw new IllegalArgumentException("stockPrice symbol must not be blank");
        }
        cache.put(normalizedSymbol, stockPrice);
    }

    public void retainOnly(Set<String> symbols) {
        Set<String> normalizedSymbols = new HashSet<>();
        for (String symbol : symbols) {
            String normalizedSymbol = normalize(symbol);
            if (normalizedSymbol != null) {
                normalizedSymbols.add(normalizedSymbol);
            }
        }

        Set<String> removedSymbols = new HashSet<>(cache.asMap().keySet());
        removedSymbols.removeAll(normalizedSymbols);
        cache.invalidateAll(removedSymbols);
    }

    private String normalize(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            return null;
        }
        return symbol.trim().toUpperCase(Locale.ROOT);
    }
}
