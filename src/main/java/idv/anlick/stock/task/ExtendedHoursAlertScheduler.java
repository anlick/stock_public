package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.model.PriceTarget;
import idv.anlick.stock.service.ExtendedHoursAlertEvaluator;
import idv.anlick.stock.service.StockSymbolFileLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 盤前（美東 04:00–09:30）與盤後（美東 16:00–20:00，提早收盤日會跟著提前）
 * 定時抓 stock-symbols.txt 內所有標的的延長時段價格，依 {@link ExtendedHoursAlertEvaluator}
 * 的規則透過 Telegram 通知。
 */
@Component
@ConditionalOnProperty(
        name = "stock.extended-alert.enabled",
        havingValue = "true",
        matchIfMissing = true)
public class ExtendedHoursAlertScheduler {

    private static final Logger log = LoggerFactory.getLogger(ExtendedHoursAlertScheduler.class);

    private static final LocalTime EARLIEST_PRE_MARKET = LocalTime.of(4, 0);
    private static final LocalTime LATEST_POST_MARKET = LocalTime.of(20, 0);

    private final StockSymbolFileLoader symbolFileLoader;
    private final YahooChartApi yahooChartApi;
    private final ExtendedHoursAlertEvaluator evaluator;
    private final TelegramApi telegramApi;
    private final Clock clock;
    private final Path portfolioFile;
    private final BigDecimal defaultPercentage;

    /** 正常交易時段不需要輪詢，記住盤中結束時間，在那之前直接略過。 */
    private Instant skipUntil = Instant.MIN;
    private boolean portfolioWarningLogged;

    public ExtendedHoursAlertScheduler(
            StockSymbolFileLoader symbolFileLoader,
            YahooChartApi yahooChartApi,
            ExtendedHoursAlertEvaluator evaluator,
            TelegramApi telegramApi,
            Clock clock,
            @Value("${stock.portfolio-file-path}") String portfolioFile,
            @Value("${stock.common-percentage-change}") BigDecimal defaultPercentage) {
        this.symbolFileLoader = symbolFileLoader;
        this.yahooChartApi = yahooChartApi;
        this.evaluator = evaluator;
        this.telegramApi = telegramApi;
        this.clock = clock;
        this.portfolioFile = Path.of(portfolioFile);
        this.defaultPercentage = defaultPercentage;
    }

    @Scheduled(
            fixedDelayString = "${stock.extended-alert.poll-delay-ms:60000}",
            initialDelayString = "${stock.extended-alert.initial-delay-ms:10000}")
    public void poll() {
        Instant now = clock.instant();
        if (now.isBefore(skipUntil) || !mayBeExtendedHours(now)) {
            return;
        }

        Set<String> symbols = new LinkedHashSet<>();
        try {
            symbols.addAll(symbolFileLoader.load());
        } catch (IOException e) {
            log.error("Cannot read stock symbols from {}: {}",
                    symbolFileLoader.getSymbolsFile(), e.getMessage());
        }
        // 每輪重讀 portfolio.xlsx，改了買入 / 賣出價存檔後下一輪就生效；
        // 有設價位但不在 stock-symbols.txt 的代號也一併監控
        Map<String, PriceTarget> targets = loadPriceTargets();
        symbols.addAll(targets.keySet());
        if (symbols.isEmpty()) {
            return;
        }

        List<ExtendedHoursQuote> quotes = new ArrayList<>();
        for (String symbol : symbols) {
            yahooChartApi.getQuote(symbol, now).ifPresent(quotes::add);
        }
        if (quotes.isEmpty()) {
            log.warn("No extended-hours quotes fetched for {} symbols", symbols.size());
            return;
        }

        if (quotes.stream().allMatch(quote -> quote.session() == MarketSession.REGULAR)) {
            skipUntil = quotes.get(0).sessionEnd();
            log.info("Regular session in progress; extended-hours polling paused until {}",
                    skipUntil);
            return;
        }

        List<String> messages = evaluator.evaluate(quotes, targets, now);
        messages.forEach(telegramApi::sendMessage);
        if (!messages.isEmpty()) {
            log.info("Sent {} extended-hours alert(s) for {} symbols",
                    messages.size(), quotes.size());
        }
    }

    /** 讀不到 portfolio.xlsx 時只做漲跌幅警示，不中斷。 */
    private Map<String, PriceTarget> loadPriceTargets() {
        try {
            Map<String, PriceTarget> targets = new LinkedHashMap<>();
            for (Scheduler.StockInfo info : Scheduler.loadStockInfos(portfolioFile, defaultPercentage)) {
                PriceTarget target = new PriceTarget(
                        info.getSymbol().strip().toUpperCase(Locale.ROOT),
                        info.getPercentage(), info.getBuyPrice(), info.getSellPrice());
                if (target.hasBuyPrice() || target.hasSellPrice()) {
                    targets.put(target.symbol(), target);
                }
            }
            portfolioWarningLogged = false;
            return targets;
        } catch (Exception e) {
            if (!portfolioWarningLogged) {
                portfolioWarningLogged = true;
                log.warn("Cannot read price targets from {}; only change alerts are active: {}",
                        portfolioFile, e.getMessage());
            }
            return Map.of();
        }
    }

    /** 粗略的時鐘過濾：只在美東平日 04:00–20:00 之間才呼叫 Yahoo，精確時段由回應決定。 */
    static boolean mayBeExtendedHours(Instant now) {
        ZonedDateTime newYork = now.atZone(ExtendedHoursQuote.NEW_YORK);
        DayOfWeek day = newYork.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) {
            return false;
        }
        LocalTime time = newYork.toLocalTime();
        return !time.isBefore(EARLIEST_PRE_MARKET) && time.isBefore(LATEST_POST_MARKET);
    }
}
