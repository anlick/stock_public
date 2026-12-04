package idv.anlick.stock.task;

import idv.anlick.stock.api.FinnhubApi;
import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.service.CheapZone;
import idv.anlick.stock.service.StockSymbolFileLoader;
import idv.anlick.stock.service.backtest.BacktestException;
import idv.anlick.stock.service.backtest.BacktestParams;
import idv.anlick.stock.service.backtest.BacktestService;
import idv.anlick.stock.service.backtest.MarketSignals;
import idv.anlick.stock.service.backtest.SymbolScopes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 一次性模式：回測 paper-trading-settings.xlsx 的兩組規則，寫出 reports/backtest-&lt;時間&gt;.xlsx 後結束程式。
 * 以 backtest profile 啟動（見 backtest.ps1），該 profile 關掉網頁伺服器、所有排程、模擬交易、每日簡報與 Telegram，
 * 所以主程式執行中也可以同時使用。成功的結束碼是 0，失敗是 1。
 */
@Component
@ConditionalOnProperty(name = "stock.backtest.run-now", havingValue = "true")
public class BacktestRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BacktestRunner.class);
    static final String READY = "Backtest report ready: ";

    /** 跑回測、回傳報表檔（測試替換成假的）。 */
    interface Job {
        Path run() throws Exception;
    }

    private final Job job;
    private final ConfigurableApplicationContext context;

    @Autowired
    public BacktestRunner(
            Watchlist watchlist,
            YahooChartApi yahooChartApi,
            FinnhubApi finnhubApi,
            Clock clock,
            CheapZone.Rules cheapZoneRules,
            ConfigurableApplicationContext context,
            @Value("${stock.backtest.initial-capital:30000}") String initialCapital,
            @Value("${stock.backtest.tuning-start:2021-01-01}") String tuningStart,
            @Value("${stock.backtest.tuning-end:2025-12-31}") String tuningEnd,
            @Value("${stock.backtest.validation-start:2026-01-01}") String validationStart,
            @Value("${stock.backtest.validation-end:}") String validationEnd,
            @Value("${stock.backtest.symbols-file:}") String symbolsFile,
            @Value("${stock.backtest.cache-dir:G:/ws_2026/stock/reports/backtest-cache}") String cacheDir,
            @Value("${stock.backtest.warmup-calendar-days:700}") int warmupCalendarDays,
            @Value("${stock.backtest.benchmark:SPY}") String benchmark,
            @Value("${stock.backtest.finnhub-pause:2s}") Duration finnhubPause,
            @Value("${stock.backtest.finnhub-retry-delay:60s}") Duration finnhubRetryDelay,
            @Value("${stock.paper-trading.settings-file:./paper-trading-settings.xlsx}") String settingsFile,
            @Value("${stock.report.dir:./reports}") String reportDir,
            @Value("${finnhub.api-key:}") String finnhubApiKey,
            @Value("${stock.close-alert.breakout-days:20}") int breakoutDays,
            @Value("${stock.close-alert.ma-periods:20,50}") List<Integer> maPeriods,
            @Value("${stock.portfolio-signal.pullback-atr:0.25}") BigDecimal pullbackAtr) {
        this.context = context;
        BacktestParams params = new BacktestParams(initialCapital, tuningStart, tuningEnd, validationStart,
                validationEnd, symbolsFile, Path.of(cacheDir), warmupCalendarDays, benchmark, finnhubPause,
                finnhubRetryDelay, Path.of(settingsFile), Path.of(reportDir),
                finnhubApiKey != null && !finnhubApiKey.isBlank(),
                new MarketSignals.Rules(cheapZoneRules, breakoutDays,
                        maPeriods.stream().filter(Objects::nonNull).toList(), pullbackAtr));
        this.job = () -> new BacktestService(params, scopes(watchlist, symbolsFile),
                yahooChartApi::getDailyBarsBetween, finnhubApi::getEarnings,
                duration -> Thread.sleep(duration.toMillis()), clock).run();
    }

    BacktestRunner(Job job) {
        this.job = job;
        this.context = null;
    }

    /**
     * 三種訊號來源各自的代號：
     * <ul>
     *   <li>symbols-file 空白：便宜區 = {@link Watchlist#coreSymbols()}、收盤訊號 = {@code load().symbols()}、
     *       觀察買點 = 帳本股票清單的代號（依讀取來源，{@link Watchlist#settingsSymbols()}；不排除真實持股）。</li>
     *   <li>symbols-file 有填：三種來源都只用這個清單檔（格式同 stock-symbols.txt）。</li>
     * </ul>
     */
    static SymbolScopes scopes(Watchlist watchlist, String symbolsFile) throws BacktestException {
        if (symbolsFile != null && !symbolsFile.isBlank()) {
            StockSymbolFileLoader loader = new StockSymbolFileLoader(symbolsFile.strip());
            if (!Files.exists(loader.getSymbolsFile())) {
                throw new BacktestException("找不到 stock.backtest.symbols-file 指定的清單檔：" + loader.getSymbolsFile());
            }
            try {
                Set<String> symbols = loader.load();
                return new SymbolScopes(symbols, symbols, symbols, loader.getSymbolsFile().toString());
            } catch (IOException e) {
                throw new BacktestException("讀不到清單檔 " + loader.getSymbolsFile() + "（" + e.getMessage() + "）");
            }
        }
        return new SymbolScopes(watchlist.coreSymbols(), watchlist.load().symbols(), watchlist.settingsSymbols(),
                SymbolScopes.MAIN_WATCHLIST);
    }

    @Override
    public void run(ApplicationArguments args) {
        int code = execute();
        System.exit(SpringApplication.exit(context, () -> code));
    }

    /** 跑回測並回傳結束碼；成功時 log 最後一行是「Backtest report ready: &lt;絕對路徑&gt;」。 */
    int execute() {
        try {
            Path written = job.run();
            log.info(READY + "{}", written.toAbsolutePath());
            return 0;
        } catch (BacktestException e) {
            log.error("Backtest failed: {}", e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Backtest interrupted");
            return 1;
        } catch (Exception e) {
            log.error("Backtest failed", e);
            return 1;
        }
    }
}
