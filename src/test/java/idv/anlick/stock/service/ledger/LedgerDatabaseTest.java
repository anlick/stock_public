package idv.anlick.stock.service.ledger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 資料庫的連線設定：WAL、版本 3、逾時等待、不建立資料庫（規格 2a AC-14 與第 1 節）。全部是虛構資料。 */
class LedgerDatabaseTest {

    @TempDir
    Path dir;

    private static String pragma(Connection connection, String name) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("PRAGMA " + name)) {
            return result.next() ? result.getString(1) : null;
        }
    }

    @Test
    @DisplayName("AC-14：匯入建立的資料庫是 WAL、版本 4（階段 4）、prices 表存在而且是空的；匯入完沒有留下 -wal、-shm")
    void importCreatesWalVersion2() throws Exception {
        Path source = LedgerFixtures.save(LedgerFixtures.common(), dir.resolve("portfolio-now.xlsx"));
        Path db = dir.resolve("data/portfolio-ledger.db");
        new LedgerImporter(source.toString(), db.toString(), false, dir.resolve("reports"),
                LedgerTestDatabases.IMPORT_CLOCK).run();

        Set<String> names = new TreeSet<>();
        try (var files = Files.list(db.getParent())) {
            files.forEach(path -> names.add(path.getFileName().toString()));
        }
        assertEquals(Set.of("portfolio-ledger.db"), names);
        assertEquals("wal", LedgerTestDatabases.query(db, "PRAGMA journal_mode"));
        assertEquals(4, ((Number) LedgerTestDatabases.query(db, "PRAGMA user_version")).intValue());
        assertEquals(List.of(), LedgerTestDatabases.dump(db).get("prices"));
    }

    @Test
    @DisplayName("AC-14：每一種連線（匯入、資料介面、現價寫入）的 busy_timeout 都是 5000")
    void everyConnectionWaitsFiveSeconds() throws Exception {
        Path db = LedgerTestDatabases.sample(dir);
        try (Connection created = LedgerStore.open(dir.resolve("other.db"));
             Connection existing = LedgerStore.openExisting(db)) {
            assertEquals("5000", pragma(created, "busy_timeout"));
            assertEquals("5000", pragma(existing, "busy_timeout"));
        }

        List<String> seen = new ArrayList<>();
        LedgerDatabase database = new LedgerDatabase(db.toString()) {
            @Override
            Connection connect() throws SQLException {
                Connection connection = super.connect();
                seen.add(pragma(connection, "busy_timeout"));
                return connection;
            }
        };
        database.read();
        database.writePrices(Map.of("CCC", new LedgerDatabase.Price(7, null)));
        assertEquals(List.of("5000", "5000"), seen);
    }

    @Test
    @DisplayName("第 1 節：主程式開資料庫不帶建立旗標，檔案不存在就失敗，不會產生空檔或資料夾")
    void neverCreatesADatabase() throws Exception {
        Path missing = dir.resolve("data/portfolio-ledger.db");
        assertThrows(SQLException.class, () -> {
            try (Connection connection = LedgerStore.openExisting(missing)) {
                pragma(connection, "user_version");
            }
        });
        assertFalse(Files.exists(dir.resolve("data")));

        Files.createDirectories(missing.getParent());
        assertThrows(SQLException.class, () -> {
            try (Connection connection = LedgerStore.openExisting(missing)) {
                pragma(connection, "user_version");
            }
        });
        assertFalse(Files.exists(missing));

        LedgerDatabase database = new LedgerDatabase(missing.toString());
        assertEquals(true, assertThrows(LedgerDatabaseException.class, database::read).isMissing());
        assertEquals(true, assertThrows(LedgerDatabaseException.class,
                () -> database.writePrices(Map.of())).isMissing());
        assertFalse(Files.exists(missing));
    }
}
