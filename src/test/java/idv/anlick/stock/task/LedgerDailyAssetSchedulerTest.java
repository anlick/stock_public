package idv.anlick.stock.task;

import idv.anlick.stock.service.ledger.LedgerBackup;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerEditor;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 每日總資產自動記錄（規格 2b AC-21）。範例帳本（虛構資料）複製到測試的暫存資料夾，時鐘固定，不連網、不發 Telegram。
 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerDailyAssetSchedulerTest {

    /** 美東週五 16:10，台北 12-05 05:10:00。 */
    private static final Instant NOW = Instant.parse("2026-12-04T21:10:00Z");
    private static final String WEB_EDITED_AT = "2026-12-04T01:00:30Z";
    private static final String FRESH = "2026-12-04T20:59:00Z";
    private static final String WARN = "Ledger daily assets failed";

    @TempDir
    static Path shared;
    private static Path sample;

    @TempDir
    Path dir;

    @BeforeAll
    static void createSample() throws Exception {
        sample = LedgerTestDatabases.sample(shared);
    }

    @BeforeEach
    void setUp() throws Exception {
        LedgerTestDatabases.copy(sample, db());
        LedgerTestDatabases.execute(db(), "UPDATE prices SET updated_at = '" + FRESH + "'");
        LedgerTestDatabases.webEdited(db(), WEB_EDITED_AT);
    }

    private Path db() {
        return dir.resolve("data/portfolio-ledger.db");
    }

    private Path backups() {
        return dir.resolve("backups");
    }

    private LedgerDailyAssetScheduler scheduler(Instant now) {
        return scheduler(db(), now);
    }

    private LedgerDailyAssetScheduler scheduler(Path file, Instant now) {
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        LedgerDatabase database = new LedgerDatabase(file.toString());
        LedgerBackup backup = new LedgerBackup(database, backups().toString(), 30, clock);
        return new LedgerDailyAssetScheduler(new LedgerEditor(database, backup, clock), database, clock);
    }

    private Set<String> files(Path folder) throws Exception {
        Set<String> names = new TreeSet<>();
        if (Files.isDirectory(folder)) {
            try (Stream<Path> paths = Files.list(folder)) {
                paths.forEach(path -> names.add(path.getFileName().toString()));
            }
        }
        return names;
    }

    private List<List<Object>> daily() throws Exception {
        return LedgerTestDatabases.dump(db()).get("daily_assets");
    }

    private Object meta(String name) throws Exception {
        return LedgerTestDatabases.query(db(), "SELECT value FROM meta WHERE name = '" + name + "'");
    }

    private static long warnings(CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains(WARN)).count();
    }

    @Test
    @DisplayName("AC-21：記一列（最後一列、金額、備註「自動記錄」），revision 加 1、旗標不變、有當天的備份；再跑一輪不變")
    void recordsOnce(CapturedOutput output) throws Exception {
        LedgerDailyAssetScheduler scheduler = scheduler(NOW);
        assertDoesNotThrow(scheduler::record);

        List<List<Object>> rows = daily();
        assertEquals(4, rows.size());
        List<Object> last = rows.get(3);
        assertEquals(4, ((Number) last.get(0)).intValue(), "seq 排在最後");
        assertEquals("2026-12-04", last.get(1));
        assertEquals(9877.849, ((Number) last.get(2)).doubleValue(), 1e-6);
        assertEquals(316091.168, ((Number) last.get(3)).doubleValue(), 1e-6);
        assertEquals("自動記錄", last.get(4));
        assertEquals("1", meta("revision"));
        assertEquals(WEB_EDITED_AT, meta("web_edited_at"));
        assertEquals(Set.of("portfolio-ledger-20261205-051000.db"), files(backups()));

        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db());
        assertDoesNotThrow(scheduler::record);
        assertEquals(before, LedgerTestDatabases.dump(db()));
        assertEquals(Set.of("portfolio-ledger-20261205-051000.db"), files(backups()));

        assertFalse(output.getAll().contains("9877.849"), "log 不印金額");
        assertFalse(output.getAll().contains("316091.168"), "log 不印金額");
        assertFalse(output.getAll().contains("9877.85"), "log 不印金額");
    }

    @Test
    @DisplayName("AC-21：那一天已經有手動輸入的一列 → 不變，沒有新增，也沒有備份")
    void keepsTheManualRow() throws Exception {
        LedgerTestDatabases.execute(db(), "INSERT INTO daily_assets VALUES (4, '2026-12-04', 9000, 288000, '手動')");
        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db());
        assertDoesNotThrow(scheduler(NOW)::record);
        assertEquals(before, LedgerTestDatabases.dump(db()));
        assertEquals(Set.of(), files(backups()));
    }

    @Test
    @DisplayName("AC-21：沒有網頁記帳旗標 → 資料庫不變，沒有備份檔")
    void needsWebEdits() throws Exception {
        LedgerTestDatabases.execute(db(), "DELETE FROM meta WHERE name = 'web_edited_at'");
        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db());
        assertDoesNotThrow(scheduler(NOW)::record);
        assertEquals(before, LedgerTestDatabases.dump(db()));
        assertFalse(Files.exists(backups()));
    }

    @Test
    @DisplayName("AC-21：AAA 的現價是前一天的 → 不新增，跑兩輪 WARN 只有一行")
    void skipsStalePrices(CapturedOutput output) throws Exception {
        LedgerTestDatabases.execute(db(), "UPDATE prices SET updated_at = '2026-12-03T20:59:00Z' WHERE ticker = 'AAA'");
        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db());
        LedgerDailyAssetScheduler scheduler = scheduler(NOW);
        assertDoesNotThrow(scheduler::record);
        assertDoesNotThrow(scheduler::record);
        assertEquals(before, LedgerTestDatabases.dump(db()));
        assertFalse(Files.exists(backups()));
        assertEquals(1, warnings(output), output.getAll());
    }

    @Test
    @DisplayName("AC-21：持有中的 AAA 現價是當天美東 09:30 以前的 → 不新增")
    void skipsPricesBeforeTheOpen() throws Exception {
        LedgerTestDatabases.execute(db(), "UPDATE prices SET updated_at = '2026-12-04T14:29:00Z' WHERE ticker = 'AAA'");
        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db());
        assertDoesNotThrow(scheduler(NOW)::record);
        assertEquals(before, LedgerTestDatabases.dump(db()));
    }

    @Test
    @DisplayName("AC-21：AAA 沒有現價（總資產算不出來）→ 不新增，WARN 一行")
    void skipsUnknownTotals(CapturedOutput output) throws Exception {
        LedgerTestDatabases.execute(db(), "DELETE FROM prices WHERE ticker = 'AAA'");
        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db());
        LedgerDailyAssetScheduler scheduler = scheduler(NOW);
        assertDoesNotThrow(scheduler::record);
        assertDoesNotThrow(scheduler::record);
        assertEquals(before, LedgerTestDatabases.dump(db()));
        assertFalse(Files.exists(backups()));
        assertEquals(1, warnings(output), output.getAll());
    }

    @Test
    @DisplayName("AC-21：休市（12-25）與週六（12-05）→ 不新增")
    void skipsClosedDays() throws Exception {
        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db());
        for (String now : List.of("2026-12-25T21:10:00Z", "2026-12-05T21:10:00Z")) {
            assertDoesNotThrow(scheduler(Instant.parse(now))::record);
            assertEquals(before, LedgerTestDatabases.dump(db()), now);
        }
        assertFalse(Files.exists(backups()));
    }

    @Test
    @DisplayName("AC-21：資料庫不存在 → 不建立任何檔案，INFO 只記一次；版本 5（階段 4 起 4 是認得的版本）→ 位元組不變，WARN 只記一次")
    void leavesOtherDatabasesAlone(CapturedOutput output) throws Exception {
        Path missing = dir.resolve("none/portfolio-ledger.db");
        LedgerDailyAssetScheduler absent = scheduler(missing, NOW);
        assertDoesNotThrow(absent::record);
        assertDoesNotThrow(absent::record);
        assertFalse(Files.exists(missing.getParent()));
        assertFalse(Files.exists(backups()));
        assertEquals(1, output.getAll().lines().filter(line -> line.contains("Ledger daily assets skipped")).count(),
                output.getAll());

        LedgerTestDatabases.toVersion(db(), 5);
        byte[] bytes = Files.readAllBytes(db());
        LedgerDailyAssetScheduler unknown = scheduler(NOW);
        assertDoesNotThrow(unknown::record);
        assertDoesNotThrow(unknown::record);
        assertArrayEquals(bytes, Files.readAllBytes(db()));
        assertEquals(Set.of("portfolio-ledger.db"), files(db().getParent()));
        assertFalse(Files.exists(backups()));
        assertEquals(1, warnings(output), output.getAll());
    }

    @Test
    @DisplayName("AC-21：非預期的例外不傳出排程方法，log 只記類別（不印訊息裡的金額）")
    void swallowsUnexpectedExceptions(CapturedOutput output) throws Exception {
        LedgerEditor editor = mock(LedgerEditor.class);
        when(editor.recordDailyAssets(any(LocalDate.class))).thenThrow(new IllegalStateException("total 9877.849"));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        LedgerDailyAssetScheduler scheduler =
                new LedgerDailyAssetScheduler(editor, new LedgerDatabase(db().toString()), clock);
        assertDoesNotThrow(scheduler::record);
        assertTrue(output.getAll().contains("java.lang.IllegalStateException"), output.getAll());
        assertFalse(output.getAll().contains("9877.849"));
    }

    @Test
    @DisplayName("AC-21：application.yml 的設定值；enabled=false 時排程不存在")
    @SuppressWarnings("unchecked")
    void settings() throws Exception {
        Map<String, Object> ledger;
        try (InputStream input = getClass().getResourceAsStream("/application.yml")) {
            Map<String, Object> root = new Yaml().load(input);
            ledger = (Map<String, Object>) ((Map<String, Object>) root.get("stock")).get("ledger");
        }
        assertEquals("${LEDGER_BACKUP_DIR:G:/ws_2026/stock/data/backups}", ledger.get("backup-dir"));
        assertEquals(30, ledger.get("backup-keep"));
        Map<String, Object> daily = (Map<String, Object>) ledger.get("daily-assets");
        assertEquals(true, daily.get("enabled"));
        assertEquals("0 10 16 * * MON-FRI", daily.get("cron"));
        assertEquals("America/New_York", daily.get("zone"));

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withBean(LedgerEditor.class, () -> mock(LedgerEditor.class))
                .withBean(LedgerDatabase.class, () -> mock(LedgerDatabase.class))
                .withBean(Clock.class, () -> Clock.fixed(NOW, ZoneOffset.UTC))
                .withUserConfiguration(LedgerDailyAssetScheduler.class);
        runner.run(context -> assertThat(context).hasSingleBean(LedgerDailyAssetScheduler.class));
        runner.withPropertyValues("stock.ledger.daily-assets.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(LedgerDailyAssetScheduler.class));
    }
}
