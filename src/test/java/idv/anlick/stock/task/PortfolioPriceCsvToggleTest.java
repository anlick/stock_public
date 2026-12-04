package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.model.StockPrice;
import idv.anlick.stock.service.StockPriceProvider;
import idv.anlick.stock.service.StockSymbolFileLoader;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerReadSettings;
import idv.anlick.stock.service.ledger.LedgerSwitchFixture;
import idv.anlick.stock.service.ledger.LedgerTestDatabases;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 現價排程與 CSV（規格階段 4 第 5、6 節、AC-12～AC-14）與排程 bean 的條件（AC-1）。
 * 範例帳本 ＋ E1，報價是替身；全部是虛構資料，建立在測試的暫存資料夾，不連網。
 */
@ExtendWith(OutputCaptureExtension.class)
class PortfolioPriceCsvToggleTest {

    private static final Instant T = Instant.parse("2026-12-07T15:00:00Z");
    private static final String OLD_CSV = "Ticker,CurrentPrice,UpdatedAt\r\nAAA,1,\r\n";

    @TempDir
    static Path shared;
    private static LedgerSwitchFixture.Originals originals;

    @TempDir
    Path dir;
    private LedgerSwitchFixture f;

    @BeforeAll
    static void createOriginals() throws Exception {
        originals = LedgerSwitchFixture.originals(shared);
    }

    @BeforeEach
    void setUp() throws Exception {
        f = new LedgerSwitchFixture(dir.resolve("ledger"), originals);
    }

    private Path csv() {
        return dir.resolve("csv/portfolio-now-prices.csv");
    }

    private static StockPriceProvider quotes(Map<String, String> prices) {
        StockPriceProvider provider = mock(StockPriceProvider.class);
        Map<String, StockPrice> snapshot = new java.util.LinkedHashMap<>();
        prices.forEach((ticker, price) -> snapshot.put(ticker, new StockPrice(ticker, new BigDecimal(price), T)));
        when(provider.snapshot()).thenReturn(snapshot);
        return provider;
    }

    private StockSymbolFileLoader symbols(String content) throws Exception {
        return new StockSymbolFileLoader(Files.writeString(dir.resolve("stock-symbols.txt"), content).toString());
    }

    private PortfolioPriceCsvScheduler scheduler(StockPriceProvider provider, StockSymbolFileLoader symbols,
                                                 Path workbook, boolean csvEnabled, LedgerHoldingsSource source) {
        return new PortfolioPriceCsvScheduler(provider, symbols, workbook.toString(), csv().toString(),
                new LedgerDatabase(f.db().toString()), csvEnabled, source);
    }

