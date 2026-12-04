package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.service.EarningsCalendarService;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.StockSymbolFileLoader;
import idv.anlick.stock.service.VolatilityService;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerPortfolio;
import idv.anlick.stock.service.ledger.LedgerSwitchFixture;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 讀取來源是 sqlite 時，五個用途改讀網頁帳本（規格階段 4 第 2 節、AC-2～AC-6）。
 * 範例帳本 ＋ E1（portfolio-now.xlsx），sqlite 模式時 stock.portfolio-now.file-path 指向亂碼 xlsx。
 * 外部依賴（Yahoo、ATR、財報、Telegram）都是替身；全部是虛構資料，建立在測試的暫存資料夾。
 */
@ExtendWith(OutputCaptureExtension.class)
class LedgerReadFromTest {

    private static final double AVERAGE = 1601.6 / 150;

    @TempDir
    static Path shared;
    private static LedgerSwitchFixture.Originals originals;

    @TempDir
    Path dir;
    private LedgerSwitchFixture f;
    /** sqlite 模式時 portfolio-now.xlsx 的路徑：亂碼檔（log 不能提到它）。 */
    private Path garbled;

    @BeforeAll
    static void createOriginals() throws Exception {
        originals = LedgerSwitchFixture.originals(shared);
    }

    @BeforeEach
    void setUp() throws Exception {
        f = new LedgerSwitchFixture(dir.resolve("ledger"), originals);
        garbled = LedgerSwitchFixture.garbled(dir.resolve("garbled-xlsx/portfolio-now.xlsx"));
    }

    private LedgerHoldingsSource sqlite() {
        return LedgerHoldingsSource.sqlite(f.database());
    }

    private static LedgerHoldingsSource sqlite(Path db) {
        return LedgerHoldingsSource.sqlite(new LedgerDatabase(db.toString()));
    }

