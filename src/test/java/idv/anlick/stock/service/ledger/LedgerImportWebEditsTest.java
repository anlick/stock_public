package idv.anlick.stock.service.ledger;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static idv.anlick.stock.service.ledger.LedgerFixtures.TX;
import static idv.anlick.stock.service.ledger.LedgerFixtures.input;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 匯入工具遇到網頁記過帳的資料庫（規格 2b AC-18、AC-19）：擋下覆蓋、不認得的版本、新資料庫是版本 3、
 * 持股快照帶到新資料庫。全部是虛構資料，建立在測試的暫存資料夾。
 */
class LedgerImportWebEditsTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-05T02:00:00Z"), ZoneOffset.UTC);
    private static final String WEB_EDITED_AT = "2026-12-04T01:00:30Z";

    @TempDir
    Path dir;

    private Path db() {
        return dir.resolve("data/portfolio-ledger.db");
    }

    private Path reports() {
        return dir.resolve("reports");
    }

    /** 第一次匯入（版本 3、沒有旗標），用的是另一個時鐘，核對報表的檔名和之後的不同。 */
    private void imported() throws Exception {
        Path source = LedgerFixtures.save(LedgerFixtures.common(), dir.resolve("first.xlsx"));
        new LedgerImporter(source.toString(), db().toString(), false, reports(), LedgerTestDatabases.IMPORT_CLOCK).run();
    }

    private LedgerImporter importer(boolean replace) throws IOException {
        XSSFWorkbook workbook = LedgerFixtures.common();
        input(workbook, TX, "L6", "第二次");
        Path source = LedgerFixtures.save(workbook, dir.resolve("portfolio-now.xlsx"));
        return new LedgerImporter(source.toString(), db().toString(), replace, reports(), CLOCK);
    }

    private Set<String> files(Path folder) throws IOException {
        Set<String> names = new TreeSet<>();
        if (Files.isDirectory(folder)) {
            try (Stream<Path> paths = Files.list(folder)) {
                paths.forEach(path -> names.add(path.getFileName().toString()));
            }
        }
        return names;
    }

    private String refused(LedgerImporter importer) throws Exception {
        byte[] bytes = Files.readAllBytes(db());
        Set<String> reports = files(reports());
        String message = assertThrows(LedgerImportException.class, importer::run).getMessage();
        assertArrayEquals(bytes, Files.readAllBytes(db()));
        assertEquals(Set.of("portfolio-ledger.db"), files(db().getParent()), "沒有 .bak-、暫存檔、-journal、-wal、-shm");
        assertEquals(reports, files(reports()), "沒有這次的核對報表");
        return message;
    }

    private void assertWebEditMessage(String message) {
        assertTrue(message.contains("網頁記的帳"), message);
        assertTrue(message.contains("2026-12-04 09:00:30"), message);
        assertTrue(message.contains(db().toAbsolutePath().normalize().toString()), message);
        assertTrue(message.contains("移到別的資料夾"), message);
        assertTrue(!message.contains("資料庫已存在"), message);
    }

    // ---- AC-18 ----

    @Test
    @DisplayName("AC-18：有網頁記的帳 → 不管 replace 是 true 或 false 都停止，資料庫位元組不變，不留下任何檔案")
    void refusesWhenTheWebHasEdits() throws Exception {
        imported();
        LedgerTestDatabases.webEdited(db(), WEB_EDITED_AT);
        assertWebEditMessage(refused(importer(true)));
        assertWebEditMessage(refused(importer(false)));
    }

    @Test
    @DisplayName("AC-18：匯入期間才出現旗標（換檔前的第二次檢查）→ 停止，舊資料庫保有那一筆，不留下任何檔案")
    void refusesWhenTheWebEditsDuringTheImport() throws Exception {
        imported();
        Set<String> reports = files(reports());
        XSSFWorkbook workbook = LedgerFixtures.common();
        Path source = LedgerFixtures.save(workbook, dir.resolve("portfolio-now.xlsx"));
        LedgerImporter importer = new LedgerImporter(source.toString(), db().toString(), true, reports(), CLOCK) {
            @Override
            void imported(Path temp) throws SQLException {
                LedgerTestDatabases.webEdited(db(), WEB_EDITED_AT);
            }
        };
        assertWebEditMessage(assertThrows(LedgerImportException.class, importer::run).getMessage());
        assertEquals(WEB_EDITED_AT, LedgerTestDatabases.query(db(), "SELECT value FROM meta WHERE name = 'web_edited_at'"));
        assertEquals(Set.of("portfolio-ledger.db"), files(db().getParent()));
        assertEquals(reports, files(reports()));
    }

    @Test
    @DisplayName("AC-18：版本 5（階段 4 起 4 是認得的版本）→ 停止，訊息含版本，位元組不變")
    void refusesUnknownVersions() throws Exception {
        imported();
        LedgerTestDatabases.toVersion(db(), 5);
        for (boolean replace : List.of(true, false)) {
            String message = refused(importer(replace));
            assertTrue(message.contains("版本是 5") && message.contains("這個匯入工具不認得，為了不蓋掉資料而停止"), message);
        }
    }

    @Test
    @DisplayName("AC-18：版本 2 的資料庫 replace=true → 照 2a 備份並換檔，新資料庫是版本 4（階段 4）")
    void replacesVersion2() throws Exception {
        imported();
        LedgerTestDatabases.toVersion2(db());
        byte[] old = Files.readAllBytes(db());
        importer(true).run();
        assertEquals(4, ((Number) LedgerTestDatabases.query(db(), "PRAGMA user_version")).intValue());
        assertEquals("第二次", LedgerStore.read(db()).rows().get(LedgerTable.TRANSACTIONS).get(0).get(11));
        assertArrayEquals(old, Files.readAllBytes(db().resolveSibling("portfolio-ledger.db.bak-20261205-100000")));
    }

    // ---- AC-19 ----

    @Test
    @DisplayName("AC-19：新資料庫是版本 4（階段 4）、WAL、revision 0、沒有旗標，prices 與 holdings_snapshots 是空的")
    void newDatabaseIsVersion3() throws Exception {
        imported();
        assertEquals(4, ((Number) LedgerTestDatabases.query(db(), "PRAGMA user_version")).intValue());
        assertEquals("wal", LedgerTestDatabases.query(db(), "PRAGMA journal_mode"));
        assertEquals("0", LedgerTestDatabases.query(db(), "SELECT value FROM meta WHERE name = 'revision'"));
        assertNull(LedgerTestDatabases.query(db(), "SELECT value FROM meta WHERE name = 'web_edited_at'"));
        assertEquals(List.of(), LedgerTestDatabases.dump(db()).get("prices"));
        assertEquals(List.of(), LedgerTestDatabases.dump(db()).get("holdings_snapshots"));
        LedgerStore.Meta meta = LedgerStore.read(db()).meta();
        assertEquals(0, meta.revision());
        assertNull(meta.webEditedAt());
    }

    @Test
    @DisplayName("AC-19：重新匯入時，舊資料庫的持股快照整個帶到新資料庫（每一欄相同），prices 不帶")
    void carriesHoldingsSnapshots() throws Exception {
        imported();
        try (Connection connection = LedgerStore.open(db()); Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO holdings_snapshots VALUES ('2026-12-02', 'AAA', 90, 10.5, 12.25, "
                    + "0.01, 1102.5, 945, 157.5, 0.1666, 1, 0.8, 8.9, 4.2, 11.7, 0.7, 12, 11.5, '向上', '2027-01-28', 57, "
                    + "NULL)");
            statement.executeUpdate("INSERT INTO holdings_snapshots VALUES ('2026-12-03', 'AAA', 90, 10.5, 12.5, "
                    + "0.02, 1125, 945, 180, 0.19, 1, 0.81, 8.88, 4.4, 11.72, 0.9, 12.1, 11.6, '不明', NULL, NULL, "
                    + "'無今日收盤')");
            statement.executeUpdate("INSERT INTO prices VALUES ('AAA', 13, '2026-12-04T00:59:00Z')");
        }
        List<List<Object>> snapshots = LedgerTestDatabases.dump(db()).get("holdings_snapshots");
        assertEquals(2, snapshots.size());

        importer(true).run();
        assertEquals(snapshots, LedgerTestDatabases.dump(db()).get("holdings_snapshots"));
        assertEquals(List.of(), LedgerTestDatabases.dump(db()).get("prices"));
        assertEquals("第二次", LedgerStore.read(db()).rows().get(LedgerTable.TRANSACTIONS).get(0).get(11));

        Path alone = Files.createDirectories(dir.resolve("alone")).resolve("backup.db");
        Files.copy(db().resolveSibling("portfolio-ledger.db.bak-20261205-100000"), alone);
        assertEquals(snapshots, LedgerTestDatabases.dump(alone).get("holdings_snapshots"));
        assertEquals(Set.of("portfolio-ledger.db", "portfolio-ledger.db.bak-20261205-100000"), files(db().getParent()));
    }
}
