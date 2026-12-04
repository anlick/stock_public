package idv.anlick.stock.service.ledger;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 資料庫版本 4（規格階段 4 第 4 節、AC-11）：匯入建立版本 4、寫入時版本 1～3 升到 4、版本 5 不碰檔案、
 * 換檔時帶過去比對紀錄與持股快照、匯出讀版本 4 照常。全部是虛構資料，建立在測試的暫存資料夾。
 */
class LedgerVersion4Test {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-07T02:00:00Z"), ZoneOffset.UTC);
    private static final Instant T = Instant.parse("2026-12-07T15:00:00Z");

    @TempDir
    static Path shared;
    private static Path sample;

    @TempDir
    Path dir;

    @BeforeAll
    static void createSample() throws Exception {
        sample = LedgerTestDatabases.sample(shared);
    }

    private Path db() {
        return dir.resolve("data/portfolio-ledger.db");
    }

    private static int version(Path db) throws Exception {
        return ((Number) LedgerTestDatabases.query(db, "PRAGMA user_version")).intValue();
    }

    private static Set<String> files(Path folder) throws Exception {
        Set<String> names = new TreeSet<>();
        if (Files.isDirectory(folder)) {
            try (Stream<Path> paths = Files.list(folder)) {
                paths.forEach(path -> names.add(path.getFileName().toString()));
            }
        }
        return names;
    }

    private LedgerImporter importer(Path source, boolean replace) {
        return new LedgerImporter(source.toString(), db().toString(), replace, dir.resolve("import-reports"), CLOCK);
    }

    @Test
    @DisplayName("AC-11：匯入 → 版本 4，parallel_checks 存在而且是空的；prices、holdings_snapshots 同 2b（空的）")
    void importCreatesVersion4() throws Exception {
        Path source = LedgerFixtures.save(LedgerFixtures.common(), dir.resolve("portfolio-now.xlsx"));
        importer(source, false).run();
        assertEquals(4, version(db()));
        Map<String, List<List<Object>>> tables = LedgerTestDatabases.dump(db());
        assertEquals(List.of(), tables.get("parallel_checks"));
        assertEquals(List.of(), tables.get("prices"));
        assertEquals(List.of(), tables.get("holdings_snapshots"));
        assertEquals(List.of("check_date", "checked_at", "workbook_modified", "differences", "items"),
                columns(db(), "parallel_checks"));
    }

    private static List<String> columns(Path db, String table) throws Exception {
        List<String> names = new ArrayList<>();
        try (var connection = LedgerStore.open(db); var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT name FROM pragma_table_info('" + table + "')")) {
            while (result.next()) {
                names.add(result.getString(1));
            }
        }
        return names;
    }

    @Test
    @DisplayName("AC-11：版本 1、2、3 各做一次現價寫入 → 版本 4，缺的資料表補上（空的），其他資料表和寫入前相同")
    void upgradesOnWrite() throws Exception {
        for (int from = 1; from <= 3; from++) {
            Path db = LedgerTestDatabases.copy(sample, dir.resolve("v" + from + "/portfolio-ledger.db"));
            if (from == 1) {
                LedgerTestDatabases.toVersion1(db);
            } else if (from == 2) {
                LedgerTestDatabases.toVersion2(db);
            }
            assertEquals(from, version(db));
            Map<String, List<List<Object>>> before = LedgerTestDatabases.dump(db);

            new LedgerDatabase(db.toString()).writePrices(Map.of("AAA", new LedgerDatabase.Price(14, T)));

            assertEquals(4, version(db), "版本 " + from);
            Map<String, List<List<Object>>> after = LedgerTestDatabases.dump(db);
            assertEquals(List.of(), after.remove("parallel_checks"), "版本 " + from);
            if (from < 3) {
                assertEquals(List.of(), after.remove("holdings_snapshots"), "版本 " + from);
            }
            List<List<Object>> prices = after.remove("prices");
            assertTrue(prices.contains(List.of("AAA", 14.0, T.toString())), prices.toString());
            before.remove("prices");
            assertEquals(before, after, "版本 " + from);
        }
    }

