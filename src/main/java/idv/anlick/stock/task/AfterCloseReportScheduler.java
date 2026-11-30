package idv.anlick.stock.task;

import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.service.CloseSignalDetector;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.SignalStrength;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 *   <li>持股快照：portfolio-now.xlsx 持有中的股票，記錄收盤、損益、距停損 / 停利幾個 ATR、趨勢與財報日。</li>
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

    public AfterCloseReportScheduler(
            YahooChartApi yahooChartApi,
            EarningsCalendarService earningsCalendar,
            ReportExporter reportExporter,
            SignalLog signalLog,
            Clock clock,
            @Value("${stock.portfolio-now.file-path:./portfolio-now.xlsx}") String portfolioNowFile,
            @Value("${stock.portfolio-signal.stop-atr:1.5}") BigDecimal stopAtr,
            @Value("${stock.portfolio-signal.take-profit-atr:3.0}") BigDecimal takeProfitAtr) {
        this.yahooChartApi = yahooChartApi;
        this.earningsCalendar = earningsCalendar;
        this.reportExporter = reportExporter;
        this.signalLog = signalLog;
        this.clock = clock;
        this.portfolioNowFile = Path.of(portfolioNowFile);
        this.stopAtr = stopAtr;
        this.takeProfitAtr = takeProfitAtr;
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
        try {
            held = PortfolioSheetReader.read(portfolioNowFile).holdings().stream()
                    .filter(PortfolioSheetReader.Holding::isHeld)
                    .toList();
        } catch (Exception e) {
            log.warn("Cannot read {}; holdings snapshot skipped: {}", portfolioNowFile, e.getMessage());
            return;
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
        reportExporter.exportHoldings(today, snapshots);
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
