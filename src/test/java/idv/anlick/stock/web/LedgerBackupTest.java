package idv.anlick.stock.web;

import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 每日備份（規格 2b AC-20）：每天（台北日期）第一次寫入帳本資料前備份、單一檔案、保留 30 份、
 * 備份失敗就不寫入；現價與持股快照不備份。真的 Tomcat，時鐘在測試中途改。資料都是虛構的。
 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerBackupTest {

    private static final String DAILY = "dailyAssets";

    @TempDir
    static Path shared;
    private static Path sample;

    @TempDir
    Path dir;
    private LedgerTestServer server;

    @BeforeAll
    static void createSample() throws Exception {
        sample = LedgerTestDatabases.sample(shared);
    }

    @BeforeEach
    void setUp() throws Exception {
        server = new LedgerTestServer(dir, sample);
        server.reset();
    }

    private Set<String> backups() throws Exception {
        Set<String> names = new TreeSet<>();
        if (Files.isDirectory(server.backups())) {
            try (Stream<Path> files = Files.list(server.backups())) {
                files.forEach(path -> names.add(path.getFileName().toString()));
            }
        }
        return names;
    }

    private void addDay(String date) throws Exception {
        server.ok(server.add(DAILY, "{\"date\":\"" + date + "\",\"totalUsd\":9650}"));
    }

    @Test
    @DisplayName("AC-20：當天第一次寫入前備份（寫入前的內容、單一檔案）；同一天不再備份；台北的隔天再備份一次")
    void oncePerTaipeiDay(CapturedOutput output) throws Exception {
        server.serve(port -> {
            assertFalse(Files.exists(server.backups()), "前提：備份資料夾還不存在");
            addDay("2026-02-19");
            assertEquals(Set.of("portfolio-ledger-20261204-090030.db"), backups());

            Path alone = Files.createDirectories(dir.resolve("alone")).resolve("copy.db");
            Files.copy(server.backups().resolve("portfolio-ledger-20261204-090030.db"), alone);
            assertEquals(13, ((Number) LedgerTestDatabases.query(alone, "SELECT count(*) FROM transactions")).intValue());
            assertEquals(3, ((Number) LedgerTestDatabases.query(alone, "SELECT count(*) FROM daily_assets")).intValue());
            assertEquals("0", LedgerTestDatabases.query(alone, "SELECT value FROM meta WHERE name = 'revision'"));
            assertEquals(3, ((Number) LedgerTestDatabases.query(alone, "PRAGMA user_version")).intValue());

            server.clock.set(LedgerTestServer.NOW.plus(Duration.ofHours(1)));
            addDay("2026-02-20");
            assertEquals(Set.of("portfolio-ledger-20261204-090030.db"), backups());

            server.clock.set(Instant.parse("2026-12-04T16:00:00Z"));
            addDay("2026-02-23");
            assertEquals(Set.of("portfolio-ledger-20261204-090030.db", "portfolio-ledger-20261205-000000.db"),
                    backups());
            assertEquals(5, ((Number) LedgerTestDatabases.query(server.backups()
                    .resolve("portfolio-ledger-20261205-000000.db"), "SELECT count(*) FROM daily_assets")).intValue());
        });
        assertTrue(output.getAll().contains("Ledger backup written"));
    }

    @Test
    @DisplayName("AC-20：超過 30 份時刪掉最舊的，只刪符合檔名格式的檔案")
    void keepsThirty() throws Exception {
        Files.createDirectories(server.backups());
        for (int day = 1; day <= 30; day++) {
            Files.writeString(server.backups().resolve(String.format("portfolio-ledger-202611%02d-090000.db", day)),
                    "fake");
        }
        Files.writeString(server.backups().resolve("readme.txt"), "keep me");
        Files.writeString(server.backups().resolve("other-20261101-090000.db"), "not ours");
        server.serve(port -> addDay("2026-02-19"));

        Set<String> names = backups();
        List<String> ours = names.stream().filter(name -> name.matches("portfolio-ledger-\\d{8}-\\d{6}\\.db")).toList();
        assertEquals(30, ours.size(), ours.toString());
        assertFalse(names.contains("portfolio-ledger-20261101-090000.db"));
        assertTrue(names.contains("portfolio-ledger-20261102-090000.db"));
        assertTrue(names.contains("portfolio-ledger-20261204-090030.db"));
        assertTrue(names.contains("readme.txt"));
        assertTrue(names.contains("other-20261101-090000.db"));
    }

    @Test
    @DisplayName("AC-20：備份資料夾寫不進去 → 503「無法備份」，資料庫不變")
    void backupFailureStopsTheWrite() throws Exception {
        Path file = Files.writeString(dir.resolve("not-a-folder"), "file");
        Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(server.db());
        server.serve(port -> {
            String error = server.fails(503, server.add(DAILY, "{\"date\":\"2026-02-19\",\"totalUsd\":9650}"))
                    .get("error").asText();
            assertTrue(error.contains("無法備份") && error.contains("這次沒有存"), error);
        }, "stock.ledger.backup-dir=" + LedgerTestServer.slash(file));
        assertEquals(before, LedgerTestDatabases.dump(server.db()));
        assertEquals("file", Files.readString(file));
    }

    @Test
    @DisplayName("AC-20：現價與持股快照的寫入不備份")
    void pricesAndSnapshotsAreNotBackedUp() throws Exception {
        LedgerDatabase database = new LedgerDatabase(server.db().toString());
        database.writePrices(Map.of("AAA", new LedgerDatabase.Price(14, Instant.parse("2026-12-04T01:00:00Z"))));
        List<Object> row = new ArrayList<>(Collections.nCopies(22, null));
        row.set(0, LocalDate.of(2026, 12, 3));
        row.set(1, "AAA");
        database.writeHoldingsSnapshot(LocalDate.of(2026, 12, 3), List.of(row));
        assertFalse(Files.exists(server.backups()));
        assertEquals(Set.of(), backups());
    }
}
