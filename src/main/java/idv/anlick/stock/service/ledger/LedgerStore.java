package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerTable.Field;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * SQLite 帳本：建表、寫入、讀回。數字存 REAL（原本的 double），空白存 NULL，日期存 yyyy-MM-dd，月份存 yyyy-MM。
 * 每次都開新連線、用完就關。每個連線都設 busy_timeout（等別的連線放開鎖，最多 5 秒）；匯入建立的資料庫就是 WAL，
 * 主程式第一次寫入時再把階段 1 建立的資料庫切成 WAL（{@link LedgerDatabase}）。
 * <p>
 * 版本（PRAGMA user_version）：1 = 階段 1，沒有 prices 表；2 = 多了 prices 表（現價，每檔一列）。
 */
final class LedgerStore {

    static final int VERSION = 2;
    /** 階段 1 建立的版本，沒有 prices 表。 */
    static final int VERSION_WITHOUT_PRICES = 1;
    static final int BUSY_TIMEOUT_MS = 5000;
    static final String CREATE_PRICES = "CREATE TABLE prices (ticker TEXT PRIMARY KEY, price REAL, updated_at TEXT)";

    /**
     * @param sourceFile 來源活頁簿的檔名（不含路徑）
     */
    record Meta(Instant importedAt, String sourceFile, Instant sourceModified) {
    }

    record Contents(Map<LedgerTable, List<List<Object>>> rows, Meta meta) {
    }

    private LedgerStore() {
    }

    /** 匯入工具用：檔案不存在時會建立。 */
    static Connection open(Path file) throws SQLException {
        return connect(file, new SQLiteConfig());
    }

    /** 主程式用：不帶建立旗標，檔案不存在（例如重新匯入換檔的瞬間）就失敗，不會產生空的資料庫。 */
    static Connection openExisting(Path file) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.resetOpenMode(SQLiteOpenMode.CREATE);
        return connect(file, config);
    }

    private static Connection connect(Path file, SQLiteConfig config) throws SQLException {
        config.setBusyTimeout(BUSY_TIMEOUT_MS);
        return DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath(), config.toProperties());
    }

    static int version(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet version = statement.executeQuery("PRAGMA user_version")) {
            return version.next() ? version.getInt(1) : 0;
        }
    }

    static boolean isKnownVersion(int version) {
        return version == VERSION || version == VERSION_WITHOUT_PRICES;
    }

    /** 建立新的資料庫檔（WAL、版本 2、prices 表是空的）並寫入全部資料；呼叫端保證檔案還不存在。 */
    static void create(Path file, Contents contents) throws SQLException {
        try (Connection connection = open(file); Statement statement = connection.createStatement()) {
            // 只能在交易外切換；記在檔案裡，之後的連線都是 WAL
            statement.execute("PRAGMA journal_mode = WAL");
            connection.setAutoCommit(false);
            for (LedgerTable table : LedgerTable.values()) {
                statement.executeUpdate("CREATE TABLE " + table.tableName() + " (seq INTEGER PRIMARY KEY, "
                        + table.fields().stream().map(field -> (field.column() + " " + field.kind().affinity()).strip())
                        .collect(Collectors.joining(", ")) + ")");
                insert(connection, table, contents.rows().get(table));
            }
            statement.executeUpdate(CREATE_PRICES);
            statement.executeUpdate("CREATE TABLE meta (name TEXT PRIMARY KEY, value TEXT)");
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO meta VALUES (?, ?)")) {
                Meta meta = contents.meta();
                for (String[] pair : new String[][]{{"imported_at", meta.importedAt().toString()},
                        {"source_file", meta.sourceFile()}, {"source_modified", meta.sourceModified().toString()}}) {
                    insert.setString(1, pair[0]);
                    insert.setString(2, pair[1]);
                    insert.executeUpdate();
                }
            }
            statement.execute("PRAGMA user_version = " + VERSION);
            connection.commit();
        }
    }

    private static void insert(Connection connection, LedgerTable table, List<List<Object>> rows)
            throws SQLException {
        String marks = String.join(", ", Collections.nCopies(table.fields().size() + 1, "?"));
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO " + table.tableName() + " VALUES (" + marks + ")")) {
            int seq = 1;
            for (List<Object> row : rows) {
                insert.setInt(1, seq++);
                for (int i = 0; i < row.size(); i++) {
                    Object value = row.get(i);
                    if (value == null) {
                        insert.setObject(i + 2, null);
                    } else if (value instanceof Double number) {
                        insert.setDouble(i + 2, number);
                    } else {
                        // LocalDate 是 yyyy-MM-dd，YearMonth 是 yyyy-MM
                        insert.setString(i + 2, value.toString());
                    }
                }
                insert.executeUpdate();
            }
        }
    }

    /** 讀回輸入資料與 meta（版本 1 或 2）。 */
    static Contents read(Path file) throws SQLException {
        try (Connection connection = openExisting(file)) {
            if (!isKnownVersion(version(connection))) {
                throw new SQLException("Unexpected ledger version");
            }
            return read(connection);
        }
    }

    /** 讀回輸入資料與 meta；不檢查版本，呼叫端先檢查。 */
    static Contents read(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            Map<LedgerTable, List<List<Object>>> rows = new EnumMap<>(LedgerTable.class);
            for (LedgerTable table : LedgerTable.values()) {
                List<List<Object>> values = new ArrayList<>();
                String columns = table.fields().stream().map(Field::column).collect(Collectors.joining(", "));
                try (ResultSet result = statement.executeQuery(
                        "SELECT " + columns + " FROM " + table.tableName() + " ORDER BY seq")) {
                    while (result.next()) {
                        values.add(row(table, result));
                    }
                }
                rows.put(table, values);
            }
            Map<String, String> meta = new HashMap<>();
            try (ResultSet result = statement.executeQuery("SELECT name, value FROM meta")) {
                while (result.next()) {
                    meta.put(result.getString(1), result.getString(2));
                }
            }
            return new Contents(rows, new Meta(Instant.parse(meta.get("imported_at")), meta.get("source_file"),
                    Instant.parse(meta.get("source_modified"))));
        }
    }

    private static List<Object> row(LedgerTable table, ResultSet result) throws SQLException {
        List<Object> row = new ArrayList<>();
        for (int i = 0; i < table.fields().size(); i++) {
            Object value = result.getObject(i + 1);
            Object converted = value;
            if (value != null) {
                converted = switch (table.fields().get(i).kind()) {
                    case DATE -> LocalDate.parse((String) value);
                    case MONTH -> YearMonth.parse((String) value);
                    case NUMBER -> ((Number) value).doubleValue();
                    case TEXT -> value;
                    case ANY -> value instanceof Number number ? (Object) number.doubleValue() : value;
                };
            }
            row.add(converted);
        }
        // 一般設定裡只有績效起始月份是日期，資料庫裡存成 yyyy-MM-dd 文字
        if (table == LedgerTable.SETTINGS && row.get(0) != null
                && row.get(0).toString().contains(LedgerData.START_MONTH) && row.get(1) instanceof String text) {
            row.set(1, LocalDate.parse(text));
        }
        return row;
    }
}
