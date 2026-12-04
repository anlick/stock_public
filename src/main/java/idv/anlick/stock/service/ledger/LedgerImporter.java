package idv.anlick.stock.service.ledger;

import org.sqlite.SQLiteErrorCode;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 匯入與核對的流程：讀活頁簿 → 寫進同資料夾的暫存資料庫 → 從資料庫讀回來核對 → 寫核對報表 → 換成正式檔名。
 * 任何一步出錯都不留下暫存檔（含 -wal、-shm）與這次的報表，原有的資料庫也不變。來源活頁簿只讀。
 * 取代舊資料庫時先把它的 -wal 寫回主檔；舊資料庫正在被其他連線使用就停止。
 * <p>
 * 舊資料庫有網頁記的帳（版本 3、4，meta 有 web_edited_at）或版本是這個工具不認得的（5 以上）就停止，不管
 * LEDGER_IMPORT_REPLACE 是什麼：開始讀活頁簿之前、換檔前（確認舊資料庫沒有在使用之後）各檢查一次。
 * 取代時把舊資料庫的持股快照（holdings_snapshots，版本 3、4）與每日比對紀錄（parallel_checks，版本 4）整個複製到
 * 新資料庫；prices 不帶。
 */
public class LedgerImporter {

    private static final DateTimeFormatter WEB_EDIT_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** @param counts 資料表名稱 → 匯入筆數 */
    public record Completed(Path dbFile, Path report, Map<String, Integer> counts, LedgerCheckResult result) {
    }

    private final String importFile;
    private final String dbFile;
    private final boolean replace;
    private final Path reportDir;
    private final Clock clock;

    public LedgerImporter(String importFile, String dbFile, boolean replace, Path reportDir, Clock clock) {
        this.importFile = importFile;
        this.dbFile = dbFile;
        this.replace = replace;
        this.reportDir = reportDir;
        this.clock = clock;
    }

    public Completed run() throws LedgerImportException, IOException, SQLException {
        Path source = path(importFile, "沒有指定要匯入的活頁簿（LEDGER_IMPORT_FILE）");
        Path target = path(dbFile, "沒有指定資料庫檔（LEDGER_DB_FILE）");
        if (!Files.isRegularFile(source)) {
            throw new LedgerImportException("找不到要匯入的活頁簿：" + source);
        }
        checkTarget(target);
        Instant now = clock.instant();
        Instant modified = Files.getLastModifiedTime(source).toInstant();
        try (LedgerWorkbook workbook = LedgerWorkbookReader.read(readSource(source))) {
            Files.createDirectories(target.getParent());
            // 檔名符合 .gitignore 的 *.db，萬一程式被強制中斷也不會被提交
            Path temp = target.resolveSibling("ledger-importing-" + UUID.randomUUID() + ".db");
            Path report = null;
            try {
                LedgerStore.create(temp, new LedgerStore.Contents(workbook.rows(),
                        new LedgerStore.Meta(now, source.getFileName().toString(), modified)));
                imported(temp);
                LedgerStore.Contents contents = LedgerStore.read(temp);
                LedgerCheckResult result = LedgerChecker.check(workbook, contents.rows());
                report = LedgerCheckReport.write(reportDir, now, target, contents, result);
                moveIntoPlace(temp, target, now);
                Map<String, Integer> counts = new LinkedHashMap<>();
                contents.rows().forEach((table, rows) -> counts.put(table.tableName(), rows.size()));
                return new Completed(target, report, counts, result);
            } catch (LedgerImportException | IOException | SQLException | RuntimeException e) {
                for (String suffix : new String[]{"", "-journal", "-wal", "-shm"}) {
                    Files.deleteIfExists(temp.resolveSibling(temp.getFileName() + suffix));
                }
                if (report != null) {
                    Files.deleteIfExists(report);
                }
                throw e;
            }
        }
    }

    private static Path path(String value, String whenBlank) throws LedgerImportException {
        if (value == null || value.isBlank()) {
            throw new LedgerImportException(whenBlank);
        }
        try {
            return Path.of(value.strip()).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw new LedgerImportException("路徑格式不對：" + value);
        }
    }

