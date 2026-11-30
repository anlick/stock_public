package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.CloseSignal;
import idv.anlick.stock.model.CloseSignal.Type;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.CloseSignalDetector;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.SignalStrength;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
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
                        // 趨勢向上 + 量 1.8 倍 → 2 + 1 + 1，上限為強
                        scored(signal("NVDA", Type.BREAKOUT_HIGH, 20, "172.30", "171.50", "0.0231"),
                                new SignalStrength.Daily(new BigDecimal("5"), new BigDecimal("165"),
                                        new BigDecimal("150"), null), 1.8),
                        scored(signal("META", Type.CROSS_ABOVE_MA, 50, "650.10", "645.20", "0.012"),
                                SignalStrength.Daily.NONE, null),
                        // 跌破 MA20，但 MA20 > MA50 且仍在 MA50 之上 → 賣出 1 − 1，下限為弱
                        scored(signal("TSLA", Type.CROSS_BELOW_MA, 20, "380", "382.1", "-0.021"),
                                new SignalStrength.Daily(null, new BigDecimal("382.1"),
                                        new BigDecimal("360"), null), null),
                        scored(signal("AMD", Type.BREAKOUT_HIGH, 20, "580", "571.14", "0.035"),
                                SignalStrength.Daily.NONE, null)),
                List.of("📅 今日財報：CRWD（盤後）"));

        assertTrue(text.startsWith("🔔 收盤訊號｜11/30（一）"));
        assertTrue(text.indexOf("🟢 買進訊號") < text.indexOf("🔴 賣出訊號"));
        // 同一段依強度由強到弱
        assertTrue(text.indexOf("・NVDA") < text.indexOf("・AMD"));
        assertTrue(text.indexOf("・AMD") < text.indexOf("・META"));
        assertTrue(text.contains("・NVDA ★★★ 強｜⬆ 突破 20 日高點"));
        assertTrue(text.contains("　172.30（+2.31%）｜前高 171.50"));
        assertTrue(text.contains("　依據：基礎 2、趨勢向上 +1、量 1.8 倍 +1"));
        assertTrue(text.contains("・AMD ★★☆ 中｜⬆ 突破 20 日高點"));
        assertTrue(text.contains("・META ★☆☆ 弱｜↗ 站上 50 日均線"));
        assertTrue(text.contains("　650.10（+1.20%）｜MA50 645.20"));
        assertTrue(text.indexOf("🔴 賣出訊號") < text.indexOf("・TSLA ★☆☆ 弱｜↘ 跌破 20 日均線"));
        assertTrue(text.contains("　380.00（-2.10%）｜MA20 382.10"));
        assertTrue(text.contains("　依據：基礎 1、趨勢向上 −1"));
        assertTrue(text.contains("📅 今日財報：CRWD（盤後）"));
        assertTrue(SignalStrength.containsTradeSignal(text));
    }

    @Test
    void onlyBuySideWhenNoBearishSignal() {
        String text = DailyCloseAlertScheduler.buildMessage(MONDAY, List.of(
                scored(signal("AMD", Type.BREAKOUT_HIGH, 20, "580", "571.14", "0.035"),
                        SignalStrength.Daily.NONE, null)), List.of());

        assertTrue(text.contains("🟢 買進訊號"));
        assertTrue(!text.contains("賣出訊號"));
    }

    @Test
    void sendsSignalsAfterClose() throws Exception {
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getDailyBars(eq("NVDA"), any(), eq(true))).thenReturn(breakoutBars(MONDAY));
        TelegramApi telegram = mock(TelegramApi.class);

        scheduler(yahoo, telegram).checkClose();

        verify(telegram).sendMessage(contains("・NVDA ★"));
        verify(telegram).sendMessage(contains("　103.00（+3.00%）｜前高 101.00"));

        // 收盤訊號也寫進訊號紀錄（突破 20 日高點、站上 20 日均線各一列）
        Path log = tempDir.resolve("reports").resolve("signal-log.xlsx");
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(
                new java.io.ByteArrayInputStream(Files.readAllBytes(log)))) {
            var sheet = workbook.getSheet("訊號紀錄");
            assertEquals(2, sheet.getLastRowNum());
            assertEquals("NVDA", sheet.getRow(1).getCell(2).getStringCellValue());
            assertEquals("買進", sheet.getRow(1).getCell(3).getStringCellValue());
            assertEquals("收盤訊號", sheet.getRow(1).getCell(7).getStringCellValue());
            assertEquals(103.0, sheet.getRow(1).getCell(9).getNumericCellValue(), 1e-9);
        }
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
                new MuteList(tempDir.resolve("muted-symbols.txt").toString()), telegram,
                new SignalLog(new ExcelReportWriter(), true, tempDir.resolve("reports").toString(), "signal-log.xlsx"),
                Clock.fixed(AFTER_CLOSE, ZoneOffset.UTC), 20, List.of(20, 50));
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

    private static DailyCloseAlertScheduler.Scored scored(CloseSignal signal, SignalStrength.Daily daily,
                                                          Double volumeRatio) {
        return new DailyCloseAlertScheduler.Scored(signal, CloseSignalDetector.strength(signal,
                new SignalStrength.Inputs(signal.close(), daily, null, volumeRatio, signal.changeRatio())));
    }

    private static CloseSignal signal(String symbol, Type type, int period,
                                      String close, String level, String change) {
        return new CloseSignal(symbol, type, period, new BigDecimal(close),
                new BigDecimal(level), new BigDecimal(change));
    }
}
