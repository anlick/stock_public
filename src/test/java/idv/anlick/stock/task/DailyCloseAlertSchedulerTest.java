package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.CloseSignal;
import idv.anlick.stock.model.CloseSignal.Type;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.StockSymbolFileLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DailyCloseAlertSchedulerTest {

    // 2026-11-30 週一 16:30 ET
    private static final Instant AFTER_CLOSE = Instant.parse("2026-11-30T21:30:00Z");
    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 30);

    @TempDir
    Path tempDir;

    @Test
    void buildsGroupedMessage() {
        String text = DailyCloseAlertScheduler.buildMessage(MONDAY, List.of(
                        signal("NVDA", Type.BREAKOUT_HIGH, 20, "172.30", "171.50", "0.0231"),
                        signal("META", Type.CROSS_ABOVE_MA, 50, "650.10", "645.20", "0.012"),
                        signal("TSLA", Type.CROSS_BELOW_MA, 20, "380", "382.1", "-0.021"),
                        signal("AMD", Type.BREAKOUT_HIGH, 20, "580", "571.14", "0.035")),
                List.of("📅 今日財報：CRWD（盤後）"));

        assertTrue(text.startsWith("🔔 收盤訊號｜11/30（一）"));
        assertTrue(text.contains("⬆ 突破 20 日高點"));
        assertTrue(text.indexOf("・AMD") < text.indexOf("・NVDA"));
        assertTrue(text.contains("・NVDA 172.30（+2.31%）｜前高 171.50"));
        assertTrue(text.contains("↗ 站上 50 日均線"));
        assertTrue(text.contains("・META 650.10（+1.20%）｜MA50 645.20"));
        assertTrue(text.contains("・TSLA 380.00（-2.10%）｜MA20 382.10"));
        assertTrue(text.contains("📅 今日財報：CRWD（盤後）"));
    }

    @Test
    void sendsSignalsAfterClose() throws Exception {
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getDailyBars(eq("NVDA"), any(), eq(true))).thenReturn(breakoutBars(MONDAY));
        TelegramApi telegram = mock(TelegramApi.class);

        scheduler(yahoo, telegram).checkClose();

        verify(telegram).sendMessage(contains("・NVDA 103.00"));
    }

    @Test
    void fullyMutedSymbolGetsNoCloseSignal() throws Exception {
        Files.writeString(tempDir.resolve("muted-symbols.txt"), "NVDA\n", StandardCharsets.UTF_8);
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getDailyBars(eq("NVDA"), any(), eq(true))).thenReturn(breakoutBars(MONDAY));
        TelegramApi telegram = mock(TelegramApi.class);

        scheduler(yahoo, telegram).checkClose();

        verify(telegram, never()).sendMessage(anyString());
    }

    @Test
    void skipsHolidayWithoutTodaysBar() throws Exception {
        YahooChartApi yahoo = mock(YahooChartApi.class);
        // 最後一根是上週五：今天休市
        when(yahoo.getDailyBars(eq("NVDA"), any(), eq(true)))
                .thenReturn(breakoutBars(MONDAY.minusDays(3)));
        TelegramApi telegram = mock(TelegramApi.class);

        scheduler(yahoo, telegram).checkClose();

        verify(telegram, never()).sendMessage(anyString());
    }

    private DailyCloseAlertScheduler scheduler(YahooChartApi yahoo, TelegramApi telegram) throws Exception {
        Path symbols = tempDir.resolve("stock-symbols.txt");
        Files.writeString(symbols, "NVDA\n", StandardCharsets.UTF_8);
        Watchlist watchlist = new Watchlist(new StockSymbolFileLoader(symbols.toString()),
                tempDir.resolve("portfolio.xlsx").toString(),
                tempDir.resolve("portfolio-now.xlsx").toString(), new BigDecimal("0.005"));
        return new DailyCloseAlertScheduler(watchlist, yahoo, mock(EarningsCalendarService.class),
                new MuteList(tempDir.resolve("muted-symbols.txt").toString()), telegram, Clock.fixed(AFTER_CLOSE, ZoneOffset.UTC), 20, List.of(20, 50));
    }

    /** 30 根橫盤後，最後一根（lastDate）收 103 突破。 */
    private static List<DailyBar> breakoutBars(LocalDate lastDate) {
        List<DailyBar> bars = new ArrayList<>();
        for (int i = 30; i >= 1; i--) {
            bars.add(new DailyBar(lastDate.minusDays(i), new BigDecimal("101"), new BigDecimal("99"),
                    new BigDecimal("100"), 0));
        }
        bars.add(new DailyBar(lastDate, new BigDecimal("103.5"), new BigDecimal("99"),
                new BigDecimal("103"), 0));
        return bars;
    }

    private static CloseSignal signal(String symbol, Type type, int period,
                                      String close, String level, String change) {
        return new CloseSignal(symbol, type, period, new BigDecimal(close),
                new BigDecimal(level), new BigDecimal(change));
    }
}
