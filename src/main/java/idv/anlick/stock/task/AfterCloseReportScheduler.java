package idv.anlick.stock.task;

import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.service.CloseSignalDetector;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerDatabaseException;
import idv.anlick.stock.service.ledger.LedgerProblemLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * 收盤後的 Excel 報表（預設美東平日 16:35，收盤訊號之後）：
 * <ol>
 *   <li>持股快照：帳本持有中的股票（依讀取來源 {@code stock.ledger.read-from}：portfolio-now.xlsx 的 Holdings，
 *       或網頁帳本的持股），記錄收盤、損益、距停損 / 停利幾個 ATR、趨勢與財報日；讀不到時這一輪不寫。
 *       「持股」工作表的每一列同時寫進 SQLite 帳本的 holdings_snapshots 表（同一天重跑會取代那一天的列）；
 *       Excel 與資料庫的失敗互不影響，資料庫不存在時不建立。</li>
 *   <li>訊號紀錄：替之前的買賣訊號補上 5、10、20 個交易日後的漲跌。</li>
 * </ol>
 * 休市日沒有當日日 K，持股快照會自動略過。
 */
@Component
@ConditionalOnProperty(
        name = "stock.report.enabled",
        havingValue = "true",
        matchIfMissing = true)
public class AfterCloseReportScheduler {

    private static final Logger log = LoggerFactory.getLogger(AfterCloseReportScheduler.class);

    private final YahooChartApi yahooChartApi;
    private final EarningsCalendarService earningsCalendar;
    private final ReportExporter reportExporter;
    private final SignalLog signalLog;
    private final Clock clock;
    private final Path portfolioNowFile;
    private final BigDecimal stopAtr;
    private final BigDecimal takeProfitAtr;
    private final LedgerDatabase ledgerDatabase;
    private final LedgerProblemLog ledgerProblems = new LedgerProblemLog(log, "Ledger holdings snapshot");
    private final LedgerHoldingsSource source;
    private final LedgerProblemLog readProblems = new LedgerProblemLog(log, "Ledger holdings read for the snapshot");

    /** 持股讀 portfolio-now.xlsx（舊做法；測試用）。 */
    public AfterCloseReportScheduler(
            YahooChartApi yahooChartApi,
            EarningsCalendarService earningsCalendar,
            ReportExporter reportExporter,
            SignalLog signalLog,
            Clock clock,
            String portfolioNowFile,
            BigDecimal stopAtr,
            BigDecimal takeProfitAtr,
            LedgerDatabase ledgerDatabase) {
        this(yahooChartApi, earningsCalendar, reportExporter, signalLog, clock, portfolioNowFile, stopAtr,
                takeProfitAtr, ledgerDatabase, LedgerHoldingsSource.xlsx());
    }

    @Autowired
    public AfterCloseReportScheduler(
            YahooChartApi yahooChartApi,
            EarningsCalendarService earningsCalendar,
            ReportExporter reportExporter,
            SignalLog signalLog,
            Clock clock,
            @Value("${stock.portfolio-now.file-path:./portfolio-now.xlsx}") String portfolioNowFile,
            @Value("${stock.portfolio-signal.stop-atr:2}") BigDecimal stopAtr,
            @Value("${stock.portfolio-signal.take-profit-atr:1.5}") BigDecimal takeProfitAtr,
            LedgerDatabase ledgerDatabase,
            LedgerHoldingsSource source) {
        this.yahooChartApi = yahooChartApi;
        this.earningsCalendar = earningsCalendar;
        this.reportExporter = reportExporter;
        this.signalLog = signalLog;
        this.clock = clock;
        this.portfolioNowFile = Path.of(portfolioNowFile);
        this.stopAtr = stopAtr;
        this.takeProfitAtr = takeProfitAtr;
        this.ledgerDatabase = ledgerDatabase;
        this.source = source;
    }

    @Scheduled(
            cron = "${stock.report.after-close-cron:0 35 16 * * MON-FRI}",
            zone = "${stock.report.zone:America/New_York}")
    public void afterClose() {
        Instant now = clock.instant();
        LocalDate today = now.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
        Map<String, List<DailyBar>> cache = new HashMap<>();
        Function<String, List<DailyBar>> barsFor = symbol -> cache.computeIfAbsent(
                symbol.toUpperCase(Locale.ROOT), key -> yahooChartApi.getDailyBars(key, now, true));

        exportHoldings(today, barsFor);
        signalLog.updateReturns(barsFor, today);
    }

