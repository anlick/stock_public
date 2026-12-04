package idv.anlick.stock.task;

import idv.anlick.stock.service.ledger.LedgerComparison;
import idv.anlick.stock.service.ledger.LedgerDatabase;
import idv.anlick.stock.service.ledger.LedgerDatabaseException;
import idv.anlick.stock.service.ledger.LedgerPortfolio;
import idv.anlick.stock.service.ledger.LedgerReadSettings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 讀取來源（規格階段 4 第 2 節）：持股賣點與觀察買點、關注清單、持股快照、模擬交易開戶、現價排程的代號清單，
 * 依 {@code stock.ledger.read-from} 讀 portfolio-now.xlsx（{@link PortfolioSheetReader}，各排程照舊自己讀）或網頁帳本。
 * <p>
 * 網頁帳本（{@link #read}）每次呼叫都從資料庫重讀（唯讀快照，和 {@code GET /api/ledger} 相同的計算），不快取：
 * 網頁存檔後下一輪就用到新的資料。不讀 portfolio-now.xlsx 的內容，也不讀修改時間。
 */
@Component
public class LedgerHoldingsSource {

    private final boolean sqlite;
    private final LedgerDatabase database;

    @Autowired
    public LedgerHoldingsSource(LedgerReadSettings settings, LedgerDatabase database) {
        this(settings.sqlite(), database);
    }

    LedgerHoldingsSource(boolean sqlite, LedgerDatabase database) {
        this.sqlite = sqlite;
        this.database = database;
    }

    /** 讀 portfolio-now.xlsx 的舊做法（測試與不經過 Spring 的建構子用）。 */
    static LedgerHoldingsSource xlsx() {
        return new LedgerHoldingsSource(false, null);
    }

    /** 讀網頁帳本（測試用）。 */
    static LedgerHoldingsSource sqlite(LedgerDatabase database) {
        return new LedgerHoldingsSource(true, database);
    }

    /** true = 讀網頁帳本（SQLite）；false = 讀 portfolio-now.xlsx。 */
    public boolean sqlite() {
        return sqlite;
    }

    /** 資料庫的路徑（log 用）。 */
    Path databaseFile() {
        return database.file();
    }

    /**
     * 網頁帳本這一邊（規格 2.1）。
     *
     * @throws LedgerDatabaseException 資料庫不存在、版本不認得、不是 SQLite 檔、等鎖逾時、內容讀不懂
     */
    Ledger read() throws LedgerDatabaseException {
        if (!sqlite) {
            throw new IllegalStateException("read-from is xlsx");
        }
        LedgerPortfolio portfolio = database.readPortfolio();
        List<PortfolioSheetReader.Holding> holdings = new ArrayList<>();
        for (LedgerComparison.Position position : portfolio.holdings()) {
            if (PortfolioSheetReader.isTicker(position.ticker())) {
                holdings.add(new PortfolioSheetReader.Holding(position.ticker(),
                        BigDecimal.valueOf(position.shares()), BigDecimal.valueOf(position.averageCost())));
            }
        }
        Set<String> tickers = new LinkedHashSet<>();
        portfolio.stockList().stream().filter(PortfolioSheetReader::isTicker).forEach(tickers::add);
        Double total = portfolio.totalUsd();
        return new Ledger(new PortfolioSheetReader.PortfolioSheet(List.copyOf(holdings), List.copyOf(tickers)),
                total == null || total <= 0 ? null : BigDecimal.valueOf(total), portfolio.prices());
    }

    /**
     * 網頁帳本讀到的內容。
     *
     * @param sheet          持股（持有股數、平均成本）與股票清單，和 xlsx 的 Holdings、Settings 同樣的形狀
     * @param totalAssetsUsd 總資產 (USD)；算不出來（持有中的股票沒有現價）或 ≤ 0 時是 null
     * @param prices         prices 表：代號（大寫）→ 價格與更新時間
     */
    record Ledger(PortfolioSheetReader.PortfolioSheet sheet, BigDecimal totalAssetsUsd,
                  Map<String, LedgerPortfolio.LivePrice> prices) {
    }
}
