package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.CheapZone;
import idv.anlick.stock.service.CheapZoneCause;
import idv.anlick.stock.service.CloseSignalDetector;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.StockSymbolFileLoader;
import idv.anlick.stock.service.VolatilityService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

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
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CheapZoneSchedulerTest {

    // 2026-11-30 週一 16:31 ET
    private static final Instant AFTER_CLOSE = Instant.parse("2026-11-30T21:31:00Z");
    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 30);

    @TempDir
    Path tempDir;

    @Test
    void pushesNewEntryAsBuySignalAndLogsIt() throws Exception {
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getDailyBars(eq("AMD"), any(), eq(true))).thenReturn(risingThenDrop(MONDAY));
        TelegramApi telegram = mock(TelegramApi.class);

        scheduler(yahoo, telegram, "").checkClose();

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(telegram).sendMessage(message.capture());
        String text = message.getValue();
        assertTrue(text.startsWith("💰 便宜區｜11/30（一）今天新進入"), text);
        // 同一天收盤也跌破 20 日低點、20 日與 50 日均線：列出來，只扣 1 分（基礎 2 → 弱）
        assertTrue(text.contains("・AMD ★☆☆ 弱｜回檔便宜（符合 2/3）"), text);
        assertTrue(text.contains("　依據：基礎 2、同日跌破 20 日低點／跌破 20 日均線／跌破 50 日均線 −1"), text);
        assertTrue(text.contains("　200.00（-12.66%）｜MA200 "), text);
        // 沒有基準與同組資料、量沒放大、沒有財報：技術性回落
        assertTrue(text.contains("　成因：技術性回落｜5 日 -11.9%、11/30 單日 "), text);
        // 有「🟢 買進訊號」這一行：以有聲通知送出
        assertTrue(SignalStrength.containsTradeSignal(text), text);

        Path log = tempDir.resolve("reports").resolve("signal-log.xlsx");
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(
                new java.io.ByteArrayInputStream(Files.readAllBytes(log)))) {
            var sheet = workbook.getSheet("訊號紀錄");
            assertEquals(1, sheet.getLastRowNum());
            assertEquals("AMD", sheet.getRow(1).getCell(2).getStringCellValue());
            assertEquals("買進", sheet.getRow(1).getCell(3).getStringCellValue());
            assertEquals("便宜區", sheet.getRow(1).getCell(7).getStringCellValue());
            assertEquals(1, (int) sheet.getRow(1).getCell(4).getNumericCellValue());
            assertEquals("基礎 2、同日跌破 20 日低點／跌破 20 日均線／跌破 50 日均線 −1",
                    sheet.getRow(1).getCell(10).getStringCellValue());
            assertEquals("成因", sheet.getRow(0).getCell(14).getStringCellValue());
            assertEquals("技術性回落", sheet.getRow(1).getCell(14).getStringCellValue());
        }
    }

    @Test
    void sameDayDeductionFollowsCloseAlertSettings() throws Exception {
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getDailyBars(eq("AMD"), any(), eq(true))).thenReturn(risingThenDrop(MONDAY));
        String nl = System.lineSeparator();

        // 收盤訊號只看 20 日高低點（不看均線）：只列跌破 20 日低點
        TelegramApi breakoutOnly = mock(TelegramApi.class);
        scheduler(yahoo, breakoutOnly, "", null, 20, List.of()).checkClose();
        ArgumentCaptor<String> first = ArgumentCaptor.forClass(String.class);
        verify(breakoutOnly).sendMessage(first.capture());
        assertTrue(first.getValue().contains("　依據：基礎 2、同日跌破 20 日低點 −1" + nl), first.getValue());

        // 收盤訊號什麼都不判斷時，便宜區不扣分
        TelegramApi none = mock(TelegramApi.class);
        scheduler(yahoo, none, "", null, 0, List.of()).checkClose();
        ArgumentCaptor<String> second = ArgumentCaptor.forClass(String.class);
        verify(none).sendMessage(second.capture());
        assertTrue(second.getValue().contains("・AMD ★★☆ 中｜回檔便宜（符合 2/3）"), second.getValue());
        assertTrue(second.getValue().contains("　依據：基礎 2" + nl), second.getValue());
    }

    @Test
    void doesNotRepeatWhileAlreadyInZone() throws Exception {
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getDailyBars(eq("AMD"), any(), eq(true))).thenReturn(bars(MONDAY, 260, i -> 300 - 0.5 * i));
        TelegramApi telegram = mock(TelegramApi.class);

        scheduler(yahoo, telegram, "").checkClose();

        verify(telegram, never()).sendMessage(anyString());
    }

    @Test
    void respectsCheapZoneMute() throws Exception {
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getDailyBars(eq("AMD"), any(), eq(true))).thenReturn(risingThenDrop(MONDAY));
        TelegramApi telegram = mock(TelegramApi.class);

        scheduler(yahoo, telegram, "AMD 便宜區\n").checkClose();

        verify(telegram, never()).sendMessage(anyString());
    }

    @Test
    void onlySentSignalsReachPaperTrading() throws Exception {
        // AC-7 (f)：被 muted-symbols.txt 靜音而沒有送出的訊號不會轉交給模擬交易
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getDailyBars(eq("AMD"), any(), eq(true))).thenReturn(risingThenDrop(MONDAY));
        List<idv.anlick.stock.service.TradeSignal> received = new ArrayList<>();
        idv.anlick.stock.service.TradeSignalListener listener = (signals, sentAt) -> received.addAll(signals);

        scheduler(yahoo, mock(TelegramApi.class), "AMD" + System.lineSeparator(), listener).checkClose();
        assertTrue(received.isEmpty(), received.toString());

        scheduler(yahoo, mock(TelegramApi.class), "", listener).checkClose();
        assertEquals(1, received.size());
        assertEquals("AMD", received.get(0).symbol());
        assertEquals("便宜區", received.get(0).source());
        assertEquals("收盤", received.get(0).session());
    }

    @Test
    void skipsHolidayWithoutTodaysBar() throws Exception {
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getDailyBars(eq("AMD"), any(), eq(true))).thenReturn(risingThenDrop(MONDAY.minusDays(3)));
        TelegramApi telegram = mock(TelegramApi.class);

        scheduler(yahoo, telegram, "").checkClose();

        verify(telegram, never()).sendMessage(anyString());
    }

    @Test
    void messageListsPullbacksBeforeOversoldAndExplainsOversold() {
        List<DailyBar> falling = bars(MONDAY, 260, i -> 300 - 0.5 * i);
        List<DailyBar> drop = risingThenDrop(MONDAY);
        // 明確指定至少 2 條，驗證訊息最後的條件說明會帶出 minConditions
        CheapZone.Rules twoOfThree = new CheapZone.Rules(BigDecimal.ONE, 35, new BigDecimal("0.25"), 2, 5);

        String text = CheapZoneScheduler.buildMessage(MONDAY,
                List.of(entry("XYZ", falling, twoOfThree), entry("AMD", drop, twoOfThree)), twoOfThree);

        String nl = System.lineSeparator();
        assertTrue(text.indexOf("・AMD") < text.indexOf("・XYZ"), text);
        assertTrue(text.contains("・XYZ ★★☆ 中｜超跌（趨勢向下）（符合 3/3）" + nl
                + "　170.50（-0.29%）｜MA200 " ), text);
        assertTrue(text.contains("　距 MA20 -4.8 ATR ✓｜RSI 0 ✓｜52 週位置 0% ✓" + nl
                + "　依據：基礎 3、趨勢向下 −1"), text);
        assertTrue(text.endsWith("條件（至少符合 2 條）：收盤低於 MA20 ≥ 1 ATR、RSI ≤ 35、52 週位置 ≤ 25%" + nl
                + "超跌 = 收盤在長期均線之下，跌深但可能繼續跌"), text);
    }

    private static CheapZoneScheduler.Entry entry(String symbol, List<DailyBar> bars, CheapZone.Rules rules) {
        CheapZone.Reading reading = CheapZone.read(symbol, bars, rules).orElseThrow();
        return new CheapZoneScheduler.Entry(reading,
                CheapZone.strength(reading, CloseSignalDetector.strengthInputs(symbol, bars, null)), null);
    }

    private CheapZoneScheduler scheduler(YahooChartApi yahoo, TelegramApi telegram, String mutes) throws Exception {
        return scheduler(yahoo, telegram, mutes, null);
    }

    private CheapZoneScheduler scheduler(YahooChartApi yahoo, TelegramApi telegram, String mutes,
                                         idv.anlick.stock.service.TradeSignalListener listener) throws Exception {
        return scheduler(yahoo, telegram, mutes, listener, 20, List.of(20, 50));
    }

    /** breakoutDays、maPeriods：收盤訊號的設定（stock.close-alert），決定同日賣出訊號的扣分。 */
    private CheapZoneScheduler scheduler(YahooChartApi yahoo, TelegramApi telegram, String mutes,
                                         idv.anlick.stock.service.TradeSignalListener listener,
                                         int breakoutDays, List<Integer> maPeriods) throws Exception {
        Path symbols = tempDir.resolve("stock-symbols.txt");
        Files.writeString(symbols, "AMD\n", StandardCharsets.UTF_8);
        Path muteFile = tempDir.resolve("muted-symbols.txt");
        Files.writeString(muteFile, mutes, StandardCharsets.UTF_8);
        Watchlist watchlist = new Watchlist(new StockSymbolFileLoader(symbols.toString()),
                tempDir.resolve("portfolio.xlsx").toString(),
                tempDir.resolve("portfolio-now.xlsx").toString(), new BigDecimal("0.005"));
        EarningsCalendarService earnings = mock(EarningsCalendarService.class);
        CheapZoneCause cause = new CheapZoneCause(yahoo, mock(VolatilityService.class), earnings, "QQQ", 0.7, 60);
        SignalLog signalLog = new SignalLog(new ExcelReportWriter(), true, tempDir.resolve("reports").toString(),
                "signal-log.xlsx");
        if (listener != null) {
            signalLog.setListeners(List.of(listener));
        }
        return new CheapZoneScheduler(watchlist, yahoo, earnings,
                new MuteList(muteFile.toString()), telegram, signalLog,
                CheapZone.Rules.DEFAULT, cause, Clock.fixed(AFTER_CLOSE, ZoneOffset.UTC),
                breakoutDays, maPeriods);
    }

    /** count 根日 K，最後一根是 lastDate；高 = 收盤 + 0.5、低 = 收盤 − 0.5。 */
    private static List<DailyBar> bars(LocalDate lastDate, int count, IntFunction<Double> close) {
        List<DailyBar> bars = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            double c = close.apply(i);
            bars.add(new DailyBar(lastDate.minusDays(count - 1L - i), BigDecimal.valueOf(c + 0.5),
                    BigDecimal.valueOf(c - 0.5), BigDecimal.valueOf(c), 1_000_000));
        }
        return bars;
    }

    /** 一路上漲到 229，最後一天（lastDate）急跌收 200。 */
    private static List<DailyBar> risingThenDrop(LocalDate lastDate) {
        List<DailyBar> bars = bars(lastDate.minusDays(1), 259, i -> 100 + 0.5 * i);
        bars.add(new DailyBar(lastDate, new BigDecimal("229"), new BigDecimal("199"),
                new BigDecimal("200"), 1_000_000));
        return bars;
    }
}
