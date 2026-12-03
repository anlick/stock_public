package idv.anlick.stock.task;

import idv.anlick.stock.service.ledger.LedgerCheckResult;
import idv.anlick.stock.service.ledger.LedgerCheckResult.Outcome;
import idv.anlick.stock.service.ledger.LedgerImportException;
import idv.anlick.stock.service.ledger.LedgerImporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.stream.Collectors;

/**
 * 一次性模式：把 portfolio-now.xlsx 的副本匯入 SQLite 帳本，逐格核對後寫出 reports/ledger-check-&lt;時間&gt;.xlsx，然後結束程式。
 * 以 ledger-import profile 啟動（見 ledger-import.ps1）。主程式還不使用這個資料庫。
 * <p>
 * 結束碼：0 = 全部一致；1 = 匯入失敗（沒有建立資料庫，原有的資料庫不變）；2 = 已匯入，但有不一致或無法比對。
 * log 只印格數、筆數、儲存格位址與檔案路徑，不印金額、股數、價格、Ticker。
 */
@Component
@ConditionalOnProperty(name = "stock.ledger.import-now", havingValue = "true")
public class LedgerImportRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LedgerImportRunner.class);
    static final String READY = "Ledger check report ready: ";

    private final LedgerImporter importer;
    private final ConfigurableApplicationContext context;

    @Autowired
    public LedgerImportRunner(
            Clock clock,
            ConfigurableApplicationContext context,
            @Value("${stock.ledger.import-file:}") String importFile,
            @Value("${stock.ledger.db-file:./data/portfolio-ledger.db}") String dbFile,
            @Value("${stock.ledger.replace:false}") String replace,
            @Value("${stock.report.dir:./reports}") String reportDir) {
        this(new LedgerImporter(importFile, dbFile, Boolean.parseBoolean(replace.strip()), Path.of(reportDir), clock),
                context);
    }

    LedgerImportRunner(LedgerImporter importer, ConfigurableApplicationContext context) {
        this.importer = importer;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) {
        int code = execute();
        System.exit(SpringApplication.exit(context, () -> code));
    }

    /** 匯入、核對並回傳結束碼；結束碼 0 或 2 時 log 最後一行是「Ledger check report ready: &lt;絕對路徑&gt;」。 */
    int execute() {
        LedgerImporter.Completed completed;
        try {
            completed = importer.run();
        } catch (LedgerImportException e) {
            log.error("Ledger import failed: {} problem(s)", e.problems().size());
            e.problems().forEach(problem -> log.error("  {}", problem));
            return 1;
        } catch (IOException e) {
            // 檔案操作的訊息只有路徑與原因
            log.error("Ledger import failed: {}: {}", e.getClass().getSimpleName(), e.getMessage());
            return 1;
        } catch (Exception e) {
            // 其他例外的訊息可能帶有儲存格內容，只印類別與呼叫位置
            log.error("Ledger import failed: {} at {}", e.getClass().getName(),
                    Arrays.stream(e.getStackTrace()).limit(8).map(String::valueOf).collect(Collectors.joining(" < ")));
            return 1;
        }
        LedgerCheckResult result = completed.result();
        log.info("Ledger imported: {} {}", completed.dbFile(), completed.counts());
        result.bySheet().forEach(tally -> log.info(
                "Ledger check {}: compared={} mismatched={} known={} uncomparable={}", tally.sheet(),
                tally.compared(), tally.count(Outcome.MISMATCHED), tally.count(Outcome.KNOWN),
                tally.count(Outcome.UNCOMPARABLE)));
        log.info("Ledger check warnings: {} (see the report)", result.warnings().size());
        log.info(READY + "{}", completed.report().toAbsolutePath().normalize());
        return result.isClean() ? 0 : 2;
    }
}
