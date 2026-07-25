package idv.anlick.stock.task;

import idv.anlick.stock.model.StockPrice;
import idv.anlick.stock.service.StockPriceProvider;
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
import java.util.Locale;
import java.util.Map;

@Component
@ConditionalOnProperty(
        name = "stock.portfolio-now.csv-export-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class PortfolioPriceCsvScheduler {

    private static final Logger log =
            LoggerFactory.getLogger(PortfolioPriceCsvScheduler.class);

    private final StockPriceProvider stockPriceProvider;
    private final Path portfolioFile;
    private final Path pricesCsvFile;

    private volatile List<String> lastKnownTickers = List.of();
    private volatile boolean workbookReadWarningActive;

    public PortfolioPriceCsvScheduler(
            StockPriceProvider stockPriceProvider,
            @Value("${stock.portfolio-now.file-path:./portfolio-now.xlsx}")
            String portfolioFile,
            @Value("${stock.portfolio-now.prices-csv-path:./portfolio-now-prices.csv}")
            String pricesCsvFile) {
        this.stockPriceProvider = stockPriceProvider;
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
                log.info("Exported {}/{} current prices to {}",
                        result.pricedTickerCount(), result.tickerCount(), pricesCsvFile);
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
        List<String> tickers = resolveTickers(priceSnapshot);
        CsvContent csvContent = createCsv(tickers, priceSnapshot);
        boolean fileChanged = writeAtomicallyIfChanged(csvContent.content());
        return new ExportResult(
                tickers.size(), csvContent.pricedTickerCount(), fileChanged);
    }

    Path getPricesCsvFile() {
        return pricesCsvFile;
    }

    private List<String> resolveTickers(Map<String, StockPrice> priceSnapshot) {
        try {
            List<String> tickers = PortfolioTickerReader.read(portfolioFile);
            if (!tickers.isEmpty()) {
                lastKnownTickers = tickers;
                if (workbookReadWarningActive) {
                    log.info("Portfolio ticker list is readable again: {}", portfolioFile);
                    workbookReadWarningActive = false;
                }
                return tickers;
            }
        } catch (IOException e) {
            if (!workbookReadWarningActive) {
                log.warn("Cannot read tickers from {}; using the last known list or price cache: {}",
                        portfolioFile, e.getMessage());
                workbookReadWarningActive = true;
            }
        }

        if (!lastKnownTickers.isEmpty()) {
            return lastKnownTickers;
        }

        List<String> cachedTickers = new ArrayList<>(priceSnapshot.keySet());
        cachedTickers.sort(Comparator.naturalOrder());
        return List.copyOf(cachedTickers);
    }

    private CsvContent createCsv(
            List<String> tickers, Map<String, StockPrice> priceSnapshot) {
        StringBuilder csv = new StringBuilder("Ticker,CurrentPrice,UpdatedAt\r\n");
        int pricedTickerCount = 0;

        for (String ticker : tickers) {
            StockPrice stockPrice =
                    priceSnapshot.get(ticker.strip().toUpperCase(Locale.ROOT));
            String currentPrice = "";
            String updatedAt = "";
            if (hasUsablePrice(stockPrice)) {
                currentPrice = stockPrice.currentPrice().toPlainString();
                if (stockPrice.fetchedAt() != null) {
                    updatedAt = stockPrice.fetchedAt().toString();
                }
                pricedTickerCount++;
            }

            csv.append(escapeCsv(ticker))
                    .append(',')
                    .append(escapeCsv(currentPrice))
                    .append(',')
                    .append(escapeCsv(updatedAt))
                    .append("\r\n");
        }
        return new CsvContent(csv.toString(), pricedTickerCount);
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
            boolean fileChanged) {
    }

    private record CsvContent(String content, int pricedTickerCount) {
    }
}
