package idv.anlick.stock.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
public class ClockConfig {

    /** 可在測試中替換成固定時鐘。 */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
