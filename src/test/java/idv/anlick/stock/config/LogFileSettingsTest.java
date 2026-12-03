package idv.anlick.stock.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.logging.LogFile;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.Environment;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** log 檔與報價中斷通知的設定檔內容（規格 AC-12）。只讀設定，不會建立 log 檔。 */
class LogFileSettingsTest {

    @SuppressWarnings("unchecked")
    private static Object at(String resource, String path) throws Exception {
        try (InputStream input = LogFileSettingsTest.class.getResourceAsStream("/" + resource)) {
            Object node = new Yaml().load(input);
            for (String key : path.split("\\.")) {
                node = ((Map<String, Object>) node).get(key);
            }
            return node;
        }
    }

    /** 和正式啟動一樣，把 application.yml 與 profile 的設定合併起來；不會初始化 log 系統。 */
    private static void environment(String profile, Consumer<Environment> check) {
        new ApplicationContextRunner()
                .withSystemProperties("spring.profiles.active=" + profile, "STOCK_LOG_FILE=C:/somewhere/else.log")
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .run(context -> check.accept(context.getEnvironment()));
    }

    @Test
    @DisplayName("AC-12：application.yml 的新參數與既有參數")
    void mainSettings() throws Exception {
        String yml = "application.yml";
        assertEquals(true, at(yml, "stock.quote-outage.enabled"));
        assertEquals(5, at(yml, "stock.quote-outage.yahoo-minutes"));
        assertEquals(10, at(yml, "stock.quote-outage.finnhub-minutes"));
        assertEquals("${STOCK_LOG_FILE:G:/ws_2026/stock/logs/stock.log}", at(yml, "logging.file.name"));
        assertEquals("UTF-8", at(yml, "logging.charset.file"));
        assertEquals("10MB", at(yml, "logging.logback.rollingpolicy.max-file-size"));
        assertEquals(30, at(yml, "logging.logback.rollingpolicy.max-history"));
        assertEquals("500MB", at(yml, "logging.logback.rollingpolicy.total-size-cap"));

        assertEquals(60000, at(yml, "stock.price.refresh-delay-ms"));
        for (String source : new String[]{"yahoo", "finnhub"}) {
            assertEquals("10s", at(yml, source + ".connect-timeout"));
            assertEquals("10s", at(yml, source + ".request-timeout"));
        }
        assertEquals(60000, at(yml, "stock.portfolio-signal.poll-delay-ms"));
        assertEquals(60000, at(yml, "stock.extended-alert.poll-delay-ms"));
        assertEquals(true, at(yml, "telegram.silent-non-signal"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"backtest", "briefing-export", "ledger-import"})
    @DisplayName("AC-12：一次性 profile 不寫 log 檔（設了 STOCK_LOG_FILE 也一樣），也不發中斷通知")
    void oneOffProfiles(String profile) throws Exception {
        String yml = "application-" + profile + ".yml";
        assertEquals("", at(yml, "logging.file.name"));
        assertEquals(false, at(yml, "stock.quote-outage.enabled"));
        environment(profile, environment -> {
            assertEquals("", environment.getProperty("logging.file.name"));
            assertNull(LogFile.get(environment));
            assertEquals("false", environment.getProperty("stock.quote-outage.enabled"));
        });
    }

    @Test
    @DisplayName("AC-12：主程式的 log 檔位置可以用 STOCK_LOG_FILE 改")
    void mainProfileUsesTheEnvironmentVariable() {
        environment("", environment ->
                assertEquals("C:/somewhere/else.log", environment.getProperty("logging.file.name")));
    }

    @Test
    @DisplayName("AC-12：logs 資料夾不提交")
    void logsAreIgnoredByGit() throws Exception {
        assertTrue(Files.readAllLines(Path.of(".gitignore")).contains("/logs/"));
    }
}