    /** log 沒有提到亂碼 xlsx，也通過 log 檢查。 */
    private void assertLog(CapturedOutput output) {
        assertFalse(output.getAll().contains("garbled-xlsx"), output.getAll());
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    private static long lines(CapturedOutput output, String level, String text) {
        return output.getAll().lines().filter(line -> line.contains(level) && line.contains(text)).count();
    }

    private static Set<String> files(Path folder) throws Exception {
        Set<String> names = new TreeSet<>();
        if (Files.isDirectory(folder)) {
            try (Stream<Path> paths = Files.list(folder)) {
                paths.forEach(path -> names.add(path.getFileName().toString()));
            }
        }
        return names;
    }

    // ---- AC-2：持股賣點、觀察買點 ----

    /** 訊號排程與替身；evaluator 記下每一輪交給它的持股與候選。 */
    private static final class Signals {
        final YahooChartApi yahoo = mock(YahooChartApi.class);
        final PortfolioSignalEvaluator evaluator = mock(PortfolioSignalEvaluator.class);
        final PortfolioSignalScheduler scheduler;

        Signals(Path dir, Path workbook, LedgerHoldingsSource source) {
            Clock clock = LedgerSwitchFixture.SIGNAL_CLOCK;
            when(yahoo.getQuote(anyString(), any())).thenAnswer(call -> Optional.of(new ExtendedHoursQuote(
                    call.getArgument(0), MarketSession.REGULAR, Instant.parse("2026-12-07T14:30:00Z"),
                    Instant.parse("2026-12-07T21:00:00Z"), new BigDecimal("12"), new BigDecimal("12.5"),
                    clock.instant())));
            scheduler = new PortfolioSignalScheduler(yahoo, mock(VolatilityService.class),
                    mock(EarningsCalendarService.class), evaluator, new MuteList(dir.resolve("muted.txt").toString()),
                    mock(TelegramApi.class), mock(SignalLog.class), clock, workbook.toString(), source);
        }

        /** 到第 rounds 輪為止交給 evaluator 的持股（最後一輪）。 */
        List<PortfolioSheetReader.Holding> holdings(int rounds, int perRound) {
            ArgumentCaptor<PortfolioSheetReader.Holding> captor =
                    ArgumentCaptor.forClass(PortfolioSheetReader.Holding.class);
            verify(evaluator, times(rounds * perRound)).holdingAlerts(captor.capture(), any(), any(), any(), any(),
                    any(), any(), any());
            List<PortfolioSheetReader.Holding> all = captor.getAllValues();
            return all.subList(all.size() - perRound, all.size());
        }

        List<String> candidates(int rounds, int perRound) {
            ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
            verify(evaluator, times(rounds * perRound)).candidateAlerts(captor.capture(), any(), any(), any(), any(),
                    any(), any(), any());
            List<String> all = captor.getAllValues();
            return all.subList(all.size() - perRound, all.size());
        }
    }

    private static void assertHolding(PortfolioSheetReader.Holding holding, String ticker, double shares,
                                      double average, double tolerance) {
        assertEquals(ticker, holding.symbol());
        assertEquals(shares, holding.shares().doubleValue(), tolerance);
        assertEquals(average, holding.averageCost().doubleValue(), tolerance);
    }

    @Test
    @DisplayName("AC-2：範例帳本 → 持股只有 AAA（90 股、10.677333…），候選 BBB；網頁 add BUY 之後下一輪是 100 股、10.69756875")
    void signals(CapturedOutput output) throws Exception {
        Signals signals = new Signals(dir, garbled, sqlite());
        signals.scheduler.poll();
        List<PortfolioSheetReader.Holding> held = signals.holdings(1, 1);
        assertHolding(held.get(0), "AAA", 90, AVERAGE, 1e-9);
        assertEquals(List.of("BBB"), signals.candidates(1, 1));

        f.addBuy();
        signals.scheduler.poll();
        assertHolding(signals.holdings(2, 1).get(0), "AAA", 100, 10.69756875, 1e-9);
        assertEquals(List.of("BBB"), signals.candidates(2, 1));
        assertLog(output);
    }

    @Test
    @DisplayName("AC-2：資料庫換成亂碼檔 → 沿用上一輪的持股；連續兩輪 WARN 只有一行")
    void signalsKeepTheLastHoldings(CapturedOutput output) throws Exception {
        Signals signals = new Signals(dir, garbled, sqlite());
        signals.scheduler.poll();
        LedgerSwitchFixture.garbled(f.db());
        assertDoesNotThrow(signals.scheduler::poll);
        assertDoesNotThrow(signals.scheduler::poll);
        assertHolding(signals.holdings(3, 1).get(0), "AAA", 90, AVERAGE, 1e-9);
        assertEquals(List.of("BBB"), signals.candidates(3, 1));
        assertEquals(1, lines(output, "WARN", "Ledger holdings read for portfolio signals failed"), output.getAll());
        assertLog(output);
    }

    @Test
    @DisplayName("AC-2：一開始就沒有資料庫 → 不檢查、不丟例外、不建立檔案，兩輪 INFO 只有一行")
    void signalsWithoutDatabase(CapturedOutput output) throws Exception {
        Path missing = dir.resolve("none/portfolio-ledger.db");
        Signals signals = new Signals(dir, garbled, sqlite(missing));
        assertDoesNotThrow(signals.scheduler::poll);
        assertDoesNotThrow(signals.scheduler::poll);
        verify(signals.evaluator, never()).holdingAlerts(any(), any(), any(), any(), any(), any(), any(), any());
        verify(signals.evaluator, never()).candidateAlerts(any(), any(), any(), any(), any(), any(), any(), any());
        verify(signals.yahoo, never()).getQuote(anyString(), any());
        assertFalse(Files.exists(missing.getParent()));
        assertEquals(1, lines(output, "INFO", "Ledger holdings read for portfolio signals skipped"), output.getAll());
        assertLog(output);
    }

    // ---- AC-3：關注清單 ----

    private Watchlist watchlist(Path workbook, LedgerHoldingsSource source) throws Exception {
        Path symbols = Files.writeString(dir.resolve("stock-symbols.txt"), "ZZZ" + System.lineSeparator());
        return new Watchlist(new StockSymbolFileLoader(symbols.toString()), dir.resolve("portfolio.xlsx").toString(),
                workbook.toString(), new BigDecimal("3"), source);
    }

    @Test
    @DisplayName("AC-3：coreSymbols = {ZZZ, AAA, BBB}、heldSymbols = {AAA}、settingsSymbols = {AAA, BBB}；格式不對的代號不出現")
    void watchlist(CapturedOutput output) throws Exception {
        Watchlist watchlist = watchlist(garbled, sqlite());
        assertEquals(Set.of("ZZZ", "AAA", "BBB"), watchlist.coreSymbols());
        assertEquals(Set.of("AAA"), watchlist.heldSymbols());
        assertEquals(Set.of("AAA", "BBB"), watchlist.settingsSymbols());

        f.sql("INSERT INTO stocks (seq, ticker) VALUES (3, 'AB CD'), (4, 'TOOLONGTICK1')");
        assertEquals(Set.of("ZZZ", "AAA", "BBB"), watchlist.coreSymbols());
        assertEquals(Set.of("AAA", "BBB"), watchlist.settingsSymbols());
        assertEquals(Set.of("AAA"), watchlist.heldSymbols());
        assertLog(output);
    }

    @Test
    @DisplayName("AC-3：BBB 超賣成 −5 股（allowOversell）→ 不在 heldSymbols()")
    void oversoldIsNotHeld(CapturedOutput output) throws Exception {
        f.edit("transactions", "add", null,
                "{\"date\":\"2026-03-10\",\"type\":\"SELL\",\"ticker\":\"BBB\",\"shares\":5,\"price\":20,\"fee\":0}", true);
        assertEquals(-5, f.database().readPortfolio().holdings().stream()
                .filter(position -> position.ticker().equals("BBB")).findFirst().orElseThrow().shares(), 1e-9);
        Watchlist watchlist = watchlist(garbled, sqlite());
        assertEquals(Set.of("AAA"), watchlist.heldSymbols());
        assertEquals(Set.of("AAA", "BBB"), watchlist.settingsSymbols());
        assertLog(output);
    }

    // ---- AC-4：持股快照 ----

    private static final Instant AFTER_CLOSE = Instant.parse("2026-12-07T21:35:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 7);

    /** 收盤後排程與替身；reports 是報表資料夾。 */
    private static final class Snapshots {
        final YahooChartApi yahoo = mock(YahooChartApi.class);
        final SignalLog signalLog = mock(SignalLog.class);
        final ReportExporter exporter;
        final Path reports;
        final AfterCloseReportScheduler scheduler;

        Snapshots(Path reports, Path workbook, Path db, LedgerHoldingsSource source) {
            this.reports = reports;
            for (String ticker : List.of("AAA", "BBB")) {
                when(yahoo.getDailyBars(eq(ticker), eq(AFTER_CLOSE), eq(true))).thenReturn(bars());
            }
            EarningsCalendarService earnings = mock(EarningsCalendarService.class);
            when(earnings.upcoming(TODAY)).thenReturn(List.of());
            exporter = spy(new ReportExporter(new ExcelReportWriter(), true, reports.toString(),
                    "daily-briefing.xlsx", "premarket-summary.xlsx"));
            scheduler = new AfterCloseReportScheduler(yahoo, earnings, exporter, signalLog,
                    Clock.fixed(AFTER_CLOSE, ZoneOffset.UTC), workbook.toString(), new BigDecimal("2"),
                    new BigDecimal("1.5"), new LedgerDatabase(db.toString()), source);
        }

        /** 這一輪交給 Excel 的持股快照（「持股」工作表的列）。 */
        List<List<Object>> sheetRows() {
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<ReportExporter.HoldingSnapshot>> captor = ArgumentCaptor.forClass(List.class);
            verify(exporter).exportHoldings(eq(TODAY), captor.capture());
            return ReportExporter.holdingsSheets(TODAY, captor.getValue()).get(0).rows();
        }

        /** 60 根日 K，最後一根是 2026-12-07。 */
        private static List<DailyBar> bars() {
            List<DailyBar> bars = new ArrayList<>();
            for (int i = 59; i >= 0; i--) {
                BigDecimal price = new BigDecimal("12").add(new BigDecimal("0.01").multiply(BigDecimal.valueOf(60 - i)));
                bars.add(new DailyBar(TODAY.minusDays(i), price.add(new BigDecimal("0.2")),
                        price.subtract(new BigDecimal("0.2")), price, 1000));
            }
            return bars;
        }
    }

    /** 活頁簿每一格的文字（找代號用）。 */
    private static List<String> texts(Path file) throws Exception {
        List<String> texts = new ArrayList<>();
        try (InputStream in = Files.newInputStream(file); XSSFWorkbook book = new XSSFWorkbook(in)) {
            for (Sheet sheet : book) {
                for (Row row : sheet) {
                    for (Cell cell : row) {
                        if (cell.getCellType() == CellType.STRING) {
                            texts.add(cell.getStringCellValue());
                        }
                    }
                }
            }
        }
        return texts;
    }

    @Test
    @DisplayName("AC-4：holdings-snapshot.xlsx 與 holdings_snapshots 都只有 AAA 一列：持有股數 90、平均成本 10.677333…")
    void snapshot(CapturedOutput output) throws Exception {
        Snapshots snapshots = new Snapshots(dir.resolve("reports"), garbled, f.db(), sqlite());
        assertDoesNotThrow(snapshots.scheduler::afterClose);

        List<List<Object>> rows = snapshots.sheetRows();
        assertEquals(1, rows.size());
        assertEquals("AAA", rows.get(0).get(1));
        Path excel = snapshots.reports.resolve("holdings-snapshot.xlsx");
        List<String> texts = texts(excel);
        assertTrue(texts.contains("AAA"), texts.toString());
        assertFalse(texts.contains("BBB"), texts.toString());

        List<List<Object>> stored = LedgerTestDatabases.dump(f.db()).get("holdings_snapshots");
        assertEquals(1, stored.size());
        assertEquals("2026-12-07", stored.get(0).get(0));
        assertEquals("AAA", stored.get(0).get(1));
        assertEquals(90, ((Number) stored.get(0).get(2)).doubleValue(), 1e-9);
        assertEquals(AVERAGE, ((Number) stored.get(0).get(3)).doubleValue(), 1e-9);
        verify(snapshots.signalLog).updateReturns(any(), eq(TODAY));
        assertLog(output);
    }

    @Test
    @DisplayName("AC-4：資料庫是亂碼檔 → Excel 與資料庫都沒寫，updateReturns 有被呼叫，沒有丟例外")
    void snapshotWithGarbledDatabase(CapturedOutput output) throws Exception {
        LedgerSwitchFixture.garbled(f.db());
        byte[] bytes = Files.readAllBytes(f.db());
        Snapshots snapshots = new Snapshots(dir.resolve("reports"), garbled, f.db(), sqlite());
        assertDoesNotThrow(snapshots.scheduler::afterClose);
        verify(snapshots.exporter, never()).exportHoldings(any(), any());
        assertFalse(Files.exists(snapshots.reports.resolve("holdings-snapshot.xlsx")));
        assertArrayEquals(bytes, Files.readAllBytes(f.db()));
        assertEquals(Set.of("portfolio-ledger.db"), files(f.db().getParent()));
        verify(snapshots.signalLog).updateReturns(any(), eq(TODAY));
        assertEquals(1, lines(output, "WARN", "Ledger holdings read for the snapshot failed"), output.getAll());
        assertLog(output);
    }

    // ---- AC-5：模擬交易開戶 ----

    private PaperTradingFixture paperFixture(String name) throws Exception {
        return new PaperTradingFixture(Files.createDirectories(dir.resolve(name)));
    }

    private PaperTradingScheduler paper(PaperTradingFixture fixture, Path workbook, LedgerHoldingsSource source) {
        return new PaperTradingScheduler(fixture.yahoo, fixture.volatility, fixture.earnings, fixture.telegram,
                new ExcelReportWriter(), fixture.clock, fixture.settingsFile.toString(), fixture.reportsDir.toString(),
                "paper-trading.xlsx", workbook.toString(), source);
    }

    @Test
    @DisplayName("AC-5：範例帳本 → 開戶資金是網頁帳本的總資產 9,877.849（誤差 1e-6；帳戶照舊四捨五入到 0.01）")
    void paperTradingOpens(CapturedOutput output) throws Exception {
        PaperTradingFixture fixture = paperFixture("paper");
        PaperTradingScheduler scheduler = paper(fixture, garbled, sqlite());
        assertEquals(9877.849, scheduler.ledgerCapital().doubleValue(), 1e-6);
        scheduler.poll();
        assertNotNull(scheduler.account());
        assertEquals(0, new BigDecimal("9877.85").compareTo(scheduler.account().initialCapital()));
        assertTrue(Files.exists(fixture.reportFile()));
        assertLog(output);
    }

    @Test
    @DisplayName("AC-5：刪掉 AAA 的 prices 列 → 不開戶，兩輪 WARN 只有一行；補回 AAA = 13 → 下一輪開戶")
    void paperTradingWaitsForPrices(CapturedOutput output) throws Exception {
        f.sql("DELETE FROM prices WHERE ticker = 'AAA'");
        PaperTradingFixture fixture = paperFixture("paper");
        PaperTradingScheduler scheduler = paper(fixture, garbled, sqlite());
        assertDoesNotThrow(scheduler::poll);
        assertDoesNotThrow(scheduler::poll);
        assertNull(scheduler.account());
        assertFalse(Files.exists(fixture.reportFile()));
        assertEquals(1, lines(output, "WARN", "Paper trading account opening failed"), output.getAll());

        f.sql("INSERT INTO prices VALUES ('AAA', 13, '" + LedgerTestDatabases.PRICE_TIME + "')");
        scheduler.poll();
        assertNotNull(scheduler.account());
        assertEquals(0, new BigDecimal("9877.85").compareTo(scheduler.account().initialCapital()));
        assertEquals(1, lines(output, "INFO", "Paper trading account opening resumed"), output.getAll());
        assertLog(output);
    }

    // ---- AC-6：兩種模式結果相同 ----

    @Test
    @DisplayName("AC-6：E1 ＋ 範例帳本，xlsx 與 sqlite 模式的持股、候選、三個代號集合、快照的列、開戶資金都相同")
    void bothModesAgree() throws Exception {
        Path e1 = f.workbook();

        Signals xlsxSignals = new Signals(dir, e1, LedgerHoldingsSource.xlsx());
        Signals sqliteSignals = new Signals(dir, garbled, sqlite());
        xlsxSignals.scheduler.poll();
        sqliteSignals.scheduler.poll();
        PortfolioSheetReader.Holding a = xlsxSignals.holdings(1, 1).get(0);
        assertHolding(sqliteSignals.holdings(1, 1).get(0), a.symbol(), a.shares().doubleValue(),
                a.averageCost().doubleValue(), 1e-6);
        assertEquals(xlsxSignals.candidates(1, 1), sqliteSignals.candidates(1, 1));

        Watchlist xlsxList = watchlist(e1, LedgerHoldingsSource.xlsx());
        Watchlist sqliteList = watchlist(garbled, sqlite());
        assertEquals(xlsxList.coreSymbols(), sqliteList.coreSymbols());
        assertEquals(xlsxList.heldSymbols(), sqliteList.heldSymbols());
        assertEquals(xlsxList.settingsSymbols(), sqliteList.settingsSymbols());

        Path xlsxDb = LedgerTestDatabases.copy(f.db(), dir.resolve("xlsx-mode/portfolio-ledger.db"));
        Snapshots xlsxSnapshots = new Snapshots(dir.resolve("reports-xlsx"), e1, xlsxDb, LedgerHoldingsSource.xlsx());
        Snapshots sqliteSnapshots = new Snapshots(dir.resolve("reports-sqlite"), garbled, f.db(), sqlite());
        xlsxSnapshots.scheduler.afterClose();
        sqliteSnapshots.scheduler.afterClose();
        assertSameRows(xlsxSnapshots.sheetRows(), sqliteSnapshots.sheetRows());
        assertSameRows(LedgerTestDatabases.dump(xlsxDb).get("holdings_snapshots"),
                LedgerTestDatabases.dump(f.db()).get("holdings_snapshots"));

        PaperTradingScheduler xlsxPaper = paper(paperFixture("paper-xlsx"), e1,
                LedgerHoldingsSource.xlsx());
        PaperTradingScheduler sqlitePaper = paper(paperFixture("paper-sqlite"), garbled,
                sqlite());
        assertEquals(PortfolioSheetReader.readTotalAssetsUsd(e1).doubleValue(),
                sqlitePaper.ledgerCapital().doubleValue(), 1e-6);
        xlsxPaper.poll();
        sqlitePaper.poll();
        assertEquals(0, xlsxPaper.account().initialCapital().compareTo(sqlitePaper.account().initialCapital()));
    }

    /** 每一格相同：數字誤差 1e-6。 */
    private static void assertSameRows(List<List<Object>> expected, List<List<Object>> actual) {
        assertEquals(expected.size(), actual.size(), actual.toString());
        for (int r = 0; r < expected.size(); r++) {
            assertEquals(expected.get(r).size(), actual.get(r).size());
            for (int c = 0; c < expected.get(r).size(); c++) {
                Object want = expected.get(r).get(c);
                Object got = actual.get(r).get(c);
                if (want instanceof Number number) {
                    assertTrue(got instanceof Number, "row " + r + " column " + c);
                    assertEquals(number.doubleValue(), ((Number) got).doubleValue(), 1e-6, "row " + r + " column " + c);
                } else {
                    assertEquals(want, got, "row " + r + " column " + c);
                }
            }
        }
    }

    // ---- 代號格式 ----

    @Test
    @DisplayName("2.1：網頁帳本的代號格式和 PortfolioSheetReader.isTicker 相同")
    void tickerFormatAgrees() {
        for (String value : List.of("AAA", "BRK.B", "BF-B", "A", "ABCDEFGHIJ", "ABCDEFGHIJK", "AB CD", "TOOLONGTICK1",
                "1AB", "", " AAA ", "A_B", "a1", ".A", "Ａ")) {
            assertEquals(PortfolioSheetReader.isTicker(value), LedgerPortfolio.isTicker(value), value);
        }
    }
}
