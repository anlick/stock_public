package idv.anlick.stock.task;

import idv.anlick.stock.api.FinnhubApi;
import idv.anlick.stock.model.StockPrice;
import idv.anlick.stock.service.MarketHoursService;
import idv.anlick.stock.service.StockPriceCacheService;
import idv.anlick.stock.service.StockSymbolFileLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 向 Finnhub 抓 {@code stock-symbols.txt} 每一檔的現價，放進共用的現價快取（盤中告警、現價排程寫帳本 prices 表與 CSV）。
 * <p>
 * Finnhub 的價格在盤前、盤後、休市時不會更新，所以 {@code stock.price.market-hours-only=true}（預設）時只在
 * 正常交易時段與收盤後 {@code stock.price.after-close-minutes} 分鐘內抓（收盤價要等收盤後才定，每日總資產自動記錄
 * 16:10 要用到）。交易時段由 {@link MarketHoursService} 判斷，休市日與提早收盤日都會正確處理。
 * 盤外只抓這次執行以來還沒抓成功過的代號（剛啟動、新加進清單的），每檔抓到一次就停。
 */
@Component
public class StockPriceRefreshScheduler {

    private static final Logger log = LoggerFactory.getLogger(StockPriceRefreshScheduler.class);

    private final StockSymbolFileLoader symbolFileLoader;
    private final FinnhubApi finnhubApi;
    private final StockPriceCacheService stockPriceCache;
    private final MarketHoursService marketHours;
    private final Clock clock;
    private final boolean marketHoursOnly;
    private final Duration afterClose;

    /** 這次執行以來抓成功過的代號；盤外只抓不在這裡面的。 */
    private final Set<String> fetchedSymbols = ConcurrentHashMap.newKeySet();
    /** 上一輪是否在抓價時段，只在切換時寫 log。 */
    private volatile Boolean lastInWindow;

    public StockPriceRefreshScheduler(
            StockSymbolFileLoader symbolFileLoader,
            FinnhubApi finnhubApi,
            StockPriceCacheService stockPriceCache,
            MarketHoursService marketHours,
            Clock clock,
            @Value("${stock.price.market-hours-only:true}") boolean marketHoursOnly,
            @Value("${stock.price.after-close-minutes:15}") long afterCloseMinutes) {
        this.symbolFileLoader = symbolFileLoader;
        this.finnhubApi = finnhubApi;
        this.stockPriceCache = stockPriceCache;
        this.marketHours = marketHours;
        this.clock = clock;
        this.marketHoursOnly = marketHoursOnly;
        this.afterClose = Duration.ofMinutes(Math.max(0, afterCloseMinutes));
    }

    @Scheduled(
            fixedDelayString = "${stock.price.refresh-delay-ms:120000}",
            initialDelayString = "${stock.price.initial-delay-ms:0}")
    public void refreshPrices() {
        Set<String> symbols;
        try {
            symbols = symbolFileLoader.load();
        } catch (IOException e) {
            log.error("Cannot read stock symbols from {}: {}",
                    symbolFileLoader.getSymbolsFile(), e.getMessage());
            return;
        }

        if (symbols.isEmpty()) {
            log.warn("No stock symbols found in {}; existing cache is preserved",
                    symbolFileLoader.getSymbolsFile());
            return;
        }

        stockPriceCache.retainOnly(symbols);
        fetchedSymbols.retainAll(symbols);

        boolean inWindow = inFetchWindow(clock.instant());
        List<String> targets = symbols.stream()
                .filter(symbol -> inWindow || !fetchedSymbols.contains(symbol))
                .sorted()
                .toList();
        if (targets.isEmpty()) {
            return;
        }

        int refreshedCount = 0;
        for (String symbol : targets) {
            var quote = finnhubApi.getQuote(symbol);
            if (quote.isEmpty()
                    || quote.get().currentPrice().compareTo(BigDecimal.ZERO) <= 0) {
                log.warn("No valid current price returned for {}; keeping the previous value", symbol);
                continue;
            }

            stockPriceCache.put(new StockPrice(
                    symbol, quote.get().currentPrice(), clock.instant()));
            fetchedSymbols.add(symbol);
            refreshedCount++;
        }

        if (inWindow) {
            log.info("Stock price refresh completed: {}/{} symbols updated",
                    refreshedCount, symbols.size());
        } else {
            log.info("Outside market hours: fetched {}/{} symbols that had no price yet",
                    refreshedCount, targets.size());
        }
    }

    /** 正常交易時段，或收盤後 afterClose 以內；market-hours-only=false 時一律算在時段內。 */
    private boolean inFetchWindow(Instant now) {
        if (!marketHoursOnly) {
            return true;
        }
        boolean inWindow = marketHours.isRegularSession(now)
                || marketHours.isRegularSession(now.minus(afterClose));
        if (!Boolean.valueOf(inWindow).equals(lastInWindow)) {
            lastInWindow = inWindow;
            if (inWindow) {
                log.info("Regular session (or within {} min after close); Finnhub price refresh is active",
                        afterClose.toMinutes());
            } else {
                log.info("Outside market hours; Finnhub price refresh is paused until the next regular session");
            }
        }
        return inWindow;
    }
}
