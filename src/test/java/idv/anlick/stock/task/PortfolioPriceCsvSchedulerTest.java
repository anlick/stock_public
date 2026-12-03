package idv.anlick.stock.task;

import idv.anlick.stock.model.StockPrice;
import idv.anlick.stock.service.StockPriceProvider;
import idv.anlick.stock.service.StockSymbolFileLoader;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PortfolioPriceCsvSchedulerTest {

    @TempDir
    Path tempDir;

    @Test
    void exportsSettingsTickersInOrderWithPricesAndTimestamps() throws Exception {
        Path portfolioFile = tempDir.resolve("portfolio-now.xlsx");
        createWorkbook(
                portfolioFile,
                Map.of("TTD", new BigDecimal("17.06")),
                "NOK", "TTD");
        Path csvFile = tempDir.resolve("portfolio-now-prices.csv");
        Path symbolsFile = createSymbolsFile("NOK", "TTD");

        StockPriceProvider provider = mock(StockPriceProvider.class);
        when(provider.snapshot()).thenReturn(Map.of(
                "NOK", new StockPrice(
                        "NOK", new BigDecimal("9.37"),
                        Instant.parse("2026-07-25T01:02:03Z"))));

        PortfolioPriceCsvScheduler scheduler =
                new PortfolioPriceCsvScheduler(
                        provider,
                        new StockSymbolFileLoader(symbolsFile.toString()),
                        portfolioFile.toString(),
                        csvFile.toString(),
                        noLedger());

        PortfolioPriceCsvScheduler.ExportResult first = scheduler.exportPrices();
        PortfolioPriceCsvScheduler.ExportResult second = scheduler.exportPrices();

        assertEquals(2, first.tickerCount());
        assertEquals(2, first.pricedTickerCount());
        assertEquals(1, first.retainedPriceCount());
        assertTrue(first.fileChanged());
        assertFalse(second.fileChanged());
        assertEquals(csvFile.toAbsolutePath().normalize(), scheduler.getPricesCsvFile());
        assertEquals(
                "Ticker,CurrentPrice,UpdatedAt\r\n"
                        + "NOK,9.37,2026-07-25T01:02:03Z\r\n"
                        + "TTD,17.06,\r\n",
                Files.readString(csvFile, StandardCharsets.UTF_8));
    }

    @Test
    void keepsUsingLastKnownTickersWhenWorkbookBecomesUnavailable() throws Exception {
        Path portfolioFile = tempDir.resolve("portfolio-now.xlsx");
        createWorkbook(
                portfolioFile,
                Map.of("TTD", new BigDecimal("17.06")),
                "NOK", "TTD");
        Path csvFile = tempDir.resolve("portfolio-now-prices.csv");
        Path symbolsFile = createSymbolsFile("NOK", "TTD");

        StockPriceProvider provider = mock(StockPriceProvider.class);
        when(provider.snapshot())
                .thenReturn(Map.of(
                        "NOK", new StockPrice(
                                "NOK", new BigDecimal("9.37"), Instant.EPOCH),
                        "SMCI", new StockPrice(
                                "SMCI", new BigDecimal("50.25"), Instant.EPOCH)))
                .thenReturn(Map.of());
        PortfolioPriceCsvScheduler scheduler =
                new PortfolioPriceCsvScheduler(
                        provider,
                        new StockSymbolFileLoader(symbolsFile.toString()),
                        portfolioFile.toString(),
                        csvFile.toString(),
                        noLedger());

        scheduler.exportPrices();
        Files.delete(portfolioFile);
        PortfolioPriceCsvScheduler.ExportResult result = scheduler.exportPrices();

        assertEquals(2, result.tickerCount());
        assertEquals(2, result.pricedTickerCount());
        assertEquals(2, result.retainedPriceCount());
        String csv = Files.readString(csvFile, StandardCharsets.UTF_8);
        assertTrue(csv.contains("NOK,9.37,1970-01-01T00:00:00Z"));
        assertTrue(csv.contains("TTD,17.06,"));
        assertFalse(csv.contains("SMCI"));
    }

    @Test
    void keepsThePreviousCsvPriceWhenAQuoteIsMissing() throws Exception {
        Path portfolioFile = tempDir.resolve("portfolio-now.xlsx");
        createWorkbook(
                portfolioFile,
                Map.of("TTD", new BigDecimal("17.06")),
                "TTD");
        Path csvFile = tempDir.resolve("portfolio-now-prices.csv");
        Path symbolsFile = createSymbolsFile("TTD");
        Files.writeString(
                csvFile,
                "Ticker,CurrentPrice,UpdatedAt\r\n"
                        + "TTD,18.50,2026-07-25T03:00:00Z\r\n",
                StandardCharsets.UTF_8);

        StockPriceProvider provider = mock(StockPriceProvider.class);
        when(provider.snapshot()).thenReturn(Map.of());

        PortfolioPriceCsvScheduler.ExportResult result =
                new PortfolioPriceCsvScheduler(
                        provider,
                        new StockSymbolFileLoader(symbolsFile.toString()),
                        portfolioFile.toString(),
                        csvFile.toString(),
                        noLedger())
                        .exportPrices();

        assertEquals(1, result.pricedTickerCount());
        assertEquals(1, result.retainedPriceCount());
        assertFalse(result.fileChanged());
        assertTrue(Files.readString(csvFile, StandardCharsets.UTF_8)
                .contains("TTD,18.50,2026-07-25T03:00:00Z"));
    }

    @Test
    void appendsConfiguredSymbolWhenAUsablePriceIsAvailable() throws Exception {
        Path portfolioFile = tempDir.resolve("portfolio-now.xlsx");
        createWorkbook(portfolioFile, Map.of(), "NOK");
        Path csvFile = tempDir.resolve("portfolio-now-prices.csv");
        Path symbolsFile = createSymbolsFile("NOK", "META");

        StockPriceProvider provider = mock(StockPriceProvider.class);
        when(provider.snapshot()).thenReturn(Map.of(
                "NOK", new StockPrice(
                        "NOK", new BigDecimal("9.37"), Instant.EPOCH),
                "META", new StockPrice(
                        "META", new BigDecimal("750.25"), Instant.EPOCH)));

        PortfolioPriceCsvScheduler.ExportResult result =
                new PortfolioPriceCsvScheduler(
                        provider,
                        new StockSymbolFileLoader(symbolsFile.toString()),
                        portfolioFile.toString(),
                        csvFile.toString(),
                        noLedger())
                        .exportPrices();

        assertEquals(2, result.tickerCount());
        String csv = Files.readString(csvFile, StandardCharsets.UTF_8);
        assertTrue(csv.contains("NOK,9.37,"));
        assertTrue(csv.contains("META,750.25,"));
        assertTrue(csv.indexOf("NOK,") < csv.indexOf("META,"));
    }

    @Test
    void doesNotAppendConfiguredSymbolBeforeItsFirstUsablePrice() throws Exception {
        Path portfolioFile = tempDir.resolve("portfolio-now.xlsx");
        createWorkbook(portfolioFile, Map.of(), "NOK");
        Path csvFile = tempDir.resolve("portfolio-now-prices.csv");
        Path symbolsFile = createSymbolsFile("NOK", "META");

        StockPriceProvider provider = mock(StockPriceProvider.class);
        when(provider.snapshot()).thenReturn(Map.of(
                "NOK", new StockPrice(
                        "NOK", new BigDecimal("9.37"), Instant.EPOCH)));

        PortfolioPriceCsvScheduler.ExportResult result =
                new PortfolioPriceCsvScheduler(
                        provider,
                        new StockSymbolFileLoader(symbolsFile.toString()),
                        portfolioFile.toString(),
                        csvFile.toString(),
                        noLedger())
                        .exportPrices();

        assertEquals(1, result.tickerCount());
        assertFalse(Files.readString(csvFile, StandardCharsets.UTF_8)
                .contains("META"));
    }

    @Test
    void retainsConfiguredSymbolWhenItsLatestQuoteIsMissing() throws Exception {
        Path portfolioFile = tempDir.resolve("portfolio-now.xlsx");
        createWorkbook(portfolioFile, Map.of(), "NOK");
        Path csvFile = tempDir.resolve("portfolio-now-prices.csv");
        Files.writeString(
                csvFile,
                "Ticker,CurrentPrice,UpdatedAt\r\n"
                        + "NOK,9.37,2026-07-25T03:00:00Z\r\n"
                        + "META,740.10,2026-07-25T03:00:00Z\r\n",
                StandardCharsets.UTF_8);
        Path symbolsFile = createSymbolsFile("NOK", "META");

        StockPriceProvider provider = mock(StockPriceProvider.class);
        when(provider.snapshot()).thenReturn(Map.of(
                "NOK", new StockPrice(
                        "NOK", new BigDecimal("9.50"), Instant.EPOCH)));

        PortfolioPriceCsvScheduler.ExportResult result =
                new PortfolioPriceCsvScheduler(
                        provider,
                        new StockSymbolFileLoader(symbolsFile.toString()),
                        portfolioFile.toString(),
                        csvFile.toString(),
                        noLedger())
                        .exportPrices();

        assertEquals(2, result.tickerCount());
        assertEquals(1, result.retainedPriceCount());
        assertTrue(Files.readString(csvFile, StandardCharsets.UTF_8)
                .contains("META,740.10,2026-07-25T03:00:00Z"));
    }

    @Test
    void readsTickersFromTheRealPortfolioWorkbook() throws Exception {
        Path source = Path.of("portfolio-now.xlsx").toAbsolutePath().normalize();
        assumeTrue(Files.exists(source));
        int workbookTickerCount = PortfolioTickerReader.read(source).size();
        Path csvFile = tempDir.resolve("portfolio-now-prices.csv");
        Path symbolsFile = createSymbolsFile("NOK");

        StockPriceProvider provider = mock(StockPriceProvider.class);
        when(provider.snapshot()).thenReturn(Map.of(
                "NOK", new StockPrice(
                        "NOK", new BigDecimal("99.99"),
                        Instant.parse("2026-07-25T02:00:00Z"))));

        PortfolioPriceCsvScheduler.ExportResult result =
                new PortfolioPriceCsvScheduler(
                        provider,
                        new StockSymbolFileLoader(symbolsFile.toString()),
                        source.toString(),
                        csvFile.toString(),
                        noLedger())
                        .exportPrices();

        assertEquals(workbookTickerCount, result.tickerCount());
        assertTrue(result.pricedTickerCount() >= 1);
        assertTrue(Files.readString(csvFile, StandardCharsets.UTF_8)
                .startsWith("Ticker,CurrentPrice,UpdatedAt\r\nNOK,99.99,"));
    }

    /** 不存在的 SQLite 帳本：這些測試只看 CSV（寫進資料庫的部分在 PortfolioPriceLedgerTest）。 */
    private LedgerDatabase noLedger() {
        return new LedgerDatabase(tempDir.resolve("data/portfolio-ledger.db").toString());
    }

    private Path createSymbolsFile(String... symbols) throws Exception {
        Path symbolsFile = tempDir.resolve("stock-symbols.txt");
        Files.writeString(
                symbolsFile,
                String.join(System.lineSeparator(), symbols)
                        + System.lineSeparator(),
                StandardCharsets.UTF_8);
        return symbolsFile;
    }

    private void createWorkbook(
            Path portfolioFile,
            Map<String, BigDecimal> existingPrices,
            String... tickers) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet settings = workbook.createSheet("Settings");
            Row header = settings.createRow(0);
            header.createCell(0).setCellValue("Ticker");
            header.createCell(7).setCellValue("即時價格");
            for (int index = 0; index < tickers.length; index++) {
                Row row = settings.createRow(index + 1);
                row.createCell(0).setCellValue(tickers[index]);
                BigDecimal existingPrice = existingPrices.get(tickers[index]);
                if (existingPrice != null) {
                    row.createCell(7).setCellValue(existingPrice.doubleValue());
                }
            }
            try (OutputStream output = Files.newOutputStream(portfolioFile)) {
                workbook.write(output);
            }
        }
    }
}
