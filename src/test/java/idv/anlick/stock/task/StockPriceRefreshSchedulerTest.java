package idv.anlick.stock.task;

import com.github.benmanes.caffeine.cache.Caffeine;
import idv.anlick.stock.api.FinnhubApi;
import idv.anlick.stock.api.FinnhubQuote;
import idv.anlick.stock.model.StockPrice;
import idv.anlick.stock.service.MarketHoursService;
import idv.anlick.stock.service.StockPriceCacheService;
import idv.anlick.stock.service.StockSymbolFileLoader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class StockPriceRefreshSchedulerTest {

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    @TempDir
    Path tempDir;

    private Path symbolsFile;
    private StockSymbolFileLoader loader;
    private StockPriceCacheService cache;
    private FinnhubApi finnhubApi;
    private MarketHoursService marketHours;
    private MutableClock clock;

    @BeforeEach
    void setUp() throws Exception {
        symbolsFile = tempDir.resolve("stock-symbols.txt");
        Files.writeString(symbolsFile, "SMCI\nGLW\n", StandardCharsets.UTF_8);
        loader = new StockSymbolFileLoader(symbolsFile.toString());
        cache = new StockPriceCacheService(Caffeine.newBuilder().maximumSize(10).build());
        finnhubApi = mock(FinnhubApi.class);
        when(finnhubApi.getQuote(anyString()))
                .thenReturn(Optional.of(new FinnhubQuote(new BigDecimal("10.00"), 0L)));
        marketHours = new MarketHoursService();
        // 2026-12-07 是週一，美東 10:00（冬令）
        clock = new MutableClock(newYork(2026, 12, 7, 10, 0));
    }

    private StockPriceRefreshScheduler scheduler() {
        return new StockPriceRefreshScheduler(loader, finnhubApi, cache, marketHours, clock, true, 15);
    }

    private static Instant newYork(int year, int month, int day, int hour, int minute) {
        return ZonedDateTime.of(year, month, day, hour, minute, 0, 0, NEW_YORK).toInstant();
    }

    @Test
    void updatesSuccessfulQuotesAndKeepsLastValueOnFailure() {
        cache.put(new StockPrice("GLW", new BigDecimal("45.00"), clock.instant()));
        when(finnhubApi.getQuote("SMCI"))
                .thenReturn(Optional.of(new FinnhubQuote(new BigDecimal("50.25"), 0L)));
        when(finnhubApi.getQuote("GLW")).thenReturn(Optional.empty());

        scheduler().refreshPrices();

        StockPrice smci = cache.get("SMCI").orElseThrow();
        assertEquals(new BigDecimal("50.25"), smci.currentPrice());
        assertEquals(clock.instant(), smci.fetchedAt(), "抓價時間用注入的 Clock");
        assertEquals(new BigDecimal("45.00"),
                cache.get("GLW").orElseThrow().currentPrice());
    }

    @Test
    void preservesExistingCacheWhenSymbolFileIsEmpty() throws Exception {
        Files.writeString(symbolsFile, "# temporarily empty\n", StandardCharsets.UTF_8);
        cache.put(new StockPrice("GLW", new BigDecimal("45.00"), clock.instant()));

        scheduler().refreshPrices();

        assertEquals(new BigDecimal("45.00"),
                cache.get("GLW").orElseThrow().currentPrice());
        verifyNoInteractions(finnhubApi);
    }

    @Test
    void fetchesEveryRoundDuringRegularSession() {
        StockPriceRefreshScheduler scheduler = scheduler();

        scheduler.refreshPrices();
        clock.set(newYork(2026, 12, 7, 10, 1));
        scheduler.refreshPrices();

        verify(finnhubApi, times(2)).getQuote("SMCI");
        verify(finnhubApi, times(2)).getQuote("GLW");
        assertEquals(newYork(2026, 12, 7, 10, 1), cache.get("SMCI").orElseThrow().fetchedAt());
    }

    @Test
    void keepsFetchingForAfterCloseMinutesThenStops() {
        StockPriceRefreshScheduler scheduler = scheduler();
        clock.set(newYork(2026, 12, 7, 15, 59));
        scheduler.refreshPrices();
        clock.set(newYork(2026, 12, 7, 16, 0));
        scheduler.refreshPrices();
        clock.set(newYork(2026, 12, 7, 16, 14));
        scheduler.refreshPrices();
        verify(finnhubApi, times(3)).getQuote("SMCI");

        clearInvocations(finnhubApi);
        clock.set(newYork(2026, 12, 7, 16, 15));
        scheduler.refreshPrices();
        clock.set(newYork(2026, 12, 7, 20, 0));
        scheduler.refreshPrices();

        verify(finnhubApi, never()).getQuote(anyString());
        assertEquals(newYork(2026, 12, 7, 16, 14), cache.get("SMCI").orElseThrow().fetchedAt(),
                "收盤後最後一次抓到的價格留在快取");
    }

    @Test
    void doesNotFetchBeforeTheOpen() {
        StockPriceRefreshScheduler scheduler = scheduler();
        clock.set(newYork(2026, 12, 7, 8, 0));
        scheduler.refreshPrices(); // 剛啟動：先抓一次
        clearInvocations(finnhubApi);

        clock.set(newYork(2026, 12, 7, 9, 29));
        scheduler.refreshPrices();
        verify(finnhubApi, never()).getQuote(anyString());

        clock.set(newYork(2026, 12, 7, 9, 30));
        scheduler.refreshPrices();
        verify(finnhubApi).getQuote("SMCI");
        verify(finnhubApi).getQuote("GLW");
    }

    @Test
    void outsideMarketHoursFetchesEachSymbolOnceAfterStartup() throws Exception {
        // 2026-12-06 週日
        clock.set(newYork(2026, 12, 6, 12, 0));
        StockPriceRefreshScheduler scheduler = scheduler();

        scheduler.refreshPrices();
        verify(finnhubApi).getQuote("SMCI");
        verify(finnhubApi).getQuote("GLW");
        assertTrue(cache.get("SMCI").isPresent());

        clearInvocations(finnhubApi);
        clock.set(newYork(2026, 12, 6, 12, 1));
        scheduler.refreshPrices();
        verify(finnhubApi, never()).getQuote(anyString());

        // 新加進清單的代號：盤外也先抓一次，已經抓過的不重抓
        Files.writeString(symbolsFile, "SMCI\nGLW\nNOK\n", StandardCharsets.UTF_8);
        clock.set(newYork(2026, 12, 6, 12, 2));
        scheduler.refreshPrices();
        verify(finnhubApi).getQuote("NOK");
        verify(finnhubApi, never()).getQuote("SMCI");
        verify(finnhubApi, never()).getQuote("GLW");
    }

    @Test
    void outsideMarketHoursRetriesOnlyFailedSymbols() {
        when(finnhubApi.getQuote("GLW")).thenReturn(Optional.empty());
        clock.set(newYork(2026, 12, 6, 12, 0));
        StockPriceRefreshScheduler scheduler = scheduler();
        scheduler.refreshPrices();

        clearInvocations(finnhubApi);
        when(finnhubApi.getQuote("GLW"))
                .thenReturn(Optional.of(new FinnhubQuote(new BigDecimal("45.00"), 0L)));
        clock.set(newYork(2026, 12, 6, 12, 1));
        scheduler.refreshPrices();
        verify(finnhubApi, never()).getQuote("SMCI");
        verify(finnhubApi).getQuote("GLW");

        clearInvocations(finnhubApi);
        clock.set(newYork(2026, 12, 6, 12, 2));
        scheduler.refreshPrices();
        verify(finnhubApi, never()).getQuote(anyString());
    }

    @Test
    void symbolRemovedAndAddedBackIsFetchedAgainOutsideMarketHours() throws Exception {
        clock.set(newYork(2026, 12, 6, 12, 0));
        StockPriceRefreshScheduler scheduler = scheduler();
        scheduler.refreshPrices();

        Files.writeString(symbolsFile, "SMCI\n", StandardCharsets.UTF_8);
        scheduler.refreshPrices();
        assertTrue(cache.get("GLW").isEmpty(), "移出清單的代號從快取拿掉");

        clearInvocations(finnhubApi);
        Files.writeString(symbolsFile, "SMCI\nGLW\n", StandardCharsets.UTF_8);
        scheduler.refreshPrices();
        verify(finnhubApi).getQuote("GLW");
        verify(finnhubApi, never()).getQuote("SMCI");
    }

    @Test
    void skipsHolidayReportedByYahoo() {
        // 2026-12-25 聖誕節休市：Yahoo 當天回傳的是前一個交易日的時段
        Instant now = newYork(2026, 12, 25, 11, 0);
        marketHours.recordRegularWindow(
                newYork(2026, 12, 24, 9, 30), newYork(2026, 12, 24, 13, 0), now);
        clock.set(now);
        StockPriceRefreshScheduler scheduler = scheduler();
        scheduler.refreshPrices(); // 剛啟動：先抓一次

        clearInvocations(finnhubApi);
        clock.set(newYork(2026, 12, 25, 11, 1));
        scheduler.refreshPrices();
        verify(finnhubApi, never()).getQuote(anyString());
    }

    @Test
    void followsEarlyCloseReportedByYahoo() {
        // 2026-11-27 感恩節隔天，美東 13:00 收盤
        Instant open = newYork(2026, 11, 27, 9, 30);
        Instant close = newYork(2026, 11, 27, 13, 0);
        marketHours.recordRegularWindow(open, close, open);
        StockPriceRefreshScheduler scheduler = scheduler();
        clock.set(newYork(2026, 11, 27, 13, 10));
        scheduler.refreshPrices();
        clock.set(newYork(2026, 11, 27, 13, 14));
        scheduler.refreshPrices();
        verify(finnhubApi, times(2)).getQuote("SMCI");

        clearInvocations(finnhubApi);
        clock.set(newYork(2026, 11, 27, 13, 15));
        scheduler.refreshPrices();
        clock.set(newYork(2026, 11, 27, 15, 0));
        scheduler.refreshPrices();
        verify(finnhubApi, never()).getQuote(anyString());
    }

    @Test
    void afterCloseMinutesZeroStopsAtTheClose() {
        StockPriceRefreshScheduler scheduler =
                new StockPriceRefreshScheduler(loader, finnhubApi, cache, marketHours, clock, true, 0);
        clock.set(newYork(2026, 12, 7, 15, 59));
        scheduler.refreshPrices();

        clearInvocations(finnhubApi);
        clock.set(newYork(2026, 12, 7, 16, 0));
        scheduler.refreshPrices();
        verify(finnhubApi, never()).getQuote(anyString());
    }

    @Test
    void marketHoursOnlyFalseFetchesAllDay() {
        StockPriceRefreshScheduler scheduler =
                new StockPriceRefreshScheduler(loader, finnhubApi, cache, marketHours, clock, false, 15);
        clock.set(newYork(2026, 12, 6, 12, 0));
        scheduler.refreshPrices();
        clock.set(newYork(2026, 12, 6, 12, 1));
        scheduler.refreshPrices();

        verify(finnhubApi, times(2)).getQuote("SMCI");
        verify(finnhubApi, times(2)).getQuote("GLW");
    }

    /** 測試用、可以改時間的時鐘。 */
    private static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void set(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
