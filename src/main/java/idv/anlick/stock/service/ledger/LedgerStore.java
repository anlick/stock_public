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
import java.util.stream.IntStream;

/**
 * SQLite 帳本：建表、寫入、讀回。數字存 REAL（原本的 double），空白存 NULL，日期存 yyyy-MM-dd，月份存 yyyy-MM。
 * 每次都開新連線、用完就關。每個連線都設 busy_timeout（等別的連線放開鎖，最多 5 秒）；匯入建立的資料庫就是 WAL，
 * 主程式第一次寫入時再把階段 1 建立的資料庫切成 WAL（{@link LedgerDatabase}）。
 * <p>
 * 版本（PRAGMA user_version）：1 = 階段 1，沒有 prices 表；2 = 多了 prices 表（現價，每檔一列）；
 * 3 = 多了 holdings_snapshots 表（每日持股快照）與 meta 的 revision（每次帳本資料寫入加 1）、
 * web_edited_at（最後一次網頁記帳的時間，沒在網頁記過帳就沒有）。
 */
final class LedgerStore {

    static final int VERSION = 3;
    /** 階段 2a 建立的版本，沒有 holdings_snapshots 表與 meta 的 revision。 */
    static final int VERSION_WITH_PRICES = 2;
    /** 階段 1 建立的版本，沒有 prices 表。 */
    static final int VERSION_WITHOUT_PRICES = 1;
    static final int BUSY_TIMEOUT_MS = 5000;
    static final String CREATE_PRICES = "CREATE TABLE prices (ticker TEXT PRIMARY KEY, price REAL, updated_at TEXT)";
    static final String REVISION = "revision";
    static final String WEB_EDITED_AT = "web_edited_at";

    /**
     * 持股快照的欄位，順序和持股快照 Excel 的「持股」工作表相同（日期、代號、持有股數 … 備註，共 22 欄）。
     * 數字存 REAL，空白存 NULL，日期存 yyyy-MM-dd；主鍵（日期、代號）。
     */
    static final List<String> SNAPSHOT_COLUMNS = List.of("snapshot_date", "ticker", "shares", "average_cost",
            "close", "day_change", "market_value", "cost_basis", "unrealized", "return_rate", "weight", "atr",
            "stop_line", "stop_distance_atr", "take_profit_line", "take_profit_distance_atr", "ma20", "ma50",
            "trend", "next_earnings", "earnings_days", "note");
    private static final List<String> SNAPSHOT_TEXT = List.of("snapshot_date", "ticker", "trend", "next_earnings",
            "note");
    static final String CREATE_HOLDINGS_SNAPSHOTS = "CREATE TABLE holdings_snapshots ("
            + SNAPSHOT_COLUMNS.stream().map(column -> column + (SNAPSHOT_TEXT.contains(column) ? " TEXT" : " REAL"))
            .collect(Collectors.joining(", "))
            + ", PRIMARY KEY (snapshot_date, ticker))";

    /**
     * @param sourceFile  來源活頁簿的檔名（不含路徑）
     * @param revision    帳本資料的版本號；版本 1、2 的資料庫沒有，當作 0
     * @param webEditedAt 最後一次網頁記帳的時間；沒有是 null
     */
    record Meta(Instant importedAt, String sourceFile, Instant sourceModified, long revision, Instant webEditedAt) {

        Meta(Instant importedAt, String sourceFile, Instant sourceModified) {
            this(importedAt, sourceFile, sourceModified, 0, null);
        }

        /** 網頁記帳旗標：在網頁記過帳。 */
        boolean webEdited() {
            return webEditedAt != null;
        }
    }

    /**
     * @param seqs 每一列的 seq，和 rows 同順序
     */
    record Contents(Map<LedgerTable, List<List<Object>>> rows, Meta meta, Map<LedgerTable, List<Integer>> seqs) {

        /** seq 依序是 1、2、3…（匯入時）。 */
        Contents(Map<LedgerTable, List<List<Object>>> rows, Meta meta) {
            this(rows, meta, sequential(rows));
        }

        private static Map<LedgerTable, List<Integer>> sequential(Map<LedgerTable, List<List<Object>>> rows) {
            Map<LedgerTable, List<Integer>> seqs = new EnumMap<>(LedgerTable.class);
            rows.forEach((table, list) -> seqs.put(table, IntStream.rangeClosed(1, list.size()).boxed().toList()));
            return seqs;
        }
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
        return version == VERSION || version == VERSION_WITH_PRICES || version == VERSION_WITHOUT_PRICES;
    }

    /**
     * 版本 1、2 升到 3：補上缺的資料表、改版本號，其他資料表與 meta 不動（沒有 revision 鍵就當作 0）。
     * 呼叫端在寫入交易裡呼叫；版本 3 什麼都不做。
     */
    static void upgrade(Connection connection, int version) throws SQLException {
        if (version == VERSION) {
            return;
        }
        try (Statement statement = connection.createStatement()) {
            if (version == VERSION_WITHOUT_PRICES) {
                statement.executeUpdate(CREATE_PRICES);
            }
            statement.executeUpdate(CREATE_HOLDINGS_SNAPSHOTS);
            statement.execute("PRAGMA user_version = " + VERSION);
        }
    }

