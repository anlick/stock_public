package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.service.TradingCalendar;
import idv.anlick.stock.service.ledger.LedgerComparison;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerDatabaseException;
import idv.anlick.stock.service.ledger.LedgerPortfolio;
import idv.anlick.stock.service.ledger.LedgerProblemLog;
import idv.anlick.stock.service.ledger.LedgerReadSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 並行期的每日比對（規格階段 4 第 3.2 節，預設美東交易日 03:40，台北 16:40／夏令 15:40）：讀取來源是 xlsx 時，
 * 比對 portfolio-now.xlsx 和網頁帳本的股票清單、持股與現金餘額（{@link LedgerComparison}），結果存進資料庫的
 * parallel_checks（同一天取代）。
 * <ul>
 *   <li>不一致 → 發一則 📒 訊息；連續一致次數剛好達到 required-days → 發一則「可以切換」。都不是買賣訊號，
 *       依 telegram.silent-non-signal 靜音，不交給 SignalLog。</li>
 *   <li>讀取來源是 sqlite、不是交易日 → 不做事（sqlite 時也不讀 xlsx）。</li>
 *   <li>無法比對 → 不存紀錄、不發 Telegram；同一個原因只記一次 log（資料庫不存在 INFO，其他 WARN），不建立資料庫。</li>
 *   <li>寫入不改 revision、web_edited_at，不備份；版本 1～3 升到 4。</li>
 * </ul>
 * 每一輪比對完記一行 INFO（日期、結果、項數、連續一致次數），不印代號、股數、金額。任何例外都不傳出排程方法。
 */
@Component
@ConditionalOnProperty(name = "stock.ledger.compare.enabled", havingValue = "true", matchIfMissing = true)
public class LedgerCompareScheduler {

    private static final Logger log = LoggerFactory.getLogger(LedgerCompareScheduler.class);

    private final LedgerReadSettings settings;
    private final LedgerDatabase database;
    private final LedgerComparison.Workbook workbookSide;
    private final TelegramApi telegramApi;
    private final Clock clock;
    private final LedgerProblemLog problems = new LedgerProblemLog(log, "Ledger compare");
    private final LedgerProblemLog recordProblems = new LedgerProblemLog(log, "Ledger compare record");

    public LedgerCompareScheduler(LedgerReadSettings settings, LedgerDatabase database,
                                  LedgerComparison.Workbook workbookSide, TelegramApi telegramApi, Clock clock) {
        this.settings = settings;
        this.database = database;
        this.workbookSide = workbookSide;
        this.telegramApi = telegramApi;
        this.clock = clock;
    }

    @Scheduled(
            cron = "${stock.ledger.compare.cron:0 40 3 * * MON-FRI}",
            zone = "${stock.ledger.compare.zone:America/New_York}")
    public void compare() {
        try {
            run();
        } catch (RuntimeException e) {
            // 訊息可能帶有內容，只記類別
            problems.failed("unexpected " + e.getClass().getName());
        }
    }

    private void run() {
        if (!settings.comparing()) {
            log.debug("Ledger compare skipped: the signals read the ledger database");
            return;
        }
        Instant now = clock.instant();
        LocalDate date = now.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
        if (!TradingCalendar.isTradingDay(date)) {
            log.debug("Ledger compare skipped: {} is not a trading day", date);
            return;
        }

        Instant workbookModified = workbookModified();
        LedgerComparison.Side xlsx;
        try {
            xlsx = workbookSide.read(settings.workbook());
        } catch (LedgerComparison.Unavailable e) {
            problems.failed("result unavailable: " + e.getMessage());
            return;
        }
        LedgerPortfolio portfolio;
        try {
            portfolio = database.readPortfolio();
        } catch (LedgerDatabaseException e) {
            if (e.isMissing()) {
                problems.missing("result unavailable: " + e.getMessage());
            } else {
                problems.failed("result unavailable: " + e.getMessage());
            }
            return;
        }
        List<String> items = LedgerComparison.compare(xlsx, portfolio.side());
        problems.succeeded(database.file());

        Integer streak = record(date, now, workbookModified, items);
        log.info("Ledger compare for {}: {}, {} item(s), streak {}", date, items.isEmpty() ? "consistent" : "mismatch",
                items.size(), streak == null ? "unknown (not recorded)" : streak);
        if (!items.isEmpty()) {
            // 寫入失敗也照樣發：不一致時連續一致次數一定是 0
            telegramApi.sendMessage(LedgerComparison.mismatchMessage(date, items, portfolio.webEdited(),
                    portfolio.importedAt(), 0, settings.requiredDays()));
        } else if (streak != null && streak == settings.requiredDays()) {
            telegramApi.sendMessage(LedgerComparison.readyMessage(settings.requiredDays()));
        }
    }

    /** 存進 parallel_checks；成功時回寫入後的連續一致次數，失敗回 null（同一個原因只記一次 log）。 */
    private Integer record(LocalDate date, Instant now, Instant workbookModified, List<String> items) {
        try {
            int streak = database.writeCheck(date, now, workbookModified, items);
            recordProblems.succeeded(database.file());
            return streak;
        } catch (LedgerDatabaseException e) {
            if (e.isMissing()) {
                recordProblems.missing(e.getMessage());
            } else {
                recordProblems.failed(e.getMessage());
            }
        } catch (RuntimeException e) {
            recordProblems.failed("unexpected " + e.getClass().getName());
        }
        return null;
    }

    /** portfolio-now.xlsx 的存檔時間；讀不到是 null。 */
    private Instant workbookModified() {
        try {
            return Files.getLastModifiedTime(settings.workbook()).toInstant();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