    private void checkTarget(Path target) throws LedgerImportException {
        if (!Files.exists(target)) {
            return;
        }
        refuse(inspect(target), target);
        if (!replace) {
            throw new LedgerImportException("資料庫已存在：" + target
                    + "（要整個換掉時設定 LEDGER_IMPORT_REPLACE=true，舊檔會先改名備份）");
        }
    }

    /** 來源檔讀不到（例如被其他程式鎖住）時，訊息要寫出是哪個檔。 */
    private static byte[] readSource(Path source) throws LedgerImportException {
        try {
            return Files.readAllBytes(source);
        } catch (IOException e) {
            throw new LedgerImportException("讀不到要匯入的活頁簿：" + source + "（" + e.getMessage()
                    + "）；如果有其他程式開著它，關閉後再試");
        }
    }

    /** 測試用：匯入之後、核對之前。 */
    void imported(Path temp) throws SQLException {
    }

    /** 換成正式檔名；取代時舊檔先改名備份，換檔失敗就改回來。 */
    private void moveIntoPlace(Path temp, Path target, Instant now)
            throws LedgerImportException, IOException, SQLException {
        checkTarget(target);
        Path backup = null;
        if (Files.exists(target)) {
            OldDatabase old = releaseOldDatabase(target);
            // 匯入期間剛好有人在網頁記帳：舊資料庫沒有在使用之後再檢查一次
            refuse(old, target);
            if (old != null && (!old.snapshots().isEmpty() || !old.checks().isEmpty())) {
                try (Connection connection = LedgerStore.openExisting(temp)) {
                    connection.setAutoCommit(false);
                    LedgerStore.insertSnapshots(connection, old.snapshots());
                    LedgerStore.insertChecks(connection, old.checks());
                    connection.commit();
                }
            }
            backup = backupFile(target, now);
            try {
                Files.move(target, backup);
            } catch (FileSystemException e) {
                // Windows 上其他程式開著檔案時不能改名（就是 FileSystemException 本身，不是找不到檔案等子類別）
                if (e.getClass() == FileSystemException.class) {
                    throw inUse(target);
                }
                throw e;
            }
        }
        try {
            move(temp, target);
        } catch (IOException | RuntimeException e) {
            if (backup != null) {
                Files.move(backup, target);
            }
            throw e;
        }
    }

    /**
     * 換檔前把舊資料庫 -wal 裡的內容全部寫回主檔（checkpoint），備份檔單獨開啟就有全部舊資料；
     * 關閉連線後 -wal 或 -shm 還在，表示還有其他連線開著（例如主程式正在寫現價），停止換檔。
     * 這樣換檔後，新資料庫旁邊也不會留著舊資料庫的 -wal、-shm。
     *
     * @return 同一個連線讀到的版本、網頁記帳旗標、持股快照與每日比對紀錄；不是 SQLite 檔時為 null
     */
    private static OldDatabase releaseOldDatabase(Path target) throws LedgerImportException {
        OldDatabase old = null;
        try (Connection connection = LedgerStore.openExisting(target);
             Statement statement = connection.createStatement()) {
            try (ResultSet result = statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                if (result.next() && result.getInt(1) != 0) {
                    throw inUse(target);
                }
            }
            old = describe(connection, target);
        } catch (SQLException e) {
            int code = e.getErrorCode();
            if (code == SQLiteErrorCode.SQLITE_BUSY.code || code == SQLiteErrorCode.SQLITE_LOCKED.code) {
                throw inUse(target);
            }
            // 不是 SQLite 檔或讀不懂：沒有東西可以寫回，照原本的流程備份
        }
        for (String suffix : new String[]{"-wal", "-shm"}) {
            if (Files.exists(target.resolveSibling(target.getFileName() + suffix))) {
                throw inUse(target);
            }
        }
        return old;
    }

    /**
     * 既有資料庫的版本、最後一次網頁記帳的時間與持股快照（版本 3、4 才有）、每日比對紀錄（版本 4 才有）。
     *
     * @param webEditedAt meta 的 web_edited_at 原文；沒有是 null
     */
    private record OldDatabase(int version, String webEditedAt, List<List<Object>> snapshots,
                               List<List<Object>> checks) {
    }

