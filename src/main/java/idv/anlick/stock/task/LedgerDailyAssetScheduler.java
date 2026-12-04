package idv.anlick.stock.task;

import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.service.TradingCalendar;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerDatabaseException;
import idv.anlick.stock.service.ledger.LedgerEditor;
import idv.anlick.stock.service.ledger.LedgerProblemLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;

/**
 * 每日總資產自動記錄（規格 2b 第 8 節，預設美東交易日 16:10）：開始在網頁記帳之後，把收盤後的總資產記進
 * SQLite 帳本的每日總資產（日期是美東交易日，備註「自動記錄」）。這一天已經有紀錄、總資產算不出來、現價不是當天的
 * 就不記。不建立資料庫、不修改既有的列、不發 Telegram；任何例外都不傳出排程方法；log 不印金額。
 */
@Component
@ConditionalOnProperty(name = "stock.ledger.daily-assets.enabled", havingValue = "true", matchIfMissing = true)
public class LedgerDailyAssetScheduler {

    private static final Logger log = LoggerFactory.getLogger(LedgerDailyAssetScheduler.class);

    private final LedgerEditor editor;
    private final LedgerDatabase database;
    private final Clock clock;
    private final LedgerProblemLog problems = new LedgerProblemLog(log, "Ledger daily assets");

    public LedgerDailyAssetScheduler(LedgerEditor editor, LedgerDatabase database, Clock clock) {
        this.editor = editor;
        this.database = database;
        this.clock = clock;
    }

    @Scheduled(
            cron = "${stock.ledger.daily-assets.cron:0 10 16 * * MON-FRI}",
            zone = "${stock.ledger.daily-assets.zone:America/New_York}")
    public void record() {
        try {
            LocalDate date = clock.instant().atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
            if (!TradingCalendar.isTradingDay(date)) {
                return;
            }
            LedgerEditor.DailyRecord record = editor.recordDailyAssets(date);
            switch (record.outcome()) {
                case RECORDED -> {
                    problems.succeeded(database.file());
                    log.info("Ledger daily assets recorded for {}", date);
                }
                case NO_WEB_EDITS -> log.info("Ledger daily assets skipped for {}: no web edits yet "
                        + "(record daily assets in Calc until the web ledger is used)", date);
                case ALREADY_RECORDED -> log.info("Ledger daily assets for {} already exist; left unchanged", date);
                case NO_TOTAL -> problems.failed("skipped " + date + ": total assets unknown (a holding has no "
                        + "price); add the day on the web page by hand");
                case STALE_PRICES -> problems.failed("skipped " + date + ": " + record.stale() + " holding(s) have "
                        + "no price updated after 09:30 ET that day; add the day on the web page by hand");
            }
        } catch (LedgerDatabaseException e) {
            if (e.isMissing()) {
                problems.missing(e.getMessage());
            } else {
                problems.failed(e.getMessage());
            }
        } catch (RuntimeException e) {
            // 訊息可能帶有金額，只記類別
            problems.failed("unexpected " + e.getClass().getName());
        }
    }
}
