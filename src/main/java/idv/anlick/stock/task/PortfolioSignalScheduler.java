package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.TradeSignal;
import idv.anlick.stock.service.VolatilityService;
import idv.anlick.stock.service.ledger.LedgerDatabaseException;
import idv.anlick.stock.service.ledger.LedgerProblemLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 依讀取來源（{@code stock.ledger.read-from}，{@link LedgerHoldingsSource}）在可交易時段（盤前、盤中、盤後）推送
 * 賣點 / 買點提醒：持有股數 &gt; 0 的標的檢查賣點；股票清單中目前未持有的標的檢查買點與跌破 20 日低點（👀）。
 * <ul>
 *   <li>xlsx：portfolio-now.xlsx 的 Holdings 與 Settings 股票清單（Calc 存檔時的結果）。</li>
 *   <li>sqlite：網頁帳本的持股與股票清單，每一輪重讀，網頁存檔後下一輪生效。</li>
 * </ul>
 * 讀不到時沿用上一次成功讀到的內容，從來沒讀到過就不檢查。
 * 規則見 {@link PortfolioSignalEvaluator}。休市日 Yahoo 回報 CLOSED，會自動略過。
 */
@Component
@ConditionalOnProperty(
        name = "stock.portfolio-signal.enabled",
        havingValue = "true",
        matchIfMissing = true)
public class PortfolioSignalScheduler {

    private static final Logger log = LoggerFactory.getLogger(PortfolioSignalScheduler.class);
    private static final int EARNINGS_LOOKAHEAD_DAYS = 14;

    private final YahooChartApi yahooChartApi;
    private final VolatilityService volatilityService;
    private final EarningsCalendarService earningsCalendar;
    private final PortfolioSignalEvaluator evaluator;
    private final MuteList muteList;
    private final TelegramApi telegramApi;
    private final SignalLog signalLog;
    private final Clock clock;
    private final Path portfolioNowFile;
    private final LedgerHoldingsSource source;
    private final LedgerProblemLog ledgerProblems = new LedgerProblemLog(log, "Ledger holdings read for portfolio signals");

    private volatile PortfolioSheetReader.PortfolioSheet lastKnownSheet;
    private volatile boolean readWarningLogged;

    public PortfolioSignalScheduler(
            YahooChartApi yahooChartApi,
            VolatilityService volatilityService,
            EarningsCalendarService earningsCalendar,
            PortfolioSignalEvaluator evaluator,
            MuteList muteList,
            TelegramApi telegramApi,
            SignalLog signalLog,
            Clock clock,
            @Value("${stock.portfolio-now.file-path:./portfolio-now.xlsx}") String portfolioNowFile,
            LedgerHoldingsSource source) {
        this.yahooChartApi = yahooChartApi;
        this.volatilityService = volatilityService;
        this.earningsCalendar = earningsCalendar;
        this.evaluator = evaluator;
        this.muteList = muteList;
        this.telegramApi = telegramApi;
        this.signalLog = signalLog;
        this.clock = clock;
        this.portfolioNowFile = Path.of(portfolioNowFile);
        this.source = source;
    }

