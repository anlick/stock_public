package idv.anlick.stock.task;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

/**
 * 一次性模式：立即產生今天的每日簡報 Excel 後結束程式，不發 Telegram。
 * 以 briefing-export profile 啟動（見 export-briefing.ps1），該 profile 會關掉網頁伺服器與所有排程，
 * 所以主程式執行中也可以同時使用。
 */
@Component
@ConditionalOnProperty(name = "stock.briefing.export-now", havingValue = "true")
public class BriefingExportRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BriefingExportRunner.class);

    private final DailyBriefingScheduler briefing;
    private final ConfigurableApplicationContext context;

    public BriefingExportRunner(DailyBriefingScheduler briefing, ConfigurableApplicationContext context) {
        this.briefing = briefing;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) {
        int exitCode;
        try {
            Path written = briefing.exportBriefingNow();
            if (written == null) {
                log.error("Daily briefing Excel was not written (empty watchlist, stock.report.enabled=false, "
                        + "or a write error above)");
                exitCode = 1;
            } else {
                log.info("Daily briefing Excel ready: {}", written.toAbsolutePath());
                exitCode = 0;
            }
        } catch (Exception e) {
            log.error("Daily briefing export failed", e);
            exitCode = 1;
        }
        int code = exitCode;
        System.exit(SpringApplication.exit(context, () -> code));
    }
}
