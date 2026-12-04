package idv.anlick.stock.service.ledger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 讀取來源的設定（規格階段 4 第 1 節、AC-1）：application.yml 的值、read-from 的解析、啟動失敗的訊息、
 * 啟動時剛好一行含 read-from 的 INFO。不連網、不讀真實的帳本。
 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerReadSettingsTest {

    @TempDir
    Path dir;

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(LedgerReadSettings.class)
                .withPropertyValues(
                        "stock.portfolio-now.file-path=" + dir.resolve("portfolio-now.xlsx"),
                        "stock.ledger.db-file=" + dir.resolve("data/portfolio-ledger.db"));
    }

    private static long lines(CapturedOutput output, String text) {
        return output.getAll().lines().filter(line -> line.contains(text)).count();
    }

    @Test
    @DisplayName("AC-1：application.yml 的值和第 1 節相同；direct-write-enabled、update-delay-ms、initial-delay-ms 已刪除")
    void applicationYml() throws Exception {
        List<PropertySource<?>> documents = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));
        PropertySource<?> main = documents.get(0);
        assertEquals("${LEDGER_READ_FROM:xlsx}", main.getProperty("stock.ledger.read-from"));
        assertEquals(true, main.getProperty("stock.ledger.compare.enabled"));
        assertEquals("0 40 3 * * MON-FRI", main.getProperty("stock.ledger.compare.cron"));
        assertEquals("America/New_York", main.getProperty("stock.ledger.compare.zone"));
        assertEquals(10, main.getProperty("stock.ledger.compare.required-days"));
        assertEquals("${PORTFOLIO_NOW_CSV_EXPORT:true}", main.getProperty("stock.portfolio-now.csv-export-enabled"));
        assertEquals(30000, main.getProperty("stock.portfolio-now.csv-update-delay-ms"));
        assertEquals(5000, main.getProperty("stock.portfolio-now.csv-initial-delay-ms"));
        for (PropertySource<?> document : documents) {
            for (String removed : List.of("direct-write-enabled", "update-delay-ms", "initial-delay-ms")) {
                assertNull(document.getProperty("stock.portfolio-now." + removed), removed);
            }
        }
    }

    @Test
    @DisplayName("AC-1：read-from 去頭尾空白、不分大小寫；其他值的訊息含設定名稱、收到的值與允許的值")
    void parse() {
        assertEquals(LedgerReadSettings.ReadFrom.XLSX, LedgerReadSettings.parse("xlsx"));
        assertEquals(LedgerReadSettings.ReadFrom.SQLITE, LedgerReadSettings.parse(" SQLite "));
        for (String wrong : new String[] {"csv", "", "sqlite3"}) {
            String message = assertThrows(IllegalArgumentException.class, () -> LedgerReadSettings.parse(wrong))
                    .getMessage();
            assertTrue(message.contains("stock.ledger.read-from") && message.contains("「" + wrong + "」")
                    && message.contains("xlsx") && message.contains("sqlite"), message);
        }
    }

    @Test
    @DisplayName("AC-1：xlsx、「 SQLite 」都能啟動；csv → context 啟動失敗，訊息含 stock.ledger.read-from 與 csv")
    void startup() {
        runner().withPropertyValues("stock.ledger.read-from=xlsx").run(context -> {
            assertNull(context.getStartupFailure());
            assertFalse(context.getBean(LedgerReadSettings.class).sqlite());
        });
        runner().withPropertyValues("stock.ledger.read-from= SQLite ").run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.getBean(LedgerReadSettings.class).sqlite());
        });
        runner().withPropertyValues("stock.ledger.read-from=csv").run(context -> {
            Throwable failure = context.getStartupFailure();
            assertNotNull(failure);
            StringBuilder messages = new StringBuilder();
            for (Throwable t = failure; t != null; t = t.getCause()) {
                messages.append(t.getMessage()).append('\n');
            }
            assertTrue(messages.toString().contains("stock.ledger.read-from")
                    && messages.toString().contains("csv"), messages.toString());
        });
    }

    @Test
    @DisplayName("AC-1：sqlite 模式啟動 log 剛好一行含 read-from，有資料庫路徑")
    void sqliteStartupLine(CapturedOutput output) {
        runner().withPropertyValues("stock.ledger.read-from=sqlite").run(context -> {
            assertNull(context.getStartupFailure());
        });
        assertEquals(1, lines(output, "read-from"), output.getAll());
        String line = output.getAll().lines().filter(each -> each.contains("read-from")).findFirst().orElseThrow();
        assertTrue(line.contains("INFO") && line.contains("sqlite")
                && line.contains(dir.resolve("data/portfolio-ledger.db").toAbsolutePath().toString()), line);
    }

    @Test
    @DisplayName("AC-1：xlsx 模式啟動 log 剛好一行含 read-from，有 xlsx 路徑與 cron；比對關掉時寫 disabled")
    void xlsxStartupLine(CapturedOutput output) {
        runner().run(context -> assertNull(context.getStartupFailure()));
        assertEquals(1, lines(output, "read-from"), output.getAll());
        String line = output.getAll().lines().filter(each -> each.contains("read-from")).findFirst().orElseThrow();
        assertTrue(line.contains("INFO") && line.contains("xlsx") && line.contains("0 40 3 * * MON-FRI")
                && line.contains("America/New_York")
                && line.contains(dir.resolve("portfolio-now.xlsx").toAbsolutePath().toString()), line);

        runner().withPropertyValues("stock.ledger.compare.enabled=false").run(context -> { });
        String disabled = output.getAll().lines().filter(each -> each.contains("read-from")).skip(1).findFirst()
                .orElseThrow();
        assertTrue(disabled.contains("disabled") && !disabled.contains("MON-FRI"), disabled);
    }

    @Test
    @DisplayName("第 1 節：required-days 小於 1 當作 1；比對只在 xlsx 而且開著時做")
    void requiredDaysAndComparing() {
        String xlsx = dir.resolve("portfolio-now.xlsx").toString();
        String db = dir.resolve("data/portfolio-ledger.db").toString();
        assertEquals(1, new LedgerReadSettings("xlsx", xlsx, db, true, "0 40 3 * * MON-FRI", "America/New_York", 0)
                .requiredDays());
        assertEquals(10, new LedgerReadSettings("xlsx", xlsx, db, true, "c", "z", 10).requiredDays());
        assertTrue(new LedgerReadSettings("xlsx", xlsx, db, true, "c", "z", 10).comparing());
        assertFalse(new LedgerReadSettings("xlsx", xlsx, db, false, "c", "z", 10).comparing());
        assertFalse(new LedgerReadSettings("sqlite", xlsx, db, true, "c", "z", 10).comparing());
    }
}
