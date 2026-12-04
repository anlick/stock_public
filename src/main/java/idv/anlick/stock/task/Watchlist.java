package idv.anlick.stock.task;

import idv.anlick.stock.model.PriceTarget;
import idv.anlick.stock.service.StockSymbolFileLoader;
import idv.anlick.stock.service.ledger.LedgerDatabaseException;
import idv.anlick.stock.service.ledger.LedgerProblemLog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 關注清單 = stock-symbols.txt ∪ portfolio.xlsx 中有設定買入 / 賣出價的代號
 * ∪ 帳本的股票清單與持股（依讀取來源 {@code stock.ledger.read-from}：portfolio-now.xlsx 的 Settings 股票清單與
 * Holdings 持股，或網頁帳本的股票清單與持股）。
 * 每次呼叫都重新讀，改檔存檔（或網頁存檔）後下一輪就生效。
 */
@Component
public class Watchlist {

    private static final Logger log = LoggerFactory.getLogger(Watchlist.class);

    private final StockSymbolFileLoader symbolFileLoader;
    private final Path portfolioFile;
    private final Path portfolioNowFile;
    private final BigDecimal defaultPercentage;
    private final LedgerHoldingsSource source;
    private final LedgerProblemLog ledgerProblems = new LedgerProblemLog(log, "Ledger tickers read for the watchlist");
    private volatile boolean portfolioWarningLogged;
    private volatile boolean portfolioNowWarningLogged;
    private volatile Set<String> lastKnownPortfolioNowSymbols = Set.of();
    private volatile Set<String> lastKnownHeldSymbols = Set.of();
    private volatile Set<String> lastKnownSettingsSymbols = Set.of();

    /** 讀 portfolio-now.xlsx（舊做法；測試用）。 */
    public Watchlist(
            StockSymbolFileLoader symbolFileLoader,
            String portfolioFile,
            String portfolioNowFile,
            BigDecimal defaultPercentage) {
        this(symbolFileLoader, portfolioFile, portfolioNowFile, defaultPercentage, LedgerHoldingsSource.xlsx());
    }

    @Autowired
    public Watchlist(
            StockSymbolFileLoader symbolFileLoader,
            @Value("${stock.portfolio-file-path}") String portfolioFile,
            @Value("${stock.portfolio-now.file-path:./portfolio-now.xlsx}") String portfolioNowFile,
            @Value("${stock.common-percentage-change}") BigDecimal defaultPercentage,
            LedgerHoldingsSource source) {
        this.symbolFileLoader = symbolFileLoader;
        this.portfolioFile = Path.of(portfolioFile);
        this.portfolioNowFile = Path.of(portfolioNowFile);
        this.defaultPercentage = defaultPercentage;
        this.source = source;
    }

    public Snapshot load() {
        Set<String> symbols = new LinkedHashSet<>(loadSymbolFile());
        Map<String, PriceTarget> targets = loadPriceTargets();
        symbols.addAll(targets.keySet());
        symbols.addAll(loadPortfolioNowSymbols());
        return new Snapshot(Set.copyOf(symbols), Map.copyOf(targets));
    }

    /**
     * stock-symbols.txt ∪ 帳本的股票清單與持股（依讀取來源），
     * 不含 portfolio.xlsx 只設定價位的代號（便宜區使用）。
     */
    public Set<String> coreSymbols() {
        Set<String> symbols = new LinkedHashSet<>(loadSymbolFile());
        symbols.addAll(loadPortfolioNowSymbols());
        return Set.copyOf(symbols);
    }

    private Set<String> loadSymbolFile() {
        try {
            return symbolFileLoader.load();
        } catch (IOException e) {
            log.error("Cannot read stock symbols from {}: {}",
                    symbolFileLoader.getSymbolsFile(), e.getMessage());
            return Set.of();
        }
    }