    private void exportHoldings(LocalDate today, Function<String, List<DailyBar>> barsFor) {
        List<PortfolioSheetReader.Holding> held;
        if (source.sqlite()) {
            held = readLedger();
            if (held == null) {
                return;
            }
        } else {
            try {
                held = PortfolioSheetReader.read(portfolioNowFile).holdings().stream()
                        .filter(PortfolioSheetReader.Holding::isHeld)
                        .toList();
            } catch (Exception e) {
                log.warn("Cannot read {}; holdings snapshot skipped: {}", portfolioNowFile, e.getMessage());
                return;
            }
        }
        if (held.isEmpty()) {
            return;
        }
        Map<String, EarningsEvent> nextEarnings = new HashMap<>();
        earningsCalendar.upcoming(today).forEach(event ->
                nextEarnings.putIfAbsent(event.symbol().toUpperCase(Locale.ROOT), event));

        List<ReportExporter.HoldingSnapshot> snapshots = new ArrayList<>();
        for (PortfolioSheetReader.Holding holding : held) {
            String key = holding.symbol().toUpperCase(Locale.ROOT);
            snapshots.add(snapshot(holding, barsFor.apply(key), today, stopAtr, takeProfitAtr,
                    nextEarnings.get(key)));
        }
        if (snapshots.stream().allMatch(snapshot -> snapshot.close() == null)) {
            log.info("No daily bar for {} (market holiday or data not ready); holdings snapshot skipped", today);
            return;
        }
        try {
            reportExporter.exportHoldings(today, snapshots);
        } catch (RuntimeException e) {
            log.warn("Cannot write holdings snapshot: {}", e.getClass().getSimpleName());
        }
        writeLedgerSnapshot(today, snapshots);
    }

    /**
     * 網頁帳本持有中的股票；讀不到時回 null（這一輪的快照 Excel 與資料庫都不寫）。同一個原因只記一次 log
     * （資料庫不存在 INFO，其他 WARN），恢復時記一次 INFO；不印帳本內容。
     */
    private List<PortfolioSheetReader.Holding> readLedger() {
        try {
            List<PortfolioSheetReader.Holding> held = source.read().sheet().holdings().stream()
                    .filter(PortfolioSheetReader.Holding::isHeld)
                    .toList();
            readProblems.succeeded(source.databaseFile());
            return held;
        } catch (LedgerDatabaseException e) {
            if (e.isMissing()) {
                readProblems.missing(e.getMessage() + "; holdings snapshot skipped");
            } else {
                readProblems.failed(e.getMessage() + "; holdings snapshot skipped");
            }
        } catch (RuntimeException e) {
            readProblems.failed("unexpected " + e.getClass().getName() + "; holdings snapshot skipped");
        }
        return null;
    }

    /** 「持股」工作表的列也寫進資料庫；失敗只記 log（同一個原因只記一次），不影響 Excel 與訊號紀錄，不印金額。 */
    private void writeLedgerSnapshot(LocalDate today, List<ReportExporter.HoldingSnapshot> snapshots) {
        try {
            List<List<Object>> rows = ReportExporter.holdingsSheets(today, snapshots).get(0).rows();
            ledgerDatabase.writeHoldingsSnapshot(today, rows);
            ledgerProblems.succeeded(ledgerDatabase.file());
            log.info("Ledger holdings snapshot for {}: {} row(s) written to {}", today, rows.size(),
                    ledgerDatabase.file());
        } catch (LedgerDatabaseException e) {
            if (e.isMissing()) {
                ledgerProblems.missing(e.getMessage());
            } else {
                ledgerProblems.failed(e.getMessage());
            }
        } catch (RuntimeException e) {
            // 訊息可能帶有金額，只記類別
            ledgerProblems.failed("unexpected " + e.getClass().getName());
        }
    }

    /** 以今日收盤（含今天的 ATR、均線，也就是下一個交易日提醒會用的數字）整理一檔持股。 */
    static ReportExporter.HoldingSnapshot snapshot(PortfolioSheetReader.Holding holding, List<DailyBar> bars,
                                                   LocalDate today, BigDecimal stopAtr, BigDecimal takeProfitAtr,
                                                   EarningsEvent nextEarnings) {
        int n = bars.size();
        boolean hasToday = n > 0 && bars.get(n - 1).date().equals(today);
        if (!hasToday) {
            return new ReportExporter.HoldingSnapshot(holding.symbol(), holding.shares(), holding.averageCost(),
                    null, null, null, null, null, null, null, nextEarnings);
        }
        SignalStrength.Daily daily = CloseSignalDetector.strengthInputs(holding.symbol(), bars, null).daily();
        BigDecimal atr = daily.atr();
        BigDecimal cost = holding.averageCost();
        boolean lines = atr != null && cost.signum() > 0;
        return new ReportExporter.HoldingSnapshot(holding.symbol(), holding.shares(), cost,
                bars.get(n - 1).close(), n >= 2 ? bars.get(n - 2).close() : null, atr,
                lines ? cost.subtract(atr.multiply(stopAtr)) : null,
                lines ? cost.add(atr.multiply(takeProfitAtr)) : null,
                daily.ma20(), daily.ma50(), nextEarnings);
    }
}
