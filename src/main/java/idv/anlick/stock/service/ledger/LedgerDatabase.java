package idv.anlick.stock.service.ledger;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 主程式用的 SQLite 帳本存取：讀帳本給網頁（{@link LedgerApi}）、把現價寫進 prices 表（現價排程）。
 * <ul>
 *   <li>每次讀或寫都開新連線、用完就關，啟動時不開（重新匯入時舊檔才能改名）。</li>
 *   <li>開檔不帶建立旗標：資料庫不存在時不會產生空檔，也不會建立資料夾。</li>
 *   <li>讀：只讀（query_only），不寫入、不升級版本、不切換 WAL。認得版本 1 與 2，版本 1 當作沒有現價。</li>
 *   <li>寫：只動 prices 表；遇到版本 1 在同一個交易裡補上 prices 表並升到版本 2，還不是 WAL 就切換。</li>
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

    /** 同一個讀取交易讀到的內容；版本 1 的 prices 是空的。 */
    record Snapshot(LedgerStore.Contents contents, List<PriceRow> prices) {
    }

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
            // 同一個快照：讀到一半有人寫入現價，也不會前後不一致
            statement.execute("BEGIN");
            int version = LedgerStore.version(connection);
            requireKnown(version, "讀取");
            LedgerStore.Contents contents = LedgerStore.read(connection);
            List<PriceRow> prices = version == LedgerStore.VERSION ? prices(statement) : List.of();
            statement.execute("COMMIT");
            return new Snapshot(contents, prices);
        } catch (SQLException e) {
            throw failure(e, "讀取");
        } catch (RuntimeException e) {
            // 例如日期格式不對；例外的訊息可能帶有內容，只寫類別
            throw new LedgerDatabaseException("無法讀取資料庫：內容讀不懂（" + e.getClass().getSimpleName() + "）：" + file,
                    false);
        }
    }

    /**
     * 把這一輪的現價寫進 prices 表（新增或更新），一輪在一個交易裡完成。沒有放進來的代號不動，不刪除任何列。
     *
     * @param prices 代號（大寫、去頭尾空白）→ 現價；只放有效報價
     */
    public void writePrices(Map<String, Price> prices) throws LedgerDatabaseException {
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
                if (version == LedgerStore.VERSION_WITHOUT_PRICES) {
                    statement.executeUpdate(LedgerStore.CREATE_PRICES);
                    statement.execute("PRAGMA user_version = " + LedgerStore.VERSION);
                }
                upsert(connection, prices);
                statement.execute("COMMIT");
            } catch (SQLException | LedgerDatabaseException | RuntimeException e) {
                rollback(statement);
                throw e;
            }
        } catch (SQLException e) {
            throw failure(e, "寫入");
        }
    }

    private void requireFile() throws LedgerDatabaseException {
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
                    + LedgerStore.VERSION_WITHOUT_PRICES + "、" + LedgerStore.VERSION + "：" + file, false);
        }
    }

    private LedgerDatabaseException failure(SQLException e, String action) {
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

    /** 還不是 WAL 就切換；切換不了（例如其他連線正在讀）就算了，下一輪再試，不影響寫入現價。 */
    private void useWal(Statement statement) {
        try {
            try (ResultSet mode = statement.executeQuery("PRAGMA journal_mode")) {
                if (mode.next() && "wal".equalsIgnoreCase(mode.getString(1))) {
                    return;
                }
            }
            try (ResultSet mode = statement.executeQuery("PRAGMA journal_mode = WAL")) {
                if (!mode.next() || !"wal".equalsIgnoreCase(mode.getString(1))) {
                    log.debug("Ledger database is not WAL yet; the next round retries: {}", file);
                }
            }
        } catch (SQLException e) {
            log.debug("Cannot switch the ledger database to WAL yet; the next round retries: {}: {}", file,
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

    private static List<PriceRow> prices(Statement statement) throws SQLException {
        List<PriceRow> rows = new ArrayList<>();
        try (ResultSet result = statement.executeQuery(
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
