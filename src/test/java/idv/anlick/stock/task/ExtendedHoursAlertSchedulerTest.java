package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.ExtendedHoursAlertEvaluator;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.SignalContextService;
import idv.anlick.stock.service.StockSymbolFileLoader;
import idv.anlick.stock.service.VolatilityService;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ExtendedHoursAlertSchedulerTest {

    @TempDir
    Path tempDir;

    @Test
    void clockFilterOnlyAllowsWeekdayExtendedWindow() {
        // 2026-11-30 是週一；美東 = UTC-5
        assertFalse(ExtendedHoursAlertScheduler.mayBeExtendedHours(
                Instant.parse("2026-11-30T08:59:00Z"))); // 03:59 ET
        assertTrue(ExtendedHoursAlertScheduler.mayBeExtendedHours(
                Instant.parse("2026-11-30T09:00:00Z"))); // 04:00 ET
        assertTrue(ExtendedHoursAlertScheduler.mayBeExtendedHours(
                Instant.parse("2026-12-01T00:59:00Z"))); // 19:59 ET
        assertFalse(ExtendedHoursAlertScheduler.mayBeExtendedHours(
                Instant.parse("2026-12-01T01:00:00Z"))); // 20:00 ET
        assertFalse(ExtendedHoursAlertScheduler.mayBeExtendedHours(
                Instant.parse("2026-11-29T14:00:00Z"))); // 週日
    }

    @Test
    void sendsAlertDuringPreMarket() throws Exception {
        Instant now = Instant.parse("2026-11-30T12:00:00Z"); // 07:00 ET
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getQuote("NVDA", now)).thenReturn(Optional.of(new ExtendedHoursQuote(
                "NVDA", MarketSession.PRE,
                Instant.parse("2026-11-30T09:00:00Z"), Instant.parse("2026-11-30T14:30:00Z"),
                new BigDecimal("100"), new BigDecimal("106"), now.minusSeconds(60))));
        TelegramApi telegram = mock(TelegramApi.class);

        scheduler(yahoo, telegram, now).poll();

        verify(telegram, times(1)).sendMessage(contains("NVDA"));
        // 還沒到摘要時間，不寫 Excel
        assertFalse(Files.exists(tempDir.resolve("reports").resolve("premarket-summary.xlsx")));
    }

    @Test
    void writesPreMarketSummaryToExcel() throws Exception {
        Instant now = Instant.parse("2026-11-30T14:21:00Z"); // 09:21 ET，盤前結束前 10 分鐘內
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getQuote("NVDA", now)).thenReturn(Optional.of(new ExtendedHoursQuote(
                "NVDA", MarketSession.PRE,
                Instant.parse("2026-11-30T09:00:00Z"), Instant.parse("2026-11-30T14:30:00Z"),
                new BigDecimal("100"), new BigDecimal("101.5"), now.minusSeconds(60))));
        TelegramApi telegram = mock(TelegramApi.class);

        scheduler(yahoo, telegram, now).poll();

        verify(telegram).sendMessage(contains("盤前摘要"));
        Path report = tempDir.resolve("reports").resolve("premarket-summary.xlsx");
        try (XSSFWorkbook workbook = new XSSFWorkbook(new java.io.ByteArrayInputStream(Files.readAllBytes(report)))) {
            XSSFSheet sheet = workbook.getSheet("盤前摘要");
            assertEquals("代號", sheet.getRow(0).getCell(2).getStringCellValue());
            assertEquals("NVDA", sheet.getRow(1).getCell(2).getStringCellValue());
            assertEquals(101.5, sheet.getRow(1).getCell(3).getNumericCellValue(), 1e-9);
            assertEquals(0.015, sheet.getRow(1).getCell(5).getNumericCellValue(), 1e-9);
        }
    }

    @Test
    void pausesPollingDuringRegularSession() throws Exception {
        Instant now = Instant.parse("2026-11-30T15:00:00Z"); // 10:00 ET
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getQuote(anyString(), any())).thenReturn(Optional.of(new ExtendedHoursQuote(
                "NVDA", MarketSession.REGULAR,
                Instant.parse("2026-11-30T14:30:00Z"), Instant.parse("2026-11-30T21:00:00Z"),
                new BigDecimal("100"), new BigDecimal("110"), now)));
        TelegramApi telegram = mock(TelegramApi.class);
        ExtendedHoursAlertScheduler scheduler = scheduler(yahoo, telegram, now);

        scheduler.poll();
        scheduler.poll();

        verify(yahoo, times(1)).getQuote(anyString(), any());
        verify(telegram, never()).sendMessage(anyString());
    }

    @Test
    void doesNothingOnWeekend() throws Exception {
        YahooChartApi yahoo = mock(YahooChartApi.class);
        TelegramApi telegram = mock(TelegramApi.class);

        scheduler(yahoo, telegram, Instant.parse("2026-11-29T14:00:00Z")).poll();

        verifyNoInteractions(yahoo, telegram);
    }

    @Test
    void alertsPortfolioSellPriceAndMonitorsSymbolsOnlyInPortfolio() throws Exception {
        Instant now = Instant.parse("2026-11-30T22:00:00Z"); // 17:00 ET 盤後
        // UBER 只在 portfolio.xlsx：賣出價 70、門檻 0.5%；盤後 71 → 高出約 1.43%
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet("工作表1");
            sheet.createRow(0).createCell(0).setCellValue("uber");
            sheet.createRow(1).createCell(0).setCellValue(0.005);
            sheet.createRow(2).createCell(0).setCellValue(70);
            try (OutputStream output = Files.newOutputStream(tempDir.resolve("portfolio.xlsx"))) {
                workbook.write(output);
            }
        }
        YahooChartApi yahoo = mock(YahooChartApi.class);
        when(yahoo.getQuote(anyString(), any())).thenReturn(Optional.empty());
        when(yahoo.getQuote("UBER", now)).thenReturn(Optional.of(new ExtendedHoursQuote(
                "UBER", MarketSession.POST,
                Instant.parse("2026-11-30T21:00:00Z"), Instant.parse("2026-12-01T01:00:00Z"),
                new BigDecimal("70.5"), new BigDecimal("71"), now.minusSeconds(60))));
        TelegramApi telegram = mock(TelegramApi.class);
        ExtendedHoursAlertScheduler scheduler = scheduler(yahoo, telegram, now);

        scheduler.poll();
        scheduler.poll();

        verify(yahoo, times(2)).getQuote("UBER", now);
        verify(telegram, times(1)).sendMessage(contains("盤後賣出告警 UBER"));
    }

    private ExtendedHoursAlertScheduler scheduler(
            YahooChartApi yahoo, TelegramApi telegram, Instant now) throws Exception {
        Path symbolsFile = tempDir.resolve("stock-symbols.txt");
        Files.writeString(symbolsFile, "NVDA\n", StandardCharsets.UTF_8);
        Watchlist watchlist = new Watchlist(
                new StockSymbolFileLoader(symbolsFile.toString()),
                tempDir.resolve("portfolio.xlsx").toString(),
                tempDir.resolve("portfolio-now.xlsx").toString(),
                new BigDecimal("0.005"));
        VolatilityService volatility = mock(VolatilityService.class);
        EarningsCalendarService earnings = mock(EarningsCalendarService.class);
        return new ExtendedHoursAlertScheduler(
                watchlist,
                yahoo,
                new ExtendedHoursAlertEvaluator(
                        List.of(new BigDecimal("0.03"), new BigDecimal("0.05")), 10, 30),
                volatility,
                earnings,
                new MuteList(tempDir.resolve("muted-symbols.txt").toString()),
                new SignalContextService(volatility, earnings),
                telegram,
                new SignalLog(new ExcelReportWriter(), true, tempDir.resolve("reports").toString(), "signal-log.xlsx"),
                new ReportExporter(new ExcelReportWriter(), true, tempDir.resolve("reports").toString(),
                        "daily-briefing.xlsx", "premarket-summary.xlsx"),
                Clock.fixed(now, ZoneOffset.UTC));
    }
}