    private static List<String> names(Path folder) throws Exception {
        try (Stream<Path> paths = Files.list(folder)) {
            return paths.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    // ---- AC-12 ----

    @Test
    @DisplayName("AC-12：CSV 關掉（xlsx 模式）→ prices 表照寫 AAA 13.5、BBB 21；既有的 CSV 位元組與修改時間不變、沒有 .tmp")
    void csvOffKeepsTheFile() throws Exception {
        Files.createDirectories(csv().getParent());
        Files.writeString(csv(), OLD_CSV, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(csv(), FileTime.from(Instant.parse("2026-12-01T00:00:00Z")));
        byte[] bytes = Files.readAllBytes(csv());
        FileTime modified = Files.getLastModifiedTime(csv());

        scheduler(quotes(Map.of("AAA", "13.5", "BBB", "21")), symbols(""), f.workbook(), false,
                LedgerHoldingsSource.xlsx()).scheduledExport();

        Map<String, List<Object>> prices = LedgerTestDatabases.prices(f.db());
        assertEquals(List.of(13.5, T.toString()), prices.get("AAA"));
        assertEquals(List.of(21.0, T.toString()), prices.get("BBB"));
        assertArrayEquals(bytes, Files.readAllBytes(csv()));
        assertEquals(modified, Files.getLastModifiedTime(csv()));
        assertEquals(List.of("portfolio-now-prices.csv"), names(csv().getParent()));
    }

    @Test
    @DisplayName("AC-12：CSV 關掉、CSV 原本不存在 → 跑完仍不存在")
    void csvOffCreatesNothing() throws Exception {
        scheduler(quotes(Map.of("AAA", "13.5", "BBB", "21")), symbols(""), f.workbook(), false,
                LedgerHoldingsSource.xlsx()).scheduledExport();
        assertFalse(Files.exists(csv().getParent()));
        assertEquals(List.of(13.5, T.toString()), LedgerTestDatabases.prices(f.db()).get("AAA"));
    }

    // ---- AC-13 ----

    @Test
    @DisplayName("AC-13：sqlite 模式 → CSV 依序 AAA、BBB（prices 表的 20 與時間）、ZZZ；prices 表 BBB 不變；log 沒提到 xlsx")
    void sqliteMode(CapturedOutput output) throws Exception {
        Path garbled = LedgerSwitchFixture.garbled(dir.resolve("garbled-xlsx/portfolio-now.xlsx"));
        scheduler(quotes(Map.of("AAA", "13.5", "ZZZ", "7")), symbols("ZZZ" + System.lineSeparator()), garbled, true,
                LedgerHoldingsSource.sqlite(f.database())).scheduledExport();

        assertEquals("Ticker,CurrentPrice,UpdatedAt\r\n"
                + "AAA,13.5," + T + "\r\n"
                + "BBB,20," + LedgerTestDatabases.PRICE_TIME + "\r\n"
                + "ZZZ,7," + T + "\r\n", Files.readString(csv(), StandardCharsets.UTF_8));
        Map<String, List<Object>> prices = LedgerTestDatabases.prices(f.db());
        assertEquals(List.of(13.5, T.toString()), prices.get("AAA"));
        assertEquals(List.of(7.0, T.toString()), prices.get("ZZZ"));
        assertEquals(List.of(20.0, LedgerTestDatabases.PRICE_TIME), prices.get("BBB"));
        assertFalse(output.getAll().contains("garbled-xlsx"), output.getAll());
        assertFalse(output.getAll().contains("portfolio-now.xlsx"), output.getAll());
    }

    @Test
    @DisplayName("2.2：sqlite 模式讀不到資料庫 → 沿用上一次的代號清單，WARN 只記一次")
    void sqliteKeepsTheLastList(CapturedOutput output) throws Exception {
        Path garbled = LedgerSwitchFixture.garbled(dir.resolve("garbled-xlsx/portfolio-now.xlsx"));
        PortfolioPriceCsvScheduler scheduler = scheduler(quotes(Map.of("AAA", "13.5", "ZZZ", "7")),
                symbols("ZZZ" + System.lineSeparator()), garbled, true, LedgerHoldingsSource.sqlite(f.database()));
        scheduler.scheduledExport();
        LedgerSwitchFixture.garbled(f.db());
        scheduler.scheduledExport();
        scheduler.scheduledExport();
        String content = Files.readString(csv(), StandardCharsets.UTF_8);
        assertTrue(content.startsWith("Ticker,CurrentPrice,UpdatedAt\r\nAAA,13.5,") && content.contains("\r\nBBB,")
                && content.contains("\r\nZZZ,7,"), content);
        assertEquals(1, output.getAll().lines()
                .filter(line -> line.contains("WARN") && line.contains("Ledger ticker list read failed")).count(),
                output.getAll());
        LedgerSwitchFixture.assertLogClean(output.getAll());
    }

    // ---- AC-14 ----

    @Test
    @DisplayName("AC-14：PortfolioPriceUpdateScheduler 與它的測試不存在；主程式沒有任何地方讀 direct-write-enabled")
    void directWriteIsGone() throws Exception {
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("idv.anlick.stock.task.PortfolioPriceUpdateScheduler"));
        assertFalse(Files.exists(Path.of("src/main/java/idv/anlick/stock/task/PortfolioPriceUpdateScheduler.java")));
        assertFalse(Files.exists(Path.of("src/test/java/idv/anlick/stock/task/PortfolioPriceUpdateSchedulerTest.java")));
        try (Stream<Path> sources = Files.walk(Path.of("src/main"))) {
            for (Path source : sources.filter(Files::isRegularFile).toList()) {
                String text = Files.readString(source, StandardCharsets.UTF_8);
                assertFalse(text.contains("direct-write-enabled") || text.contains("PortfolioPriceUpdateScheduler"),
                        source.toString());
            }
        }
    }

    /** 現價排程、讀取來源、每日比對的 context（外部依賴是替身）。 */
    private ApplicationContextRunner runner() throws Exception {
        StockSymbolFileLoader symbols = symbols("");
        return new ApplicationContextRunner()
                .withBean(StockPriceProvider.class, () -> quotes(Map.of("AAA", "13.5", "BBB", "21")))
                .withBean(StockSymbolFileLoader.class, () -> symbols)
                .withBean(TelegramApi.class, () -> mock(TelegramApi.class))
                .withBean(Clock.class, () -> LedgerSwitchFixture.COMPARE_CLOCK)
                .withUserConfiguration(LedgerReadSettings.class, LedgerDatabase.class, LedgerHoldingsSource.class,
                        PortfolioWorkbookSide.class, PortfolioPriceCsvScheduler.class, LedgerCompareScheduler.class)
                .withPropertyValues(
                        "stock.portfolio-now.file-path=" + f.workbook(),
                        "stock.portfolio-now.prices-csv-path=" + csv(),
                        "stock.ledger.db-file=" + f.db());
    }

    @Test
    @DisplayName("AC-14：設 direct-write-enabled=true 啟動 context → 成功，沒有任何 bean 寫 xlsx")
    void directWriteSettingIsIgnored() throws Exception {
        byte[] bytes = Files.readAllBytes(f.workbook());
        FileTime modified = Files.getLastModifiedTime(f.workbook());
        runner().withPropertyValues("stock.portfolio-now.direct-write-enabled=true").run(context -> {
            assertNull(context.getStartupFailure());
            context.getBean(PortfolioPriceCsvScheduler.class).scheduledExport();
            context.getBean(LedgerCompareScheduler.class).compare();
        });
        assertArrayEquals(bytes, Files.readAllBytes(f.workbook()));
        assertEquals(modified, Files.getLastModifiedTime(f.workbook()));
        assertEquals(List.of(13.5, T.toString()), LedgerTestDatabases.prices(f.db()).get("AAA"));
    }

    @Test
    @DisplayName("AC-1：compare.enabled=false → 每日比對的 bean 不存在；csv-export-enabled=false → 現價排程的 bean 仍存在")
    void beanConditions() throws Exception {
        runner().run(context -> {
            assertEquals(1, context.getBeansOfType(LedgerCompareScheduler.class).size());
            assertEquals(1, context.getBeansOfType(PortfolioPriceCsvScheduler.class).size());
        });
        runner().withPropertyValues("stock.ledger.compare.enabled=false").run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.getBeansOfType(LedgerCompareScheduler.class).isEmpty());
        });
        runner().withPropertyValues("stock.portfolio-now.csv-export-enabled=false").run(context -> {
            assertEquals(1, context.getBeansOfType(PortfolioPriceCsvScheduler.class).size());
            context.getBean(PortfolioPriceCsvScheduler.class).scheduledExport();
        });
        assertFalse(Files.exists(csv()));
        assertEquals(List.of(21.0, T.toString()), LedgerTestDatabases.prices(f.db()).get("BBB"));
    }
}