    @Scheduled(
            fixedDelayString = "${stock.portfolio-signal.poll-delay-ms:60000}",
            initialDelayString = "${stock.portfolio-signal.initial-delay-ms:30000}")
    public void poll() {
        Instant now = clock.instant();
        if (!ExtendedHoursAlertScheduler.mayBeExtendedHours(now)) {
            return;
        }
        PortfolioSheetReader.PortfolioSheet sheet = readSheet();
        if (sheet == null) {
            return;
        }

        List<PortfolioSheetReader.Holding> held = sheet.holdings().stream()
                .filter(PortfolioSheetReader.Holding::isHeld)
                .toList();
        Set<String> heldSymbols = held.stream()
                .map(PortfolioSheetReader.Holding::symbol)
                .collect(Collectors.toSet());
        List<String> candidates = sheet.settingsTickers().stream()
                .filter(symbol -> !heldSymbols.contains(symbol))
                .toList();

        Set<String> all = new LinkedHashSet<>(heldSymbols);
        all.addAll(candidates);
        volatilityService.ensure(all, now);

        LocalDate today = now.atZone(ExtendedHoursQuote.NEW_YORK).toLocalDate();
        Map<String, EarningsEvent> nextEarnings = earningsCalendar
                .between(today, today.plusDays(EARNINGS_LOOKAHEAD_DAYS)).stream()
                .collect(Collectors.toMap(EarningsEvent::symbol, Function.identity(),
                        (first, second) -> first));

        MuteList.Rules mutes = muteList.load(today);
        List<TradeSignal.Alert> alerts = new ArrayList<>();
        for (PortfolioSheetReader.Holding holding : held) {
            if (mutes.mutesAll(holding.symbol())) {
                continue;
            }
            tradableQuote(holding.symbol(), now).ifPresent(quote -> alerts.addAll(
                    evaluator.holdingAlerts(holding, quote,
                            volatilityService.get(holding.symbol()).orElse(null),
                            volatilityService.movingAverage(holding.symbol(), 20).orElse(null),
                            volatilityService.movingAverage(holding.symbol(), 50).orElse(null),
                            Optional.ofNullable(nextEarnings.get(holding.symbol())), today, mutes)));
        }
        for (String symbol : candidates) {
            if (mutes.mutesAll(symbol)) {
                continue;
            }
            tradableQuote(symbol, now).ifPresent(quote -> alerts.addAll(
                    evaluator.candidateAlerts(symbol, quote,
                            volatilityService.get(symbol).orElse(null),
                            volatilityService.movingAverage(symbol, 20).orElse(null),
                            volatilityService.movingAverage(symbol, 50).orElse(null),
                            Optional.ofNullable(nextEarnings.get(symbol)), today, mutes)));
        }

        List<String> messages = alerts.stream().map(TradeSignal.Alert::message).toList();
        messages.forEach(telegramApi::sendMessage);
        signalLog.record(alerts.stream().map(TradeSignal.Alert::signal).filter(Objects::nonNull).toList(), now);
        if (!messages.isEmpty()) {
            log.info("Sent {} portfolio signal(s) for {} holdings and {} candidates",
                    messages.size(), held.size(), candidates.size());
        }
    }

    private Optional<ExtendedHoursQuote> tradableQuote(String symbol, Instant now) {
        return yahooChartApi.getQuote(symbol, now)
                .filter(quote -> quote.session() != MarketSession.CLOSED)
                .filter(quote -> quote.lastPrice() != null);
    }

    /** Calc 存檔中（或資料庫）讀不到時沿用上一次成功讀到的內容。 */
    private PortfolioSheetReader.PortfolioSheet readSheet() {
        if (source.sqlite()) {
            return readLedger();
        }
        try {
            PortfolioSheetReader.PortfolioSheet sheet = PortfolioSheetReader.read(portfolioNowFile);
            lastKnownSheet = sheet;
            readWarningLogged = false;
            return sheet;
        } catch (Exception e) {
            if (!readWarningLogged) {
                readWarningLogged = true;
                log.warn("Cannot read {}; using the last known holdings: {}",
                        portfolioNowFile, e.getMessage());
            }
            return lastKnownSheet;
        }
    }

    /** 網頁帳本：同一個原因只記一次 log（資料庫不存在 INFO，其他 WARN），恢復時記一次 INFO；不印帳本內容。 */
    private PortfolioSheetReader.PortfolioSheet readLedger() {
        try {
            PortfolioSheetReader.PortfolioSheet sheet = source.read().sheet();
            lastKnownSheet = sheet;
            ledgerProblems.succeeded(source.databaseFile());
            return sheet;
        } catch (LedgerDatabaseException e) {
            if (e.isMissing()) {
                ledgerProblems.missing(e.getMessage());
            } else {
                ledgerProblems.failed(e.getMessage() + "; using the last known holdings");
            }
        } catch (RuntimeException e) {
            ledgerProblems.failed("unexpected " + e.getClass().getName() + "; using the last known holdings");
        }
        return lastKnownSheet;
    }
}
