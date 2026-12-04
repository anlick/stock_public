package idv.anlick.stock.task;

import idv.anlick.stock.model.StockPrice;
import idv.anlick.stock.service.StockPriceProvider;
import idv.anlick.stock.service.StockSymbolFileLoader;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerDatabaseException;
import idv.anlick.stock.service.ledger.LedgerPortfolio;
import idv.anlick.stock.service.ledger.LedgerProblemLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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

/**
 * 現價排程：每一輪把現價寫進 SQLite 帳本的 prices 表（給網頁與 {@code read-from=sqlite} 的計算）；
 * {@code stock.portfolio-now.csv-export-enabled=true} 時同一輪也寫成 CSV（給 Calc 的 LivePrices 連結）。
 * <ul>
 *   <li>代號清單：股票清單（依讀取來源 {@code stock.ledger.read-from}：portfolio-now.xlsx 的 Settings，或網頁帳本）
 *       ∪ stock-symbols.txt（有報價或 CSV 有舊價格才加）。讀不到時沿用上一次的清單。</li>
 *   <li>CSV 關掉時完全不碰 CSV：不讀、不建立、不修改、不刪除，也不產生暫存檔。</li>
 *   <li>CSV 的備用價格（沒有報價、CSV 也沒有舊價格時）：xlsx 是 Settings 的「即時價格」；sqlite 是 prices 表那一檔的
 *       價格與更新時間。</li>
 * </ul>
 * 兩邊的失敗互不影響，任何例外都不會傳出排程方法。資料庫的 log 只印筆數與檔案路徑，不印價格。
 */
@Component
public class PortfolioPriceCsvScheduler {

    private static final Logger log =
            LoggerFactory.getLogger(PortfolioPriceCsvScheduler.class);

    private final StockPriceProvider stockPriceProvider;
    private final StockSymbolFileLoader symbolFileLoader;
    private final Path portfolioFile;
    private final Path pricesCsvFile;
    private final LedgerDatabase ledgerDatabase;
    private final LedgerProblemLog ledgerProblems = new LedgerProblemLog(log, "Ledger price write");
    private final boolean csvExportEnabled;
    private final LedgerHoldingsSource source;
    private final LedgerProblemLog tickerProblems = new LedgerProblemLog(log, "Ledger ticker list read");

    private volatile List<PortfolioTickerReader.TickerEntry> lastKnownTickers = List.of();
    /** sqlite：上一次讀到的 prices 表（CSV 的備用價格）。 */
    private volatile Map<String, LedgerPortfolio.LivePrice> lastKnownLedgerPrices = Map.of();
    private volatile Set<String> lastKnownConfiguredSymbols = Set.of();
    private volatile boolean workbookReadWarningActive;
    private volatile boolean symbolFileReadWarningActive;

    /** 寫 CSV、代號讀 portfolio-now.xlsx（舊做法；測試用）。 */
    public PortfolioPriceCsvScheduler(
            StockPriceProvider stockPriceProvider,
            StockSymbolFileLoader symbolFileLoader,
            String portfolioFile,
            String pricesCsvFile,
            LedgerDatabase ledgerDatabase) {
        this(stockPriceProvider, symbolFileLoader, portfolioFile, pricesCsvFile, ledgerDatabase, true,
                LedgerHoldingsSource.xlsx());
    }

    @Autowired
    public PortfolioPriceCsvScheduler(
            StockPriceProvider stockPriceProvider,
            StockSymbolFileLoader symbolFileLoader,
            @Value("${stock.portfolio-now.file-path:./portfolio-now.xlsx}")
            String portfolioFile,
            @Value("${stock.portfolio-now.prices-csv-path:./portfolio-now-prices.csv}")
            String pricesCsvFile,
            LedgerDatabase ledgerDatabase,
            @Value("${stock.portfolio-now.csv-export-enabled:true}") boolean csvExportEnabled,
            LedgerHoldingsSource source) {
        this.stockPriceProvider = stockPriceProvider;
        this.symbolFileLoader = symbolFileLoader;
        this.portfolioFile = Path.of(portfolioFile).toAbsolutePath().normalize();
        this.pricesCsvFile = Path.of(pricesCsvFile).toAbsolutePath().normalize();
        this.ledgerDatabase = ledgerDatabase;
        this.csvExportEnabled = csvExportEnabled;
        this.source = source;
    }

    @Scheduled(
            fixedDelayString = "${stock.portfolio-now.csv-update-delay-ms:30000}",
            initialDelayString = "${stock.portfolio-now.csv-initial-delay-ms:5000}")
    public void scheduledExport() {
        Map<String, StockPrice> priceSnapshot;
        try {
            priceSnapshot = stockPriceProvider.snapshot();
        } catch (RuntimeException e) {
            log.warn("Cannot read the price cache; the next schedule will retry: {}", e.getClass().getSimpleName());
            return;
        }
        List<PortfolioTickerReader.TickerEntry> tickers = null;
        if (csvExportEnabled) {
            try {
                Map<String, RetainedPrice> previousPrices = readPreviousPrices();
                tickers = resolveTickers(priceSnapshot, previousPrices);
                ExportResult result = writeCsv(tickers, priceSnapshot, previousPrices);
                if (result.fileChanged()) {
                    log.info("Exported prices for {}/{} tickers to {} ({} retained)",
                            result.pricedTickerCount(), result.tickerCount(),
                            pricesCsvFile, result.retainedPriceCount());
                } else {
                    log.debug("Price CSV is unchanged: {}", pricesCsvFile);
                }
            } catch (IOException | RuntimeException e) {
                log.warn("Cannot export current prices to {}; the next schedule will retry: {}",
                        pricesCsvFile, e.getMessage());
            }
        }
        try {
            if (tickers == null) {
                // CSV 關掉或讀不到時，資料庫照樣用同一套規則決定 Ticker（不讀 CSV）
                tickers = resolveTickers(priceSnapshot, Map.of());
            }
            writeLedgerPrices(tickers, priceSnapshot);
        } catch (RuntimeException e) {
            ledgerProblems.failed(e.getClass().getSimpleName());
        }
    }

