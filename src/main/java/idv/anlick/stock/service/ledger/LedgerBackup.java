package idv.anlick.stock.service.ledger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 帳本資料庫的每日備份（規格 2b 第 7 節）：每天（台北日期）第一次寫入帳本資料（網頁記帳、每日總資產自動記錄）之前，
 * 用 SQLite 的 VACUUM INTO 把寫入前的資料庫存成單一檔案 {@code <資料庫檔名去掉 .db>-<yyyyMMdd-HHmmss>.db}（台北時間）。
 * 備份資料夾裡已經有今天的備份就不再備份；超過保留份數時依檔名的時間刪掉最舊的，只刪符合這個檔名格式的檔案。
 * 現價與持股快照的寫入不備份。log 只印備份檔路徑。
 */
@Component
public class LedgerBackup {

    private static final Logger log = LoggerFactory.getLogger(LedgerBackup.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final LedgerDatabase database;
    private final Path dir;
    private final int keep;
    private final Clock clock;

    /**
     * @param dir  備份資料夾；空白時用資料庫所在資料夾底下的 backups
     * @param keep 保留幾份（至少 1）
     */
    public LedgerBackup(LedgerDatabase database,
                        @Value("${stock.ledger.backup-dir:}") String dir,
                        @Value("${stock.ledger.backup-keep:30}") int keep,
                        Clock clock) {
        this.database = database;
        this.dir = dir == null || dir.isBlank() ? database.file().resolveSibling("backups")
                : Path.of(dir.strip()).toAbsolutePath().normalize();
        this.keep = Math.max(1, keep);
        this.clock = clock;
    }

    public Path dir() {
        return dir;
    }

    /**
     * 今天（台北日期）還沒有備份就備份一次。
     *
     * @return 這次寫出的備份檔；今天已經有備份時為 null
     * @throws LedgerDatabaseException 資料庫不存在或版本不認得（不備份）；備份失敗（訊息含「無法備份資料庫，這次沒有存」）
     */
    public Path backupIfNeeded() throws LedgerDatabaseException {
        database.requireUsable();
        ZonedDateTime now = clock.instant().atZone(LedgerCheckReport.TAIPEI);
        String base = baseName();
        Pattern pattern = pattern(base);
        Path target = dir.resolve(base + "-" + LedgerCheckReport.FILE_TIME.format(now) + ".db");
        Path part = dir.resolve(target.getFileName() + ".part");
        try {
            String today = DAY.format(now);
            if (backups(pattern).stream().anyMatch(name -> today.equals(day(pattern, name)))) {
                return null;
            }
            Files.createDirectories(dir);
            deleteWithJournals(part);
            database.copyTo(part);
            Files.move(part, target);
        } catch (IOException | SQLException | RuntimeException e) {
            try {
                deleteWithJournals(part);
            } catch (IOException ignored) {
                // 刪不掉的暫存檔檔名不符合備份格式，不會被當成今天的備份
            }
            throw new LedgerDatabaseException("無法備份資料庫，這次沒有存：" + e.getClass().getSimpleName() + "："
                    + e.getMessage() + "（備份資料夾：" + dir + "）", false);
        }
        log.info("Ledger backup written: {}", target);
        prune(pattern);
        return target;
    }

    /** 資料庫檔名去掉 .db。 */
    private String baseName() {
        String name = database.file().getFileName().toString();
        return name.toLowerCase(Locale.ROOT).endsWith(".db") ? name.substring(0, name.length() - 3) : name;
    }

    private static Pattern pattern(String base) {
        return Pattern.compile("^" + Pattern.quote(base) + "-(\\d{8})-\\d{6}\\.db$");
    }

    /** 符合備份檔名格式的檔名，依檔名排列（就是依時間）；資料夾不存在時是空的。 */
    private List<String> backups(Pattern pattern) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(Files::isRegularFile).map(path -> path.getFileName().toString())
                    .filter(name -> pattern.matcher(name).matches()).sorted().forEach(names::add);
        }
        return names;
    }

    /** 超過保留份數時刪掉最舊的；刪不掉只記 WARN，這次的寫入照常。 */
    private void prune(Pattern pattern) {
        try {
            List<String> names = backups(pattern);
            for (int i = 0; i < names.size() - keep; i++) {
                Files.deleteIfExists(dir.resolve(names.get(i)));
                log.info("Old ledger backup deleted: {}", dir.resolve(names.get(i)));
            }
        } catch (IOException e) {
            log.warn("Cannot delete old ledger backups in {}: {}", dir, e.getClass().getSimpleName());
        }
    }

    private static void deleteWithJournals(Path file) throws IOException {
        for (String suffix : new String[]{"", "-journal", "-wal", "-shm"}) {
            Files.deleteIfExists(file.resolveSibling(file.getFileName() + suffix));
        }
    }

    /** 備份檔名裡的日期（yyyyMMdd）；不是備份檔名時為 null。 */
    private static String day(Pattern pattern, String name) {
        Matcher matcher = pattern.matcher(name);
        return matcher.matches() ? matcher.group(1) : null;
    }
}
