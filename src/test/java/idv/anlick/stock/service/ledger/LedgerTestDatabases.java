package idv.anlick.stock.service.ledger;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 測試用的 SQLite 帳本（全部是虛構資料，建立在測試的暫存資料夾）：規格 2a 的「範例帳本」、階段 1 的格式、其他版本。
 */
public final class LedgerTestDatabases {

    public static final Clock IMPORT_CLOCK = Clock.fixed(Instant.parse("2026-12-03T01:15:30Z"), ZoneOffset.UTC);
    public static final String PRICE_TIME = "2026-12-04T00:59:00Z";

    private LedgerTestDatabases() {
    }

    /**
     * 範例帳本：共同範例帳本加上三筆每日總資產，第 2 筆交易的 Order ID 是文字 00123；經過匯入後改回版本 3
     * （規格階段 4 的共同測試資料：WAL、revision 0、沒有 web_edited_at、沒有 parallel_checks 表），prices 表是
     * AAA = 13、BBB = 20，更新時間都是 {@link #PRICE_TIME}。
     */
    public static Path sample(Path dir) throws Exception {
        XSSFWorkbook workbook = LedgerFixtures.common();
        LedgerFixtures.addDailyAssets(workbook);
        LedgerFixtures.input(workbook, LedgerFixtures.TX, "M7", "00123");
        Files.createDirectories(dir.resolve("source"));
        Path source = LedgerFixtures.save(workbook, dir.resolve("source/portfolio-now.xlsx"));
        Path db = dir.resolve("data/portfolio-ledger.db");
        LedgerImporter.Completed completed = new LedgerImporter(source.toString(), db.toString(), false,
                dir.resolve("import-reports"), IMPORT_CLOCK).run();
        if (!completed.result().isClean()) {
            throw new IllegalStateException("範例帳本匯入後核對不一致");
        }
        toVersion3(db);
        execute(db, "INSERT INTO prices VALUES ('AAA', 13, '" + PRICE_TIME + "'), ('BBB', 20, '" + PRICE_TIME + "')");
        return db;
    }

    /** 把資料庫檔複製到 target（建立資料夾）。 */
    public static Path copy(Path db, Path target) throws Exception {
        Files.createDirectories(target.getParent());
        return Files.copy(db, target, StandardCopyOption.REPLACE_EXISTING);
    }

    /** 改成階段 2b、3 的格式：版本 3、沒有 parallel_checks 表（WAL 不變）。 */
    public static void toVersion3(Path db) throws SQLException {
        execute(db, "DROP TABLE IF EXISTS parallel_checks", "PRAGMA user_version = 3");
    }

    /** 改成階段 1 的格式：版本 1、沒有 prices 與 holdings_snapshots 表、meta 沒有 revision、不是 WAL。 */
    public static void toVersion1(Path db) throws SQLException {
        toVersion2(db);
        execute(db, "DROP TABLE prices", "PRAGMA user_version = 1", "PRAGMA journal_mode = DELETE");
    }

    /** 改成階段 2a 的格式：版本 2、沒有 holdings_snapshots 表、meta 沒有 revision 與 web_edited_at（WAL 不變）。 */
    public static void toVersion2(Path db) throws SQLException {
        execute(db, "DROP TABLE holdings_snapshots", "DROP TABLE IF EXISTS parallel_checks",
                "DELETE FROM meta WHERE name IN ('revision', 'web_edited_at')",
                "PRAGMA user_version = 2");
    }

    /** 加上網頁記帳旗標（meta 的 web_edited_at）。 */
    public static void webEdited(Path db, String instant) throws SQLException {
        execute(db, "INSERT INTO meta VALUES ('web_edited_at', '" + instant + "') "
                + "ON CONFLICT (name) DO UPDATE SET value = excluded.value");
    }

    /** 改成不認得的版本，並改回一般的交易日誌（檔案只有一個，方便比對位元組）。 */
    public static void toVersion(Path db, int version) throws SQLException {
        execute(db, "PRAGMA user_version = " + version, "PRAGMA journal_mode = DELETE");
    }

    public static void execute(Path db, String... sql) throws SQLException {
        try (Connection connection = LedgerStore.open(db); Statement statement = connection.createStatement()) {
            for (String each : sql) {
                statement.execute(each);
            }
        }
    }

    /** 單一值的查詢，例如 PRAGMA journal_mode。 */
    public static Object query(Path db, String sql) throws SQLException {
        try (Connection connection = LedgerStore.open(db); Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            return result.next() ? result.getObject(1) : null;
        }
    }

    /** 全部資料表的全部內容（含型別），用來比對前後是否相同。 */
    public static Map<String, List<List<Object>>> dump(Path db) throws SQLException {
        Map<String, List<List<Object>>> tables = new LinkedHashMap<>();
        try (Connection connection = LedgerStore.openExisting(db); Statement statement = connection.createStatement()) {
            List<String> names = new ArrayList<>();
            try (ResultSet result = statement.executeQuery(
                    "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")) {
                while (result.next()) {
                    names.add(result.getString(1));
                }
            }
            for (String name : names) {
                List<List<Object>> rows = new ArrayList<>();
                try (ResultSet result = statement.executeQuery("SELECT * FROM " + name + " ORDER BY rowid")) {
                    ResultSetMetaData meta = result.getMetaData();
                    while (result.next()) {
                        List<Object> row = new ArrayList<>();
                        for (int c = 1; c <= meta.getColumnCount(); c++) {
                            row.add(result.getObject(c));
                        }
                        rows.add(row);
                    }
                }
                tables.put(name, rows);
            }
        }
        return tables;
    }

    /** prices 表：Ticker → [價格, 更新時間]。 */
    public static Map<String, List<Object>> prices(Path db) throws SQLException {
        Map<String, List<Object>> prices = new LinkedHashMap<>();
        for (List<Object> row : dump(db).getOrDefault("prices", List.of())) {
            prices.put((String) row.get(0), new ArrayList<>(row.subList(1, 3)));
        }
        return prices;
    }

    /** LedgerStore.read 讀回的輸入資料與 meta（交易、股票清單、設定、每日與每月總資產）。 */
    public static List<Object> inputs(Path db) throws SQLException {
        LedgerStore.Contents contents = LedgerStore.read(db);
        return List.of(contents.rows(), contents.meta());
    }
}
