package idv.anlick.stock.service.ledger;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.sqlite.SQLiteErrorCode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 主程式用的 SQLite 帳本存取：讀帳本給網頁（{@link LedgerApi}）與 {@code read-from=sqlite} 的排程（{@link #readPortfolio}）、
 * 網頁記帳與每日總資產自動記錄（{@link LedgerEditor}）、現價排程寫 prices 表、收盤後的持股快照寫 holdings_snapshots 表、
 * 並行期的每日比對寫 parallel_checks 表。
 * <ul>
 *   <li>每次讀或寫都開新連線、用完就關，啟動時不開（重新匯入時舊檔才能改名）。</li>
 *   <li>開檔不帶建立旗標：資料庫不存在時不會產生空檔，也不會建立資料夾。</li>
 *   <li>讀：只讀（query_only），不寫入、不升級版本、不切換 WAL。認得版本 1～4，版本 1 當作沒有現價，
 *       版本 1～3 當作沒有比對紀錄。</li>
 *   <li>寫（{@link #write}）：還不是 WAL 就切換；{@code BEGIN IMMEDIATE} 拿寫入鎖（別人正在寫時等 busy_timeout 5 秒）；
 *       遇到版本 1～3 在同一個交易裡補上缺的資料表並升到版本 4；任何一步失敗就 rollback。</li>
 *   <li>其他版本或不是 SQLite 檔：讀和寫都不碰檔案。</li>
 * </ul>
 */
@Component
public class LedgerDatabase {

    private static final Logger log = LoggerFactory.getLogger(LedgerDatabase.class);

    /** 一檔的現價；updatedAt 是報價時間，可以是 null。 */
    public record Price(double price, Instant updatedAt) {
    }

    /** prices 表的一列；價格與時間都可能是 NULL。 */
    record PriceRow(String ticker, Double price, String updatedAt) {
    }

    /** 同一個讀取交易讀到的內容；版本 1 的 prices 是空的，版本 1～3 的 checks 是空的。 */
    record Snapshot(LedgerStore.Contents contents, List<PriceRow> prices, List<LedgerComparison.Recorded> checks) {

        /** 代號（大寫、去空白）→ prices 表的一列。 */
        Map<String, PriceRow> priceRows() {
            Map<String, PriceRow> rows = new HashMap<>();
            for (PriceRow row : prices) {
                String key = LedgerData.tickerKey(row.ticker());
                if (key != null) {
                    rows.put(key, row);
                }
            }
            return rows;
        }

        /** 計算用的即時價格：代號（大寫、去空白）→ 有限的價格。 */
        Map<String, Double> live() {
            Map<String, Double> live = new HashMap<>();
            priceRows().forEach((key, row) -> {
                if (row.price() != null && Double.isFinite(row.price())) {
                    live.put(key, row.price());
                }
            });
            return live;
        }
    }

    /** 寫入交易裡要做的事；丟出例外就 rollback。 */
    @FunctionalInterface
    interface Work<T, E extends Exception> {
        T run(Connection connection) throws SQLException, LedgerDatabaseException, E;
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path file;

    public LedgerDatabase(@Value("${stock.ledger.db-file:./data/portfolio-ledger.db}") String file) {
        this.file = Path.of(file.strip()).toAbsolutePath().normalize();
    }

    public Path file() {
        return file;
    }

    /** 主程式開的每一個連線都經過這裡（測試會檢查連線的設定）。 */
    Connection connect() throws SQLException {
        return LedgerStore.openExisting(file);
    }

    Snapshot read() throws LedgerDatabaseException {
        requireFile();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA query_only = 1");
            // 同一個快照：讀到一半有人寫入，也不會前後不一致
            statement.execute("BEGIN");
            int version = LedgerStore.version(connection);
            requireKnown(version, "讀取");
            Snapshot snapshot = snapshot(connection, version);
            statement.execute("COMMIT");
            return snapshot;
        } catch (SQLException e) {
            throw failure(e, "讀取");
        } catch (RuntimeException e) {
            throw unreadable(e);
        }
    }

    /** 這個連線目前看到的輸入資料、meta、prices 表與每日比對紀錄。 */
    static Snapshot snapshot(Connection connection, int version) throws SQLException {
        LedgerStore.Contents contents = LedgerStore.read(connection);
        List<PriceRow> prices = version >= LedgerStore.VERSION_WITH_PRICES ? prices(connection) : List.of();
        List<LedgerComparison.Recorded> checks = version >= LedgerStore.VERSION ? checks(connection) : List.of();
        return new Snapshot(contents, prices, checks);
    }

    /**
     * 資料庫那一邊（規格階段 4 第 2.1 節）：和 {@code GET /api/ledger} 相同的唯讀快照與計算。不寫入、不升級版本。
     *
     * @throws LedgerDatabaseException 資料庫不存在、版本不認得、不是 SQLite 檔、等鎖逾時、內容讀不懂
     */
    public LedgerPortfolio readPortfolio() throws LedgerDatabaseException {
        Snapshot snapshot = read();
        try {
            return LedgerPortfolio.of(snapshot, LedgerCalculator.calculate(
                    LedgerData.of(snapshot.contents().rows()), snapshot.live()));
        } catch (RuntimeException e) {
            throw unreadable(e);
        }
    }

    /**
     * 在一個寫入交易裡做 work，成功才 commit。版本 1～3 先在同一個交易裡升到 4，所以 work 看到的一定是版本 4。
     * 資料庫不存在、版本不認得、不是 SQLite 檔、等鎖超過 5 秒時丟出 {@link LedgerDatabaseException}，檔案不動。
     */
    <T, E extends Exception> T write(Work<T, E> work) throws LedgerDatabaseException, E {
        requireFile();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            // 不認得的版本或不是 SQLite 檔：不切換 WAL、不寫入，檔案完全不動
            requireKnown(LedgerStore.version(connection), "寫入");
            useWal(statement);
            // 一開始就拿寫入鎖：別人正在寫時在這裡等（busy_timeout），不會讀到一半才失敗
            statement.execute("BEGIN IMMEDIATE");
            try {
                int version = LedgerStore.version(connection);
                requireKnown(version, "寫入");
                LedgerStore.upgrade(connection, version);
                T result = work.run(connection);
                statement.execute("COMMIT");
                return result;
            } catch (Exception e) {
                rollback(statement);
                throw e;
            }
        } catch (SQLException e) {
            throw failure(e, "寫入");
        }
    }

    /**
     * 把這一輪的現價寫進 prices 表（新增或更新），一輪在一個交易裡完成。沒有放進來的代號不動，不刪除任何列。
     *
     * @param prices 代號（大寫、去頭尾空白）→ 現價；只放有效報價
     */
    public void writePrices(Map<String, Price> prices) throws LedgerDatabaseException {
        this.<Void, RuntimeException>write(connection -> {
            upsert(connection, prices);
            return null;
        });
    }

    /**
     * 收盤後的持股快照：先刪掉這一天的列再寫入（同一天重跑會取代），其他日期不動。不改 revision 與 web_edited_at。
     *
     * @param rows 每一列 22 個值，順序同 {@link LedgerStore#SNAPSHOT_COLUMNS}；LocalDate 存成 yyyy-MM-dd，
     *             數字（BigDecimal、long…）存成 REAL，文字照存，null 存 NULL
     */
    public void writeHoldingsSnapshot(LocalDate date, List<List<Object>> rows) throws LedgerDatabaseException {
        List<List<Object>> values = new ArrayList<>();
        for (List<Object> row : rows) {
            if (row.size() != LedgerStore.SNAPSHOT_COLUMNS.size()) {
                throw new IllegalArgumentException("A holdings snapshot row has " + row.size() + " values");
            }
            values.add(row.stream().map(LedgerDatabase::snapshotValue).toList());
        }
        this.<Void, RuntimeException>write(connection -> {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM holdings_snapshots WHERE snapshot_date = ?")) {
                delete.setString(1, date.toString());
                delete.executeUpdate();
            }
            LedgerStore.insertSnapshots(connection, values);
            return null;
        });
    }

    private static Object snapshotValue(Object value) {
        if (value == null || value instanceof String) {
            return value;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        // LocalDate 是 yyyy-MM-dd
        return value.toString();
    }

    /**
     * 並行期的每日比對（規格階段 4 第 3.2 節）：寫進 parallel_checks，同一天已經有就取代那一列。不改 revision 與
     * web_edited_at，不備份。
     *
     * @param workbookModified xlsx 的存檔時間；讀不到是 null
     * @param items            不一致的項目（一致時是空的）
     * @return 寫入後的連續一致次數（同一個寫入交易裡算）
     */
    public int writeCheck(LocalDate date, Instant checkedAt, Instant workbookModified, List<String> items)
            throws LedgerDatabaseException {
        String json;
        try {
            json = JSON.writeValueAsString(items);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot write the comparison items as JSON", e);
        }
        return this.<Integer, RuntimeException>write(connection -> {
            try (PreparedStatement upsert = connection.prepareStatement("INSERT INTO parallel_checks ("
                    + String.join(", ", LedgerStore.CHECK_COLUMNS) + ") VALUES (?, ?, ?, ?, ?) "
                    + "ON CONFLICT (check_date) DO UPDATE SET checked_at = excluded.checked_at, "
                    + "workbook_modified = excluded.workbook_modified, differences = excluded.differences, "
                    + "items = excluded.items")) {
                upsert.setString(1, date.toString());
                upsert.setString(2, checkedAt.toString());
                upsert.setString(3, workbookModified == null ? null : workbookModified.toString());
                upsert.setInt(4, items.size());
                upsert.setString(5, json);
                upsert.executeUpdate();
            }
            return LedgerComparison.streak(checks(connection));
        });
    }

    /** 每日比對紀錄的日期與項數。 */
    private static List<LedgerComparison.Recorded> checks(Connection connection) throws SQLException {
        List<LedgerComparison.Recorded> rows = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT check_date, differences FROM parallel_checks ORDER BY check_date")) {
            while (result.next()) {
                rows.add(new LedgerComparison.Recorded(LocalDate.parse(result.getString(1)), result.getInt(2)));
            }
        }
        return rows;
    }

    /**
     * 把目前的資料庫用 SQLite 的一致性備份（VACUUM INTO）寫成 target 這個單一檔案；target 不能已經存在。
     * 資料庫不存在或版本不認得時丟出 {@link LedgerDatabaseException}，不產生 target；VACUUM 失敗丟出 SQLException。
     */
    void copyTo(Path target) throws LedgerDatabaseException, SQLException {
        requireFile();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            requireKnown(LedgerStore.version(connection), "備份");
            try (PreparedStatement vacuum = connection.prepareStatement("VACUUM INTO ?")) {
                vacuum.setString(1, target.toAbsolutePath().toString());
                vacuum.execute();
            }
        } catch (SQLException e) {
            int code = e.getErrorCode();
            if (code == SQLiteErrorCode.SQLITE_NOTADB.code || code == SQLiteErrorCode.SQLITE_CORRUPT.code
                    || (code == SQLiteErrorCode.SQLITE_CANTOPEN.code && !Files.exists(file))) {
                throw failure(e, "備份");
            }
            throw e;
        }
    }

    /** 資料庫存在而且是認得的版本；不寫入（備份前先確認，不認得的資料庫連備份資料夾都不建立）。 */
    void requireUsable() throws LedgerDatabaseException {
        requireFile();
        try (Connection connection = connect()) {
            requireKnown(LedgerStore.version(connection), "寫入");
        } catch (SQLException e) {
            throw failure(e, "寫入");
        }
    }

    void requireFile() throws LedgerDatabaseException {
        if (!Files.exists(file)) {
            throw missing();
        }
    }

    private LedgerDatabaseException missing() {
        return new LedgerDatabaseException("找不到資料庫：" + file
                + "。請先執行 ledger-import.bat 匯入 portfolio-now.xlsx（見 TRADING_GUIDE §2.12）", true);
    }

    private void requireKnown(int version, String action) throws LedgerDatabaseException {
        if (!LedgerStore.isKnownVersion(version)) {
            throw new LedgerDatabaseException("無法" + action + "資料庫：版本是 " + version + "，這個程式只認得版本 "
                    + LedgerStore.VERSION_WITHOUT_PRICES + "～" + LedgerStore.VERSION + "：" + file, false);
        }
    }

    /** 例如日期格式不對；例外的訊息可能帶有內容，只寫類別。 */
    LedgerDatabaseException unreadable(RuntimeException e) {
        return new LedgerDatabaseException("無法讀取資料庫：內容讀不懂（" + e.getClass().getSimpleName() + "）：" + file,
                false);
    }

    LedgerDatabaseException failure(SQLException e, String action) {
        int code = e.getErrorCode();
        if (code == SQLiteErrorCode.SQLITE_CANTOPEN.code && !Files.exists(file)) {
            // 重新匯入換檔的瞬間
            return missing();
        }
        String reason;
        if (code == SQLiteErrorCode.SQLITE_NOTADB.code || code == SQLiteErrorCode.SQLITE_CORRUPT.code) {
            reason = "檔案不是 SQLite 資料庫，或已經損壞";
        } else if (code == SQLiteErrorCode.SQLITE_BUSY.code || code == SQLiteErrorCode.SQLITE_LOCKED.code) {
            reason = "其他程式正在使用，等了 " + LedgerStore.BUSY_TIMEOUT_MS / 1000 + " 秒仍然不行";
        } else {
            reason = e.getMessage();
        }
        return new LedgerDatabaseException("無法" + action + "資料庫：" + reason + "：" + file, false);
    }

    /** 還不是 WAL 就切換；切換不了（例如其他連線正在讀）就算了，下一次寫入再試，不影響這次寫入。 */
    private void useWal(Statement statement) {
        try {
            try (ResultSet mode = statement.executeQuery("PRAGMA journal_mode")) {
                if (mode.next() && "wal".equalsIgnoreCase(mode.getString(1))) {
                    return;
                }
            }
            try (ResultSet mode = statement.executeQuery("PRAGMA journal_mode = WAL")) {
                if (!mode.next() || !"wal".equalsIgnoreCase(mode.getString(1))) {
                    log.debug("Ledger database is not WAL yet; the next write retries: {}", file);
                }
            }
        } catch (SQLException e) {
            log.debug("Cannot switch the ledger database to WAL yet; the next write retries: {}: {}", file,
                    e.getMessage());
        }
    }

    private static void upsert(Connection connection, Map<String, Price> prices) throws SQLException {
        try (PreparedStatement upsert = connection.prepareStatement(
                "INSERT INTO prices (ticker, price, updated_at) VALUES (?, ?, ?) "
                        + "ON CONFLICT (ticker) DO UPDATE SET price = excluded.price, updated_at = excluded.updated_at")) {
            for (Map.Entry<String, Price> entry : prices.entrySet()) {
                String ticker = LedgerData.tickerKey(entry.getKey());
                Price price = entry.getValue();
                if (ticker == null || price == null || !(price.price() > 0) || Double.isInfinite(price.price())) {
                    continue;
                }
                upsert.setString(1, ticker);
                upsert.setDouble(2, price.price());
                upsert.setString(3, price.updatedAt() == null ? null : price.updatedAt().toString());
                upsert.executeUpdate();
            }
        }
    }

    private static List<PriceRow> prices(Connection connection) throws SQLException {
        List<PriceRow> rows = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT ticker, price, updated_at FROM prices ORDER BY ticker")) {
            while (result.next()) {
                Object price = result.getObject(2);
                rows.add(new PriceRow(result.getString(1), price instanceof Number number ? number.doubleValue() : null,
                        result.getString(3)));
            }
        }
        return rows;
    }

    private static void rollback(Statement statement) {
        try {
            statement.execute("ROLLBACK");
        } catch (SQLException ignored) {
            // 交易已經結束；關閉連線時也會放棄沒有 commit 的內容
        }
    }
}