    @Test
    @DisplayName("AC-11：版本 5 → 讀不到；現價、網頁記帳、持股快照、每日總資產、每日比對的寫入都不碰檔案")
    void leavesVersion5Alone() throws Exception {
        Path db = LedgerTestDatabases.copy(sample, db());
        LedgerTestDatabases.toVersion(db, 5);
        byte[] bytes = Files.readAllBytes(db);
        LedgerDatabase database = new LedgerDatabase(db.toString());
        LedgerEditor editor = new LedgerEditor(database,
                new LedgerBackup(database, dir.resolve("backups").toString(), 30, CLOCK), CLOCK);

        List<Executable> writes = List.of(
                database::readPortfolio,
                () -> database.writePrices(Map.of("AAA", new LedgerDatabase.Price(14, T))),
                () -> editor.edit(LedgerExportFixture.JSON.readTree("{\"revision\":0,\"table\":\"dailyAssets\","
                        + "\"action\":\"add\",\"row\":{\"date\":\"2026-02-19\",\"totalUsd\":9650}}")),
                () -> database.writeHoldingsSnapshot(LocalDate.of(2026, 12, 7), List.of(Collections.nCopies(22, null))),
                () -> editor.recordDailyAssets(LocalDate.of(2026, 12, 7)),
                () -> database.writeCheck(LocalDate.of(2026, 12, 7), T, null, List.of()));
        for (Executable write : writes) {
            LedgerDatabaseException e = assertThrows(LedgerDatabaseException.class, write);
            assertTrue(e.getMessage().contains("版本是 5"), e.getMessage());
            assertArrayEquals(bytes, Files.readAllBytes(db));
            assertEquals(Set.of("portfolio-ledger.db"), files(db.getParent()));
        }
        assertFalse(Files.exists(dir.resolve("backups")));
    }

    @Test
    @DisplayName("AC-11：舊資料庫版本 4、沒有旗標，replace=true → parallel_checks 與 holdings_snapshots 每一欄帶過去；備份檔也有")
    void carriesChecksAndSnapshots() throws Exception {
        Path first = LedgerFixtures.save(LedgerFixtures.common(), dir.resolve("first.xlsx"));
        new LedgerImporter(first.toString(), db().toString(), false, dir.resolve("import-reports"),
                LedgerTestDatabases.IMPORT_CLOCK).run();
        LedgerTestDatabases.execute(db(),
                "INSERT INTO parallel_checks VALUES ('2026-12-03', '2026-12-03T08:40:00Z', '2026-12-02T10:00:00Z', 0, "
                        + "'[]')",
                "INSERT INTO parallel_checks VALUES ('2026-12-04', '2026-12-04T08:40:00Z', NULL, 1, "
                        + "'[\"現金餘額：xlsx 1.00、網頁 2.00\"]')",
                "INSERT INTO holdings_snapshots VALUES ('2026-12-03', 'AAA', 90, 10.5, 12.5, 0.02, 1125, 945, 180, "
                        + "0.19, 1, 0.81, 8.88, 4.4, 11.72, 0.9, 12.1, 11.6, '不明', NULL, NULL, '無今日收盤')");
        assertEquals(4, version(db()));
        assertNull(LedgerStore.read(db()).meta().webEditedAt());
        Map<String, List<List<Object>>> old = LedgerTestDatabases.dump(db());
        assertEquals(2, old.get("parallel_checks").size());

        Path second = LedgerFixtures.save(LedgerFixtures.common(), dir.resolve("portfolio-now.xlsx"));
        importer(second, true).run();

        Map<String, List<List<Object>>> now = LedgerTestDatabases.dump(db());
        assertEquals(4, version(db()));
        assertEquals(old.get("parallel_checks"), now.get("parallel_checks"));
        assertEquals(old.get("holdings_snapshots"), now.get("holdings_snapshots"));

        String backup = files(db().getParent()).stream().filter(name -> name.startsWith("portfolio-ledger.db.bak-"))
                .findFirst().orElseThrow();
        Path alone = Files.createDirectories(dir.resolve("alone")).resolve("backup.db");
        Files.copy(db().resolveSibling(backup), alone);
        Map<String, List<List<Object>>> backed = LedgerTestDatabases.dump(alone);
        assertEquals(old.get("parallel_checks"), backed.get("parallel_checks"));
        assertEquals(old.get("holdings_snapshots"), backed.get("holdings_snapshots"));
    }

    @Test
    @DisplayName("AC-11：匯出讀版本 4（有比對紀錄）的資料庫照常，匯出檔和版本 3 的每一格相同（parallel_checks 不匯出）")
    void exportsVersion4() throws Exception {
        LedgerExportFixture v3 = new LedgerExportFixture(dir.resolve("v3"), sample);
        LedgerExportFixture v4 = new LedgerExportFixture(dir.resolve("v4"), sample);
        new LedgerDatabase(v4.db().toString()).writeCheck(LocalDate.of(2026, 12, 3), T, null, List.of("x"));
        assertEquals(4, version(v4.db()));
        byte[] before = Files.readAllBytes(v4.db());

        Path a = v3.export().file();
        Path b = v4.export().file();
        try (XSSFWorkbook one = LedgerExportFixture.open(a); XSSFWorkbook two = LedgerExportFixture.open(b)) {
            assertEquals(LedgerExportFixture.cells(one, sheet -> false), LedgerExportFixture.cells(two, sheet -> false));
        }
        assertArrayEquals(before, Files.readAllBytes(v4.db()));
    }
}
