package idv.anlick.stock.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 啟用所有排程（警示、簡報、報表）。stock.scheduling.enabled=false 時不啟用，
 * 用於只做一次性工作的執行模式，例如 briefing-export profile。
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "stock.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
