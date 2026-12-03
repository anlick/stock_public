package idv.anlick.stock.service.ledger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 匯入與核對的流程：讀活頁簿 → 寫進同資料夾的暫存資料庫 → 從資料庫讀回來核對 → 寫核對報表 → 換成正式檔名。
 * 任何一步出錯都不留下暫存檔與這次的報表，原有的資料庫也不變。來源活頁簿只讀。
 */
public class LedgerImporter {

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
        try (LedgerWorkbook workbook = LedgerWorkbookReader.read(Files.readAllBytes(source))) {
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
                Files.deleteIfExists(temp);
                Files.deleteIfExists(temp.resolveSibling(temp.getFileName() + "-journal"));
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
        if (Files.exists(target) && !replace) {
            throw new LedgerImportException("資料庫已存在：" + target
                    + "（要整個換掉時設定 LEDGER_IMPORT_REPLACE=true，舊檔會先改名備份）");
        }
    }

    /** 測試用：匯入之後、核對之前。 */
    void imported(Path temp) throws SQLException {
    }

    /** 換成正式檔名；取代時舊檔先改名備份，換檔失敗就改回來。 */
    private void moveIntoPlace(Path temp, Path target, Instant now) throws LedgerImportException, IOException {
        checkTarget(target);
        Path backup = null;
        if (Files.exists(target)) {
            backup = backupFile(target, now);
            Files.move(target, backup);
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
