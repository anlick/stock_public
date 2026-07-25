package idv.anlick.stock.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import idv.anlick.stock.model.StockPrice;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration
public class StockPriceCacheConfig {

    @Bean
    public Cache<String, StockPrice> stockPriceCache(
            @Value("${stock.price.maximum-size:500}") long maximumSize,
            @Value("${stock.price.expire-after-write:10m}") Duration expireAfterWrite) {
        return Caffeine.newBuilder()
                .maximumSize(maximumSize)
                .expireAfterWrite(expireAfterWrite)
                .recordStats()
                .build();
    }
}
