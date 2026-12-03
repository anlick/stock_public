package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerTable.Field;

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
 * 每次都開新連線、用完就關。WAL 與逾時等待等主程式開始寫入時（階段 2）才設定。
 */
final class LedgerStore {

    static final int VERSION = 1;

    /**
     * @param sourceFile 來源活頁簿的檔名（不含路徑）
     */
    record Meta(Instant importedAt, String sourceFile, Instant sourceModified) {
    }

    record Contents(Map<LedgerTable, List<List<Object>>> rows, Meta meta) {
    }

    private LedgerStore() {
    }

    static Connection open(Path file) throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
    }

    /** 建立新的資料庫檔並寫入全部資料；呼叫端保證檔案還不存在。 */
    static void create(Path file, Contents contents) throws SQLException {
        try (Connection connection = open(file); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            for (LedgerTable table : LedgerTable.values()) {
                statement.executeUpdate("CREATE TABLE " + table.tableName() + " (seq INTEGER PRIMARY KEY, "
                        + table.fields().stream().map(field -> (field.column() + " " + field.kind().affinity()).strip())
                        .collect(Collectors.joining(", ")) + ")");
                insert(connection, table, contents.rows().get(table));
            }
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

    static Contents read(Path file) throws SQLException {
        try (Connection connection = open(file); Statement statement = connection.createStatement()) {
            try (ResultSet version = statement.executeQuery("PRAGMA user_version")) {
                if (!version.next() || version.getInt(1) != VERSION) {
                    throw new SQLException("Unexpected ledger version");
                }
            }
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
