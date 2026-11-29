package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.service.MarketHoursService;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.SignalContextService;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.StockPriceProvider;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SchedulerTest {

    private static final BigDecimal DEFAULT_PERCENTAGE = new BigDecimal("0.005");
    private static final long COOLDOWN_MS = 360_000L;

    @TempDir
    Path tempDir;

    private Path portfolioFile;
    private StockPriceProvider stockPriceProvider;
    private TelegramApi telegramApi;
    private MarketHoursService marketHours;
    private Scheduler scheduler;

    @BeforeEach
    void setUp() {
        portfolioFile = tempDir.resolve("portfolio.xlsx");
        stockPriceProvider = mock(StockPriceProvider.class);
        telegramApi = mock(TelegramApi.class);

        scheduler = new Scheduler();
        ReflectionTestUtils.setField(scheduler, "commonPercentageChange", DEFAULT_PERCENTAGE);
        ReflectionTestUtils.setField(scheduler, "portfolioFilePath", portfolioFile.toString());
        ReflectionTestUtils.setField(scheduler, "notifyCountdownTime", COOLDOWN_MS);
        ReflectionTestUtils.setField(scheduler, "stockPriceProvider", stockPriceProvider);
        ReflectionTestUtils.setField(scheduler, "telegramApi", telegramApi);
        marketHours = mock(MarketHoursService.class);
        when(marketHours.isRegularSession(any())).thenReturn(true);
        ReflectionTestUtils.setField(scheduler, "marketHours", marketHours);
        ReflectionTestUtils.setField(scheduler, "clock", Clock.systemUTC());
        ReflectionTestUtils.setField(scheduler, "muteList",
                new MuteList(tempDir.resolve("muted-symbols.txt").toString()));
    }

    @Test
    void skipsChecksOutsideRegularSession() throws Exception {
        when(marketHours.isRegularSession(any())).thenReturn(false);
        when(stockPriceProvider.getCurrentPrice("NKE"))
                .thenReturn(Optional.of(new BigDecimal("35.03")));
        writePortfolio("NKE", new BigDecimal("32"));

        scheduler.scheduled();

        verify(stockPriceProvider, never()).getCurrentPrice(anyString());
        verify(telegramApi, never()).sendMessage(anyString());

        // 進入盤中後恢復告警
        when(marketHours.isRegularSession(any())).thenReturn(true);
        scheduler.scheduled();
        verify(telegramApi, times(1)).sendMessage(contains("NKE 賣出告警"));
    }

    @Test
    void mapsPricesBySymbolColumnWhenSymbolRowHasGaps() throws Exception {
        // A1=UBER, B1 不存在, C1=空白樣式格, D1=GLW, E1=SMCI
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet("工作表1");
            Row symbols = sheet.createRow(0);
            symbols.createCell(0).setCellValue("UBER");
            symbols.createCell(2); // blank cell that only carries a style
            symbols.createCell(3).setCellValue("GLW");
            symbols.createCell(4).setCellValue(" smci ");
            sheet.createRow(1).createCell(4).setCellValue(0.02);
            sheet.createRow(2).createCell(4).setCellValue(32);
            sheet.createRow(3).createCell(3).setCellValue(100);
            write(workbook);
        }

        List<Scheduler.StockInfo> infos =
                Scheduler.loadStockInfos(portfolioFile, DEFAULT_PERCENTAGE);

        assertEquals(3, infos.size());
        Scheduler.StockInfo uber = infos.get(0);
        assertEquals("UBER", uber.getSymbol());
        assertEquals(DEFAULT_PERCENTAGE, uber.getPercentage());
        assertNull(uber.getSellPrice());
        assertNull(uber.getBuyPrice());

        Scheduler.StockInfo glw = infos.get(1);
        assertEquals("GLW", glw.getSymbol());
        assertNull(glw.getSellPrice());
        assertEquals(0, new BigDecimal("100").compareTo(glw.getBuyPrice()));

        Scheduler.StockInfo smci = infos.get(2);
        assertEquals("smci", smci.getSymbol());
        assertEquals(0, new BigDecimal("0.02").compareTo(smci.getPercentage()));
        assertEquals(0, new BigDecimal("32").compareTo(smci.getSellPrice()));
        assertNull(smci.getBuyPrice());
    }

    @Test
    void rereadsWorkbookEveryRound() throws Exception {
        when(stockPriceProvider.getCurrentPrice("NKE"))
                .thenReturn(Optional.of(new BigDecimal("35.03")));

        writePortfolio("NKE", null);
        scheduler.scheduled();
        verify(telegramApi, never()).sendMessage(anyString());

        // 存檔加上賣出價後，下一輪就要讀到新內容並告警
        writePortfolio("NKE", new BigDecimal("32"));
        scheduler.scheduled();
        verify(telegramApi, times(1)).sendMessage(contains("NKE 賣出告警"));
    }

    @Test
    void sellAlertShowsSignalStrength() throws Exception {
        when(stockPriceProvider.getCurrentPrice("NKE"))
                .thenReturn(Optional.of(new BigDecimal("35.03")));
        SignalContextService signalContext = mock(SignalContextService.class);
        // MA20 34 < MA50 36，現價在 MA50 之下 → 賣出 2 + 1 = 強
        when(signalContext.daily(any(), any())).thenReturn(Map.of("NKE",
                new SignalStrength.Daily(new BigDecimal("1"), new BigDecimal("34"), new BigDecimal("36"), null)));
        ReflectionTestUtils.setField(scheduler, "signalContext", signalContext);
        writePortfolio("NKE", new BigDecimal("32"));

        scheduler.scheduled();

        verify(telegramApi).sendMessage(startsWith("🔴 賣出訊號｜強度 ★★★ 強"));
        verify(telegramApi).sendMessage(contains("依據：portfolio.xlsx 賣出價 基礎 2、趨勢向下 +1"));
    }

    @Test
    void cooldownMatchesConfiguredMillisecondsAtScheduleRate() throws Exception {
        when(stockPriceProvider.getCurrentPrice("NKE"))
                .thenReturn(Optional.of(new BigDecimal("35.03")));
        writePortfolio("NKE", new BigDecimal("32"));

        long roundsPerCooldown = COOLDOWN_MS / Scheduler.CHECK_RATE_MS; // 6 輪 = 6 分鐘

        scheduler.scheduled(); // 第 1 輪告警，進入冷卻
        for (int round = 1; round < roundsPerCooldown; round++) {
            scheduler.scheduled();
        }
        verify(telegramApi, times(1)).sendMessage(anyString());

        scheduler.scheduled(); // 冷卻 6 分鐘後再次告警
        verify(telegramApi, times(2)).sendMessage(anyString());
    }

    private void writePortfolio(String symbol, BigDecimal sellPrice) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet("工作表1");
            sheet.createRow(0).createCell(0).setCellValue(symbol);
            sheet.createRow(1).createCell(0).setCellValue(0.005);
            Row sellRow = sheet.createRow(2);
            if (sellPrice != null) {
                sellRow.createCell(0).setCellValue(sellPrice.doubleValue());
            }
            write(workbook);
        }
    }

    private void write(XSSFWorkbook workbook) throws Exception {
        try (OutputStream output = Files.newOutputStream(portfolioFile)) {
            workbook.write(output);
        }
    }
}
