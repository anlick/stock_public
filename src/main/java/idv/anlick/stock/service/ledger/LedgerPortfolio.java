package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerCalculator.HoldingResult;
import idv.anlick.stock.service.ledger.LedgerComparison.Position;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 資料庫那一邊（規格階段 4 第 2.1 節）：{@code stock.ledger.read-from=sqlite} 時訊號、關注清單、持股快照、模擬交易開戶、
 * 現價排程讀的內容，也是每日比對的「網頁」那一邊。和 {@code GET /api/ledger} 同一套讀法與計算
 * （{@link LedgerDatabase#read()} 的唯讀快照、{@link LedgerCalculator}、prices 表的價格）。
 * <ul>
 *   <li>代號：去頭尾空白、大寫；不符合代號格式（{@link #isTicker}）的列略過。</li>
 *   <li>持股：股票清單的每一列（依 seq），含不持有的；持有股數的殘股已經是 0。</li>
 *   <li>股票清單：去掉重複，保留第一次出現的順序。</li>
 * </ul>
 *
 * @param holdings   持股（依股票清單順序）
 * @param stockList  股票清單的代號
 * @param totalUsd   Dashboard 的總資產 (USD)；持有中的股票沒有現價時是 null
 * @param cash       Dashboard 的現金餘額 (USD)
 * @param prices     prices 表：代號（大寫）→ 價格與更新時間
 * @param webEdited  網頁記帳旗標
 * @param importedAt 匯入時間
 * @param revision   帳本資料的版本號
 */
public record LedgerPortfolio(List<Position> holdings, List<String> stockList, Double totalUsd, double cash,
                              Map<String, LivePrice> prices, boolean webEdited, Instant importedAt, long revision) {

    /** 和 task 套件 PortfolioSheetReader 的代號格式相同：英數字，可含 . 或 -，最多 10 字元。 */
    private static final Pattern TICKER_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9.\\-]{0,9}");

    /** prices 表的一列；價格與時間都可能是 null。 */
    public record LivePrice(Double price, String updatedAt) {
    }

    static LedgerPortfolio of(LedgerDatabase.Snapshot snapshot, LedgerCalculator.Result result) {
        List<Position> holdings = new ArrayList<>();
        for (HoldingResult holding : result.holdings()) {
            String ticker = LedgerData.tickerKey(holding.ticker());
            if (isTicker(ticker)) {
                holdings.add(new Position(ticker, holding.shares(), holding.averageCost()));
            }
        }
        Set<String> stockList = new LinkedHashSet<>();
        for (List<Object> row : snapshot.contents().rows().get(LedgerTable.STOCKS)) {
            String ticker = LedgerData.tickerKey((String) row.get(0));
            if (isTicker(ticker)) {
                stockList.add(ticker);
            }
        }
        Map<String, LivePrice> prices = new LinkedHashMap<>();
        snapshot.priceRows().forEach((ticker, row) -> prices.put(ticker, new LivePrice(row.price(), row.updatedAt())));
        Double total = result.dashboard().totalUsd();
        LedgerStore.Meta meta = snapshot.contents().meta();
        return new LedgerPortfolio(List.copyOf(holdings), List.copyOf(stockList),
                total == null || !Double.isFinite(total) ? null : total, result.dashboard().cash(),
                Map.copyOf(prices), meta.webEdited(), meta.importedAt(), meta.revision());
    }

    /** 比對用的「網頁」那一邊。 */
    public LedgerComparison.Side side() {
        return new LedgerComparison.Side(stockList, holdings, cash);
    }

    /** 美股代號的格式（例如 BRK.B）；null 不是。 */
    public static boolean isTicker(String value) {
        return value != null && TICKER_PATTERN.matcher(value.strip()).matches();
    }
}