    public ExportResult exportPrices() throws IOException {
        Map<String, StockPrice> priceSnapshot = stockPriceProvider.snapshot();
        Map<String, RetainedPrice> previousPrices = readPreviousPrices();
        return writeCsv(resolveTickers(priceSnapshot, previousPrices), priceSnapshot, previousPrices);
    }

    /**
     * 這一輪 CSV 的同一批 Ticker 裡，有有效報價（價格 &gt; 0）的寫進 prices 表。沒有報價的不動（保留上一次的價格），
     * 不用 CSV 或 xlsx 的舊價格補。資料庫不存在時只記一次 INFO，不建立資料庫。
     */
    private void writeLedgerPrices(
            List<PortfolioTickerReader.TickerEntry> tickers,
            Map<String, StockPrice> priceSnapshot) {
        Map<String, LedgerDatabase.Price> prices = new LinkedHashMap<>();
        for (PortfolioTickerReader.TickerEntry tickerEntry : tickers) {
            String ticker = normalizeTicker(tickerEntry.ticker());
            StockPrice stockPrice = priceSnapshot.get(ticker);
            if (hasUsablePrice(stockPrice)) {
                prices.put(ticker, new LedgerDatabase.Price(
                        stockPrice.currentPrice().doubleValue(), stockPrice.fetchedAt()));
            }
        }
        try {
            ledgerDatabase.writePrices(prices);
            ledgerProblems.succeeded(ledgerDatabase.file());
            log.debug("Wrote prices for {}/{} tickers to {}",
                    prices.size(), tickers.size(), ledgerDatabase.file());
        } catch (LedgerDatabaseException e) {
            if (e.isMissing()) {
                ledgerProblems.missing(e.getMessage());
            } else {
                ledgerProblems.failed(e.getMessage());
            }
        }
    }

    private ExportResult writeCsv(
            List<PortfolioTickerReader.TickerEntry> tickers,
            Map<String, StockPrice> priceSnapshot,
            Map<String, RetainedPrice> previousPrices) throws IOException {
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
        List<PortfolioTickerReader.TickerEntry> settingsTickers =
                source.sqlite() ? ledgerTickers() : workbookTickers();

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

    /** xlsx：Settings 股票清單與「即時價格」；讀不到時沿用上一次的清單。 */
    private List<PortfolioTickerReader.TickerEntry> workbookTickers() {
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
        return settingsTickers;
    }

    /**
     * sqlite：網頁帳本的股票清單（依 seq），同時記下 prices 表當 CSV 的備用價格。讀不到時沿用上一次的清單；
     * 同一個原因只記一次 log（資料庫不存在 INFO，其他 WARN），恢復時記一次 INFO。
     */
    private List<PortfolioTickerReader.TickerEntry> ledgerTickers() {
        List<PortfolioTickerReader.TickerEntry> settingsTickers = List.of();
        try {
            LedgerHoldingsSource.Ledger ledger = source.read();
            lastKnownLedgerPrices = ledger.prices();
            List<PortfolioTickerReader.TickerEntry> tickers = ledger.sheet().settingsTickers().stream()
                    .map(ticker -> new PortfolioTickerReader.TickerEntry(ticker, null))
                    .toList();
            tickerProblems.succeeded(source.databaseFile());
            if (!tickers.isEmpty()) {
                lastKnownTickers = tickers;
                settingsTickers = tickers;
            }
        } catch (LedgerDatabaseException e) {
            if (e.isMissing()) {
                tickerProblems.missing(e.getMessage() + "; using the last known list or price cache");
            } else {
                tickerProblems.failed(e.getMessage() + "; using the last known list or price cache");
            }
        } catch (RuntimeException e) {
            tickerProblems.failed("unexpected " + e.getClass().getName()
                    + "; using the last known list or price cache");
        }
        if (settingsTickers.isEmpty() && !lastKnownTickers.isEmpty()) {
            settingsTickers = lastKnownTickers;
        }
        return settingsTickers;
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
                } else if (source.sqlite() && ledgerPrice(normalizedTicker) != null) {
                    LedgerPortfolio.LivePrice ledgerPrice = lastKnownLedgerPrices.get(normalizedTicker);
                    currentPrice = ledgerPrice(normalizedTicker).toPlainString();
                    updatedAt = ledgerPrice.updatedAt() == null ? "" : ledgerPrice.updatedAt();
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

    /** sqlite 的備用價格：prices 表那一檔有效（有限、&gt; 0）的價格；沒有時為 null。 */
    private BigDecimal ledgerPrice(String ticker) {
        LedgerPortfolio.LivePrice price = lastKnownLedgerPrices.get(ticker);
        if (price == null || price.price() == null || !Double.isFinite(price.price()) || !(price.price() > 0)) {
            return null;
        }
        return BigDecimal.valueOf(price.price()).stripTrailingZeros();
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