    /**
     * 帳本持有股數 &gt; 0 的大寫代號（報表上色用；依讀取來源）。
     * Calc 存檔中（或資料庫）讀不到時沿用上一次成功讀到的清單。
     */
    public Set<String> heldSymbols() {
        readPortfolioNow();
        return lastKnownHeldSymbols;
    }

    /**
     * 帳本股票清單的大寫代號（不含只在 Holdings 的持股；依讀取來源），也就是觀察買點的範圍。
     * 讀不到時沿用上一次成功讀到的清單。
     */
    public Set<String> settingsSymbols() {
        readPortfolioNow();
        return lastKnownSettingsSymbols;
    }

    /** 帳本的股票清單與持股（依讀取來源）。 */
    private Set<String> loadPortfolioNowSymbols() {
        readPortfolioNow();
        return lastKnownPortfolioNowSymbols;
    }

    /** 重讀帳本（依讀取來源）；讀不到時保留上一次成功讀到的清單。 */
    private void readPortfolioNow() {
        if (source.sqlite()) {
            readLedger();
            return;
        }
        if (!Files.exists(portfolioNowFile)) {
            return;
        }
        try {
            remember(PortfolioSheetReader.read(portfolioNowFile));
            portfolioNowWarningLogged = false;
        } catch (Exception e) {
            if (!portfolioNowWarningLogged) {
                portfolioNowWarningLogged = true;
                log.warn("Cannot read tickers from {}; using the last known list: {}",
                        portfolioNowFile, e.getMessage());
            }
        }
    }

    /** 網頁帳本：同一個原因只記一次 log（資料庫不存在 INFO，其他 WARN），恢復時記一次 INFO；不印代號。 */
    private void readLedger() {
        try {
            remember(source.read().sheet());
            ledgerProblems.succeeded(source.databaseFile());
        } catch (LedgerDatabaseException e) {
            if (e.isMissing()) {
                ledgerProblems.missing(e.getMessage());
            } else {
                ledgerProblems.failed(e.getMessage() + "; using the last known list");
            }
        } catch (RuntimeException e) {
            ledgerProblems.failed("unexpected " + e.getClass().getName() + "; using the last known list");
        }
    }

    private void remember(PortfolioSheetReader.PortfolioSheet sheet) {
        Set<String> held = new LinkedHashSet<>();
        sheet.holdings().stream()
                .filter(PortfolioSheetReader.Holding::isHeld)
                .forEach(holding -> held.add(holding.symbol()));
        Set<String> symbols = new LinkedHashSet<>(sheet.settingsTickers());
        symbols.addAll(held);
        lastKnownHeldSymbols = Set.copyOf(held);
        lastKnownSettingsSymbols = Set.copyOf(sheet.settingsTickers());
        lastKnownPortfolioNowSymbols = Set.copyOf(symbols);
    }

    /** 讀不到 portfolio.xlsx（例如正在存檔）時回傳空的，不中斷呼叫端。 */
    private Map<String, PriceTarget> loadPriceTargets() {
        try {
            Map<String, PriceTarget> targets = new LinkedHashMap<>();
            for (Scheduler.StockInfo info : Scheduler.loadStockInfos(portfolioFile, defaultPercentage)) {
                PriceTarget target = new PriceTarget(
                        info.getSymbol().strip().toUpperCase(Locale.ROOT),
                        info.getPercentage(), info.getBuyPrice(), info.getSellPrice());
                if (target.hasBuyPrice() || target.hasSellPrice()) {
                    targets.put(target.symbol(), target);
                }
            }
            portfolioWarningLogged = false;
            return targets;
        } catch (Exception e) {
            if (!portfolioWarningLogged) {
                portfolioWarningLogged = true;
                log.warn("Cannot read price targets from {}; continuing without them: {}",
                        portfolioFile, e.getMessage());
            }
            return Map.of();
        }
    }

    /**
     * @param symbols 大寫代號
     * @param targets 大寫代號 → 買入 / 賣出價設定
     */
    public record Snapshot(Set<String> symbols, Map<String, PriceTarget> targets) {
    }
}
