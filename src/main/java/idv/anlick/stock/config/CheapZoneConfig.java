package idv.anlick.stock.config;

import idv.anlick.stock.service.CheapZone;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.math.BigDecimal;

/** 便宜區的門檻（application.yml 的 stock.cheap-zone），收盤推播與每日簡報共用。 */
@Configuration
public class CheapZoneConfig {

    @Bean
    public CheapZone.Rules cheapZoneRules(
            @Value("${stock.cheap-zone.below-ma20-atr:1.0}") BigDecimal belowMa20Atr,
            @Value("${stock.cheap-zone.rsi-max:35}") double rsiMax,
            @Value("${stock.cheap-zone.year-position-max:0.25}") BigDecimal yearPositionMax,
            @Value("${stock.cheap-zone.min-conditions:2}") int minConditions,
            @Value("${stock.cheap-zone.reentry-days:5}") int reentryDays) {
        return new CheapZone.Rules(belowMa20Atr, rsiMax, yearPositionMax, minConditions, reentryDays);
    }
}
