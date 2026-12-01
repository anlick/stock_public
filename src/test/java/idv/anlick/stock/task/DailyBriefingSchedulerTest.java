package idv.anlick.stock.task;

import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.MacroEvent;
import idv.anlick.stock.model.VolatilityStats;
import idv.anlick.stock.service.CheapZone;
import idv.anlick.stock.service.MacroEventLoader;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.VolatilityService.CorrelationGroup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DailyBriefingSchedulerTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 30);

    @TempDir
    Path tempDir;

    @Test
    void buildsBriefingWithCountdownsAndVolatility() {
        String text = DailyBriefingScheduler.buildBriefing(MONDAY, 10,
                List.of(
                        new EarningsEvent("CRWD", MONDAY.plusDays(1), "", null),
                        new EarningsEvent("AMD", MONDAY.plusDays(3), "amc", null),
                        new EarningsEvent("COST", MONDAY.plusDays(10), "amc", null)),
                List.of(new MacroEvent(MONDAY.plusDays(9), "FOMC 利率決議")),
                List.of(
                        stats("COST", "0.0151", "0.15", "920", "880", "1850000000"),
                        stats("SMCI", "0.0612", "0.92", "45.2", "38.7", "640000000"),
                        stats("TINY", "0.0300", null, "5", "4", "8500000")),
                List.of("NOK"),
                "盤前盤後警示門檻 = ATR% × 1.0 / 2.0",
                new DailyBriefingScheduler.Screening(
                        List.of(new CorrelationGroup(List.of("AMD", "NVDA", "SMCI"), 0.83)),
                        0.7, 60, new BigDecimal("20000000")));

        assertTrue(text.startsWith("📋 每日簡報｜11/30（一）"));
        assertTrue(text.contains("🔴 CRWD 12/01（二） 時段未定｜明天"));
        assertTrue(text.contains("⚠️ AMD 12/03（四） 盤後｜3 天後"));
        assertTrue(text.contains("・ COST 12/10（四） 盤後｜10 天後"));
        assertTrue(text.contains("・ 12/09（三） FOMC 利率決議｜9 天後"));
        assertTrue(text.indexOf("SMCI ") < text.indexOf("COST  "), "higher ATR% first");
        assertTrue(text.contains("SMCI   6.12% P92 ⬆｜$640M｜38.70–45.20"));
        assertTrue(text.contains("COST   1.51% P15 ⬇｜$1.9B｜880.00–920.00"));
        assertTrue(text.contains("TINY   3.00% P--  ｜$8.5M｜4.00–5.00｜⚠️流動性低"));
        assertTrue(text.contains("無資料：NOK"));
        assertTrue(text.contains("ATR% × 1.0 / 2.0"));
        assertTrue(text.contains("🔗 高度相關（近 60 日報酬相關 ≥ 0.70）"));
        assertTrue(text.contains("・AMD、NVDA、SMCI（平均 0.83）"));
        // 簡報不是買賣訊號，會以靜音送出
        assertFalse(SignalStrength.containsTradeSignal(text));
    }

    @Test
    void saysSoWhenNoEarningsOrCorrelation() {
        String text = DailyBriefingScheduler.buildBriefing(
                MONDAY, 10, List.of(), List.of(), List.of(), List.of(), null,
                new DailyBriefingScheduler.Screening(List.of(), 0.7, 60, null));

        assertTrue(text.contains("未來 10 天關注清單沒有財報"));
        assertTrue(text.contains("清單內沒有高度相關的組合"));
        assertTrue(!DailyBriefingScheduler.buildBriefing(
                MONDAY, 10, List.of(), List.of(), List.of(), List.of(), null,
                DailyBriefingScheduler.Screening.NONE).contains("🔗"));
    }

    @Test
    void listsActiveMutes() {
        String note = DailyBriefingScheduler.muteNote(
                MuteList.parse(List.of("NOK 停損 2026-12-31", "TTD"), MONDAY));

        assertTrue(note.contains("🔕 靜音中（muted-symbols.txt）：NOK（停損，至 2026-12-31）、TTD（全部）"));
        assertEquals("", DailyBriefingScheduler.muteNote(MuteList.Rules.EMPTY));
    }

    @Test
    void formatsDollarVolume() {
        assertEquals("$25.3B", DailyBriefingScheduler.dollars(new BigDecimal("25300000000")));
        assertEquals("$350M", DailyBriefingScheduler.dollars(new BigDecimal("350000000")));
        assertEquals("$12.5M", DailyBriefingScheduler.dollars(new BigDecimal("12500000")));
        assertEquals("$800K", DailyBriefingScheduler.dollars(new BigDecimal("800000")));
        assertEquals("$--", DailyBriefingScheduler.dollars(null));
    }

    @Test
    void macroEventLoaderSkipsCommentsAndBadLines() throws Exception {
        Path file = tempDir.resolve("macro-events.txt");
        Files.writeString(file, """
                ﻿# 註解
                2026-12-09 FOMC 利率決議
                not-a-date CPI
                2026-12-20 太遠的事件
                """, StandardCharsets.UTF_8);
        MacroEventLoader loader = new MacroEventLoader(file.toString());

        List<MacroEvent> events = loader.between(MONDAY, MONDAY.plusDays(10));

        assertEquals(List.of(new MacroEvent(LocalDate.of(2026, 12, 9), "FOMC 利率決議")), events);
        assertTrue(new MacroEventLoader(tempDir.resolve("missing.txt").toString())
                .between(MONDAY, MONDAY.plusDays(10)).isEmpty());
    }

    @Test
    void cheapZoneNoteListsOnlySymbolsInZone() {
        // 規則明確指定至少 2 條（cheapReading 也是 2）：AMD 只符合 1 條、COST 一條都不符合，兩檔都改列便宜價
        CheapZone.Rules twoOfThree = new CheapZone.Rules(BigDecimal.ONE, 35, new BigDecimal("0.25"), 2, 5);
        String nl = System.lineSeparator();
        String note = DailyBriefingScheduler.cheapZoneNote(List.of(
                cheapReading("XYZ", "40", true, true, true, null),
                cheapReading("COST", "905", false, false, false, "860"),
                cheapReading("AMD", "150", true, false, false, "147")), twoOfThree,
                Map.of("XYZ", "大盤 / 產業連動"));

        assertEquals(nl + nl + "💰 便宜區（收盤低於 MA20 ≥ 1 ATR、RSI ≤ 35、52 週位置 ≤ 25%，至少符合 2 條）" + nl
                + "・XYZ 超跌（趨勢向下） 3/3｜距 MA20 -2.0 ATR、RSI 28、52 週位置 11%｜大盤 / 產業連動" + nl + nl
                + "📉 便宜價（收盤跌到這裡以下就至少符合 2 條，估計）" + nl
                // 離便宜價越近的排越前面
                + "・AMD 147.00（-2.0%）" + nl
                + "・COST 860.00（-5.0%）", note);

        assertTrue(DailyBriefingScheduler.cheapZoneNote(List.of(), CheapZone.Rules.DEFAULT, Map.of())
                .endsWith("目前沒有標的在便宜區"));
    }

    @Test
    void refreshesPaperTradingPositionsOutsideTheWatchlist() throws Exception {
        // AC-45：模擬持倉的代號從觀察清單移除後，仍然每天更新 ATR 與財報日
        Path symbols = tempDir.resolve("stock-symbols.txt");
        Files.writeString(symbols, "AMD" + System.lineSeparator(), StandardCharsets.UTF_8);
        Path mutes = tempDir.resolve("muted-symbols.txt");
        Files.writeString(mutes, "", StandardCharsets.UTF_8);
        Watchlist watchlist = new Watchlist(new idv.anlick.stock.service.StockSymbolFileLoader(symbols.toString()),
                tempDir.resolve("portfolio.xlsx").toString(), tempDir.resolve("portfolio-now.xlsx").toString(),
                new BigDecimal("0.005"));
        idv.anlick.stock.service.VolatilityService volatility =
                org.mockito.Mockito.mock(idv.anlick.stock.service.VolatilityService.class);
        idv.anlick.stock.service.EarningsCalendarService earnings =
                org.mockito.Mockito.mock(idv.anlick.stock.service.EarningsCalendarService.class);
        DailyBriefingScheduler briefing = new DailyBriefingScheduler(watchlist, volatility, earnings,
                org.mockito.Mockito.mock(MacroEventLoader.class), new MuteList(mutes.toString()),
                org.mockito.Mockito.mock(idv.anlick.stock.api.TelegramApi.class),
                org.mockito.Mockito.mock(ReportExporter.class), CheapZone.Rules.DEFAULT,
                org.mockito.Mockito.mock(idv.anlick.stock.service.CheapZoneCause.class),
                java.time.Clock.fixed(java.time.Instant.parse("2026-12-01T08:45:00Z"), java.time.ZoneOffset.UTC),
                "atr", "1.0,2.0", 0.7, 60, new BigDecimal("20000000"));
        briefing.setTrackedSources(List.of(() -> java.util.Set.of("NKE")));

        briefing.refreshOnStartup();

        org.mockito.Mockito.verify(volatility).refresh(org.mockito.ArgumentMatchers.eq(java.util.Set.of("AMD", "NKE")),
                org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(earnings).refresh(org.mockito.ArgumentMatchers.eq(java.util.Set.of("AMD", "NKE")),
                org.mockito.ArgumentMatchers.any());
    }

    /** 長期均線固定 50：收盤在 50 之上 = 回檔便宜，之下 = 超跌。 */
    private static CheapZone.Reading cheapReading(String symbol, String close,
                                                  boolean belowMa20, boolean rsiLow, boolean nearYearLow,
                                                  String cheapPrice) {
        return new CheapZone.Reading(symbol, MONDAY.minusDays(3), new BigDecimal(close), null,
                null, null, new BigDecimal("-2"), 28.4, null, null, new BigDecimal("0.11"),
                new BigDecimal("50"), 200, belowMa20, rsiLow, nearYearLow, 2,
                cheapPrice == null ? null : new CheapZone.Prices(null, null, null, new BigDecimal(cheapPrice)));
    }

    private static VolatilityStats stats(String symbol, String atrPercent, String percentile,
                                         String high, String low, String dollarVolume) {
        return new VolatilityStats(symbol, BigDecimal.ONE, new BigDecimal(atrPercent),
                percentile == null ? null : new BigDecimal(percentile),
                BigDecimal.TEN, new BigDecimal(high), new BigDecimal(low),
                new BigDecimal(dollarVolume), MONDAY.minusDays(3));
    }
}
