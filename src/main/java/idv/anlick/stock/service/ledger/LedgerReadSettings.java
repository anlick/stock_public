package idv.anlick.stock.service.ledger;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.Locale;

/**
 * 讀取來源（規格階段 4 第 1 節）：持股、股票清單、總資產從哪裡讀。
 * <ul>
 *   <li>{@code stock.ledger.read-from}（環境變數 {@code LEDGER_READ_FROM}）：{@code xlsx} ＝ portfolio-now.xlsx（舊做法），
 *       {@code sqlite} ＝ 網頁帳本（SQLite）。去頭尾空白、不分大小寫；其他值讓主程式啟動失敗。</li>
 *   <li>並行期的每日比對（{@code stock.ledger.compare.*}）：只在 {@code xlsx} 時做。</li>
 * </ul>
 * 程式不自己切換：改設定後重新啟動才生效。啟動時記剛好一行含 {@code read-from} 的 INFO。
 */
@Component
public class LedgerReadSettings {

    public static final String PROPERTY = "stock.ledger.read-from";
    private static final Logger log = LoggerFactory.getLogger(LedgerReadSettings.class);

    /** 讀取來源。 */
    public enum ReadFrom {
        XLSX, SQLITE;

        /** 設定與 JSON 用的小寫名稱。 */
        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private final ReadFrom readFrom;
    private final Path workbook;
    private final Path database;
    private final boolean compareEnabled;
    private final String compareCron;
    private final String compareZone;
    private final int requiredDays;

    /**
     * @param readFrom     {@code xlsx} 或 {@code sqlite}（去頭尾空白、不分大小寫）
     * @param requiredDays 連續幾次一致時提醒「可以切換」；小於 1 當作 1
     * @throws IllegalArgumentException readFrom 不是 xlsx 或 sqlite
     */
    public LedgerReadSettings(
            @Value("${stock.ledger.read-from:xlsx}") String readFrom,
            @Value("${stock.portfolio-now.file-path:./portfolio-now.xlsx}") String workbook,
            @Value("${stock.ledger.db-file:./data/portfolio-ledger.db}") String database,
            @Value("${stock.ledger.compare.enabled:true}") boolean compareEnabled,
            @Value("${stock.ledger.compare.cron:0 40 3 * * MON-FRI}") String compareCron,
            @Value("${stock.ledger.compare.zone:America/New_York}") String compareZone,
            @Value("${stock.ledger.compare.required-days:10}") int requiredDays) {
        this.readFrom = parse(readFrom);
        this.workbook = Path.of(workbook.strip()).toAbsolutePath().normalize();
        this.database = Path.of(database.strip()).toAbsolutePath().normalize();
        this.compareEnabled = compareEnabled;
        this.compareCron = compareCron;
        this.compareZone = compareZone;
        this.requiredDays = Math.max(1, requiredDays);
    }

    /** {@code xlsx} 或 {@code sqlite}，去頭尾空白、不分大小寫；其他值丟出例外，訊息含設定名稱、收到的值與允許的值。 */
    public static ReadFrom parse(String value) {
        String key = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        for (ReadFrom each : ReadFrom.values()) {
            if (each.key().equals(key)) {
                return each;
            }
        }
        throw new IllegalArgumentException(PROPERTY + "（環境變數 LEDGER_READ_FROM）只能是 xlsx 或 sqlite，收到的是「"
                + value + "」");
    }

    /** 啟動時剛好一行 INFO（只有路徑與設定，沒有帳本內容）。 */
    @PostConstruct
    void logStartup() {
        if (readFrom == ReadFrom.SQLITE) {
            log.info("Ledger read-from=sqlite: holdings, stock list and total assets are read from the ledger "
                    + "database {}", database);
        } else {
            log.info("Ledger read-from=xlsx: holdings, stock list and total assets are read from {}; daily ledger "
                    + "comparison {}", workbook, compareEnabled
                    ? "cron \"" + compareCron + "\" zone " + compareZone : "disabled");
        }
    }

    public ReadFrom readFrom() {
        return readFrom;
    }

    public boolean sqlite() {
        return readFrom == ReadFrom.SQLITE;
    }

    /** portfolio-now.xlsx 的絕對路徑。 */
    public Path workbook() {
        return workbook;
    }

    /** 並行期的比對開著，而且讀取來源是 xlsx（每日比對與網頁的即時比對都看這個）。 */
    public boolean comparing() {
        return compareEnabled && readFrom == ReadFrom.XLSX;
    }

    public int requiredDays() {
        return requiredDays;
    }
}