    /** 建立新的資料庫檔（WAL、版本 3、prices 與 holdings_snapshots 是空的）並寫入全部資料；呼叫端保證檔案還不存在。 */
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
            statement.executeUpdate(CREATE_HOLDINGS_SNAPSHOTS);
            statement.executeUpdate("CREATE TABLE meta (name TEXT PRIMARY KEY, value TEXT)");
            Meta meta = contents.meta();
            setMeta(connection, "imported_at", meta.importedAt().toString());
            setMeta(connection, "source_file", meta.sourceFile());
            setMeta(connection, "source_modified", meta.sourceModified().toString());
            setMeta(connection, REVISION, Long.toString(meta.revision()));
            if (meta.webEditedAt() != null) {
                setMeta(connection, WEB_EDITED_AT, meta.webEditedAt().toString());
            }
            statement.execute("PRAGMA user_version = " + VERSION);
            connection.commit();
        }
    }

    /** 新增或更新 meta 的一個鍵。 */
    static void setMeta(Connection connection, String name, String value) throws SQLException {
        try (PreparedStatement upsert = connection.prepareStatement("INSERT INTO meta (name, value) VALUES (?, ?) "
                + "ON CONFLICT (name) DO UPDATE SET value = excluded.value")) {
            upsert.setString(1, name);
            upsert.setString(2, value);
            upsert.executeUpdate();
        }
    }

    /** 整個資料表換成 rows，seq 重新編成 1、2、3…（列的順序就是 seq 的順序）。呼叫端在寫入交易裡呼叫。 */
    static void replace(Connection connection, LedgerTable table, List<List<Object>> rows) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM " + table.tableName());
        }
        insert(connection, table, rows);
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

    /** 讀回輸入資料與 meta（版本 1～3）。 */
    static Contents read(Path file) throws SQLException {
        try (Connection connection = openExisting(file)) {
            if (!isKnownVersion(version(connection))) {
                throw new SQLException("Unexpected ledger version");
            }
            return read(connection);
        }
    }

    /** 讀回輸入資料、seq 與 meta；不檢查版本，呼叫端先檢查。 */
    static Contents read(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            Map<LedgerTable, List<List<Object>>> rows = new EnumMap<>(LedgerTable.class);
            Map<LedgerTable, List<Integer>> seqs = new EnumMap<>(LedgerTable.class);
            for (LedgerTable table : LedgerTable.values()) {
                List<List<Object>> values = new ArrayList<>();
                List<Integer> numbers = new ArrayList<>();
                String columns = table.fields().stream().map(Field::column).collect(Collectors.joining(", "));
                try (ResultSet result = statement.executeQuery(
                        "SELECT " + columns + ", seq FROM " + table.tableName() + " ORDER BY seq")) {
                    while (result.next()) {
                        values.add(row(table, result));
                        numbers.add(result.getInt(table.fields().size() + 1));
                    }
                }
                rows.put(table, values);
                seqs.put(table, numbers);
            }
            Map<String, String> meta = new HashMap<>();
            try (ResultSet result = statement.executeQuery("SELECT name, value FROM meta")) {
                while (result.next()) {
                    meta.put(result.getString(1), result.getString(2));
                }
            }
            String revision = meta.get(REVISION);
            String webEditedAt = meta.get(WEB_EDITED_AT);
            return new Contents(rows, new Meta(Instant.parse(meta.get("imported_at")), meta.get("source_file"),
                    Instant.parse(meta.get("source_modified")), revision == null ? 0 : Long.parseLong(revision.strip()),
                    webEditedAt == null ? null : Instant.parse(webEditedAt.strip())), seqs);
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

    /** 持股快照的全部列，原樣（REAL、TEXT、NULL）依日期、代號排列；重新匯入時帶到新資料庫。 */
    static List<List<Object>> readSnapshots(Connection connection) throws SQLException {
        List<List<Object>> rows = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT " + String.join(", ", SNAPSHOT_COLUMNS)
                     + " FROM holdings_snapshots ORDER BY snapshot_date, ticker")) {
            while (result.next()) {
                List<Object> row = new ArrayList<>();
                for (int i = 1; i <= SNAPSHOT_COLUMNS.size(); i++) {
                    row.add(result.getObject(i));
                }
                rows.add(row);
            }
        }
        return rows;
    }

    /** 新增持股快照的列；值已經是資料庫的型別（Double、String、null），原樣寫入。 */
    static void insertSnapshots(Connection connection, List<List<Object>> rows) throws SQLException {
        String marks = String.join(", ", Collections.nCopies(SNAPSHOT_COLUMNS.size(), "?"));
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO holdings_snapshots ("
                + String.join(", ", SNAPSHOT_COLUMNS) + ") VALUES (" + marks + ")")) {
            for (List<Object> row : rows) {
                for (int i = 0; i < SNAPSHOT_COLUMNS.size(); i++) {
                    insert.setObject(i + 1, row.get(i));
                }
                insert.executeUpdate();
            }
        }
    }
}