    /** 只讀：開資料庫讀版本與旗標，不寫入。不是 SQLite 檔時為 null；正在被寫入而等不到時當作使用中。 */
    private static OldDatabase inspect(Path target) throws LedgerImportException {
        try (Connection connection = LedgerStore.openExisting(target);
             Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA query_only = 1");
            statement.execute("BEGIN");
            OldDatabase old = describe(connection, target);
            statement.execute("COMMIT");
            return old;
        } catch (SQLException e) {
            int code = e.getErrorCode();
            if (code == SQLiteErrorCode.SQLITE_BUSY.code || code == SQLiteErrorCode.SQLITE_LOCKED.code) {
                throw inUse(target);
            }
            // 不是 SQLite 檔或讀不懂：照原本的流程（已存在就停止，取代時先備份）
            return null;
        }
    }

    /** 版本 3、4 的 meta、持股快照或比對紀錄讀不到時停止，不冒險蓋掉網頁記的帳。 */
    private static OldDatabase describe(Connection connection, Path target)
            throws SQLException, LedgerImportException {
        int version = LedgerStore.version(connection);
        if (version != LedgerStore.VERSION && version != LedgerStore.VERSION_WITH_SNAPSHOTS) {
            return new OldDatabase(version, null, List.of(), List.of());
        }
        try (PreparedStatement select = connection.prepareStatement("SELECT value FROM meta WHERE name = ?")) {
            select.setString(1, LedgerStore.WEB_EDITED_AT);
            String webEditedAt = null;
            try (ResultSet result = select.executeQuery()) {
                if (result.next()) {
                    webEditedAt = result.getString(1);
                }
            }
            return new OldDatabase(version, webEditedAt, LedgerStore.readSnapshots(connection),
                    version == LedgerStore.VERSION ? LedgerStore.readChecks(connection) : List.of());
        } catch (SQLException e) {
            int code = e.getErrorCode();
            if (code == SQLiteErrorCode.SQLITE_BUSY.code || code == SQLiteErrorCode.SQLITE_LOCKED.code) {
                throw e;
            }
            throw new LedgerImportException("讀不到資料庫的網頁記帳紀錄，為了不蓋掉資料而停止：" + target);
        }
    }

    /** 有網頁記的帳，或版本是這個工具不認得的：停止，資料庫不動。 */
    private static void refuse(OldDatabase old, Path target) throws LedgerImportException {
        if (old == null) {
            return;
        }
        if (old.version() > LedgerStore.VERSION) {
            throw new LedgerImportException("資料庫的版本是 " + old.version()
                    + "，這個匯入工具不認得，為了不蓋掉資料而停止：" + target);
        }
        if (old.webEditedAt() != null) {
            throw new LedgerImportException("資料庫已有網頁記的帳（最後一次是 " + taipei(old.webEditedAt()) + "）："
                    + target + "。重新匯入會用 xlsx 整個取代資料庫，網頁記的帳會消失，所以停止。"
                    + "要用 xlsx 重來，請先自己把這個資料庫檔移到別的資料夾保存，再匯入。");
        }
    }

    /** UTC ISO-8601 → 台北時間 yyyy-MM-dd HH:mm:ss；看不懂就照原文。 */
    private static String taipei(String instant) {
        try {
            return WEB_EDIT_TIME.format(Instant.parse(instant.strip()).atZone(LedgerCheckReport.TAIPEI));
        } catch (DateTimeParseException e) {
            return instant;
        }
    }

    private static LedgerImportException inUse(Path target) {
        return new LedgerImportException("資料庫正在使用中：" + target
                + "（稍後再試，或先關閉主程式；舊資料庫沒有改變）");
    }

    /** 測試時替換成會失敗的。不用 REPLACE_EXISTING：目標檔突然出現時寧可失敗，也不能蓋掉。 */
    void move(Path temp, Path target) throws IOException {
        Files.move(temp, target);
    }

    private static Path backupFile(Path target, Instant now) {
        String base = target.getFileName() + ".bak-"
                + LedgerCheckReport.FILE_TIME.format(now.atZone(LedgerCheckReport.TAIPEI));
        Path backup = target.resolveSibling(base);
        for (int i = 2; Files.exists(backup); i++) {
            backup = target.resolveSibling(base + "-" + i);
        }
        return backup;
    }
}
