package idv.anlick.stock.task;

import idv.anlick.stock.model.StockPrice;
import idv.anlick.stock.service.StockPriceProvider;
import idv.anlick.stock.service.StockSymbolFileLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
@ConditionalOnProperty(
        name = "stock.portfolio-now.csv-export-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class PortfolioPriceCsvScheduler {

    private static final Logger log =
            LoggerFactory.getLogger(PortfolioPriceCsvScheduler.class);

    private final StockPriceProvider stockPriceProvider;
    private final StockSymbolFileLoader symbolFileLoader;
    private final Path portfolioFile;
    private final Path pricesCsvFile;

    private volatile List<PortfolioTickerReader.TickerEntry> lastKnownTickers = List.of();
    private volatile Set<String> lastKnownConfiguredSymbols = Set.of();
    private volatile boolean workbookReadWarningActive;
    private volatile boolean symbolFileReadWarningActive;

    public PortfolioPriceCsvScheduler(
            StockPriceProvider stockPriceProvider,
            StockSymbolFileLoader symbolFileLoader,
            @Value("${stock.portfolio-now.file-path:./portfolio-now.xlsx}")
            String portfolioFile,
            @Value("${stock.portfolio-now.prices-csv-path:./portfolio-now-prices.csv}")
            String pricesCsvFile) {
        this.stockPriceProvider = stockPriceProvider;
        this.symbolFileLoader = symbolFileLoader;
        this.portfolioFile = Path.of(portfolioFile).toAbsolutePath().normalize();
        this.pricesCsvFile = Path.of(pricesCsvFile).toAbsolutePath().normalize();
    }

    @Scheduled(
            fixedDelayString = "${stock.portfolio-now.csv-update-delay-ms:30000}",
            initialDelayString = "${stock.portfolio-now.csv-initial-delay-ms:5000}")
    public void scheduledExport() {
        try {
            ExportResult result = exportPrices();
            if (result.fileChanged()) {
                log.info("Exported prices for {}/{} tickers to {} ({} retained)",
                        result.pricedTickerCount(), result.tickerCount(),
                        pricesCsvFile, result.retainedPriceCount());
            } else {
                log.debug("Price CSV is unchanged: {}", pricesCsvFile);
            }
        } catch (IOException e) {
            log.warn("Cannot export current prices to {}; the next schedule will retry: {}",
                    pricesCsvFile, e.getMessage());
        }
    }

    public ExportResult exportPrices() throws IOException {
        Map<String, StockPrice> priceSnapshot = stockPriceProvider.snapshot();
        Map<String, RetainedPrice> previousPrices = readPreviousPrices();
        List<PortfolioTickerReader.TickerEntry> tickers =
                resolveTickers(priceSnapshot, previousPrices);
        CsvContent csvContent = createCsv(tickers, priceSnapshot, previousPrices);
        boolean fileChanged = writeAtomicallyIfChanged(csvContent.content());
        return new ExportResult(
                tickers.size(),
                csvContent.pricedTickerCount(),
                csvContent.retainedPriceCount(),
                fileChanged);
    }

    Path getPricesCsvFile() {
        return pricesCsvFile;
    }

    private List<PortfolioTickerReader.TickerEntry> resolveTickers(
            Map<String, StockPrice> priceSnapshot,
            Map<String, RetainedPrice> previousPrices) {
        List<PortfolioTickerReader.TickerEntry> settingsTickers = List.of();
        try {
            List<PortfolioTickerReader.TickerEntry> tickers =
                    PortfolioTickerReader.read(portfolioFile);
            if (!tickers.isEmpty()) {
                lastKnownTickers = tickers;
                settingsTickers = tickers;
                if (workbookReadWarningActive) {
                    log.info("Portfolio ticker list is readable again: {}", portfolioFile);
                    workbookReadWarningActive = false;
                }
            }
        } catch (IOException e) {
            if (!workbookReadWarningActive) {
                log.warn("Cannot read tickers from {}; using the last known list or price cache: {}",
                        portfolioFile, e.getMessage());
                workbookReadWarningActive = true;
            }
        }

        if (settingsTickers.isEmpty() && !lastKnownTickers.isEmpty()) {
            settingsTickers = lastKnownTickers;
        }

        Map<String, PortfolioTickerReader.TickerEntry> mergedTickers =
                new LinkedHashMap<>();
        for (PortfolioTickerReader.TickerEntry tickerEntry : settingsTickers) {
            mergedTickers.putIfAbsent(
                    normalizeTicker(tickerEntry.ticker()), tickerEntry);
        }

        resolveConfiguredSymbols(priceSnapshot).stream()
                .sorted(Comparator.naturalOrder())
                .filter(symbol -> hasUsablePrice(priceSnapshot.get(symbol))
                        || previousPrices.containsKey(symbol))
                .forEach(symbol -> mergedTickers.putIfAbsent(
                        symbol,
                        new PortfolioTickerReader.TickerEntry(symbol, null)));

        if (mergedTickers.isEmpty()) {
            priceSnapshot.keySet().stream()
                    .sorted(Comparator.naturalOrder())
                    .forEach(symbol -> mergedTickers.putIfAbsent(
                            normalizeTicker(symbol),
                            new PortfolioTickerReader.TickerEntry(symbol, null)));
        }
        return List.copyOf(mergedTickers.values());
    }

    private Set<String> resolveConfiguredSymbols(
            Map<String, StockPrice> priceSnapshot) {
        try {
            Set<String> symbols = symbolFileLoader.load();
            lastKnownConfiguredSymbols = symbols;
            if (symbolFileReadWarningActive) {
                log.info("Stock symbol file is readable again: {}",
                        symbolFileLoader.getSymbolsFile());
                symbolFileReadWarningActive = false;
            }
            return symbols;
        } catch (IOException e) {
            if (!symbolFileReadWarningActive) {
                log.warn("Cannot read {}; using the last known symbols or price cache: {}",
                        symbolFileLoader.getSymbolsFile(), e.getMessage());
                symbolFileReadWarningActive = true;
            }
        }

        if (!lastKnownConfiguredSymbols.isEmpty()) {
            return lastKnownConfiguredSymbols;
        }
        return Set.copyOf(priceSnapshot.keySet());
    }

    private String normalizeTicker(String ticker) {
        return ticker.strip().toUpperCase(Locale.ROOT);
    }

    private CsvContent createCsv(
            List<PortfolioTickerReader.TickerEntry> tickers,
            Map<String, StockPrice> priceSnapshot,
            Map<String, RetainedPrice> previousPrices) {
        StringBuilder csv = new StringBuilder("Ticker,CurrentPrice,UpdatedAt\r\n");
        int pricedTickerCount = 0;
        int retainedPriceCount = 0;

        for (PortfolioTickerReader.TickerEntry tickerEntry : tickers) {
            String ticker = tickerEntry.ticker();
            String normalizedTicker = normalizeTicker(ticker);
            StockPrice stockPrice =
                    priceSnapshot.get(normalizedTicker);
            String currentPrice = "";
            String updatedAt = "";
            if (hasUsablePrice(stockPrice)) {
                currentPrice = stockPrice.currentPrice().toPlainString();
                if (stockPrice.fetchedAt() != null) {
                    updatedAt = stockPrice.fetchedAt().toString();
                }
                pricedTickerCount++;
            } else {
                RetainedPrice retainedPrice = previousPrices.get(normalizedTicker);
                if (retainedPrice != null) {
                    currentPrice = retainedPrice.currentPrice();
                    updatedAt = retainedPrice.updatedAt();
                    pricedTickerCount++;
                    retainedPriceCount++;
                } else if (tickerEntry.currentPrice() != null) {
                    currentPrice = tickerEntry.currentPrice().toPlainString();
                    pricedTickerCount++;
                    retainedPriceCount++;
                }
            }

            csv.append(escapeCsv(ticker))
                    .append(',')
                    .append(escapeCsv(currentPrice))
                    .append(',')
                    .append(escapeCsv(updatedAt))
                    .append("\r\n");
        }
        return new CsvContent(
                csv.toString(), pricedTickerCount, retainedPriceCount);
    }

    private Map<String, RetainedPrice> readPreviousPrices() throws IOException {
        if (!Files.exists(pricesCsvFile)) {
            return Map.of();
        }

        List<String> lines = Files.readAllLines(pricesCsvFile, StandardCharsets.UTF_8);
        Map<String, RetainedPrice> prices = new LinkedHashMap<>();
        for (int index = 1; index < lines.size(); index++) {
            List<String> fields = parseCsvLine(lines.get(index));
            if (fields.size() < 2
                    || fields.get(0).isBlank()
                    || fields.get(1).isBlank()) {
                continue;
            }
            prices.put(
                    fields.get(0).strip().toUpperCase(Locale.ROOT),
                    new RetainedPrice(
                            fields.get(1),
                            fields.size() >= 3 ? fields.get(2) : ""));
        }
        return Map.copyOf(prices);
    }

    private List<String> parseCsvLine(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int index = 0; index < line.length(); index++) {
            char character = line.charAt(index);
            if (character == '"') {
                if (quoted
                        && index + 1 < line.length()
                        && line.charAt(index + 1) == '"') {
                    field.append('"');
                    index++;
                } else {
                    quoted = !quoted;
                }
            } else if (character == ',' && !quoted) {
                fields.add(field.toString());
                field.setLength(0);
            } else {
                field.append(character);
            }
        }
        fields.add(field.toString());
        return fields;
    }

    private boolean hasUsablePrice(StockPrice stockPrice) {
        return stockPrice != null
                && stockPrice.currentPrice() != null
                && stockPrice.currentPrice().compareTo(BigDecimal.ZERO) > 0;
    }

    private String escapeCsv(String value) {
        if (value.indexOf(',') < 0
                && value.indexOf('"') < 0
                && value.indexOf('\r') < 0
                && value.indexOf('\n') < 0) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }

    private boolean writeAtomicallyIfChanged(String content) throws IOException {
        byte[] newContent = content.getBytes(StandardCharsets.UTF_8);
        if (Files.exists(pricesCsvFile)
                && Arrays.equals(newContent, Files.readAllBytes(pricesCsvFile))) {
            return false;
        }

        Path parent = pricesCsvFile.getParent();
        if (parent == null) {
            throw new IOException("Price CSV has no parent directory: " + pricesCsvFile);
        }
        Files.createDirectories(parent);

        Path temporaryFile = Files.createTempFile(
                parent, pricesCsvFile.getFileName().toString() + ".", ".tmp");
        try {
            Files.write(temporaryFile, newContent);
            try {
                Files.move(temporaryFile, pricesCsvFile,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporaryFile, pricesCsvFile,
                        StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporaryFile);
        }
        return true;
    }

    public record ExportResult(
            int tickerCount,
            int pricedTickerCount,
            int retainedPriceCount,
            boolean fileChanged) {
    }

    private record CsvContent(
            String content,
            int pricedTickerCount,
            int retainedPriceCount) {
    }

    private record RetainedPrice(String currentPrice, String updatedAt) {
    }
}
