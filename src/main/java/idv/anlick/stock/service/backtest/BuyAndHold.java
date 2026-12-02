package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.PaperAccount;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 對照組：買進持有，買小數股（到 0.0001 股），不再平衡。
 * <ul>
 *   <li>每檔分配 起始資金 ÷ N，在期間內第一根日 K 的開盤買進：股數 = floor(分配 ÷ (開盤 × (1 + 費率)))，
 *       金額 = round(股數 × 開盤, 0.01)，手續費 = round(金額 × 費率, 0.01)；剩下的錢 &lt; 0 時股數每次減 0.0001。</li>
 *   <li>買進之前，分配額度放在現金。</li>
 *   <li>每天的淨值 = 現金 + Σ round(股數 × 收盤, 0.01)；當天沒有日 K 時用最近一根收盤。</li>
 * </ul>
 * SPY 買進持有 = 只有 SPY 一檔（N = 1）。
 *
 * @param navs       每個交易日的收盤淨值，順序同 {@link Period#days()}
 * @param fees       Σ 買進手續費
 * @param bought     Σ 買進金額
 * @param finalValue 最後一天的持股市值（Σ round(股數 × 收盤, 0.01)）
 */
public record BuyAndHold(BigDecimal capital, List<BigDecimal> navs, BigDecimal fees, BigDecimal bought,
                         BigDecimal finalValue, Map<String, BigDecimal> shares) {

    static final BigDecimal STEP = new BigDecimal("0.0001");

    /** @param symbols 有資料的代號（N = symbols.size()） */
    public static BuyAndHold run(Period period, BigDecimal capital, BigDecimal feeRate, List<String> symbols,
                                 MarketData market) {
        BigDecimal initial = PaperAccount.money(capital);
        BigDecimal allocation = symbols.isEmpty() ? BigDecimal.ZERO
                : initial.divide(BigDecimal.valueOf(symbols.size()), MathContext.DECIMAL64);
        Map<String, BigDecimal> shares = new LinkedHashMap<>();
        BigDecimal cash = initial;
        BigDecimal fees = BigDecimal.ZERO;
        BigDecimal bought = BigDecimal.ZERO;
        List<BigDecimal> navs = new ArrayList<>();
        BigDecimal value = BigDecimal.ZERO;
        for (LocalDate day : period.days()) {
            for (String symbol : symbols) {
                if (shares.containsKey(symbol)) {
                    continue;
                }
                DailyBar bar = market.series(symbol).on(day);
                if (bar == null) {
                    continue;
                }
                Fill fill = fill(allocation, PaperAccount.money(bar.open() != null ? bar.open() : bar.close()),
                        feeRate);
                shares.put(symbol, fill.shares());
                cash = cash.subtract(fill.amount()).subtract(fill.fee());
                fees = fees.add(fill.fee());
                bought = bought.add(fill.amount());
            }
            value = BigDecimal.ZERO;
            for (Map.Entry<String, BigDecimal> entry : shares.entrySet()) {
                DailyBar last = market.series(entry.getKey()).lastOnOrBefore(day);
                value = value.add(PaperAccount.money(entry.getValue().multiply(last.close())));
            }
            navs.add(cash.add(value));
        }
        return new BuyAndHold(initial, List.copyOf(navs), fees, bought, value, shares);
    }

    /** 一檔的買進：股數、金額、手續費。 */
    public record Fill(BigDecimal shares, BigDecimal amount, BigDecimal fee) {
    }

    public static Fill fill(BigDecimal budget, BigDecimal price, BigDecimal feeRate) {
        BigDecimal shares = budget.divide(price.multiply(BigDecimal.ONE.add(feeRate)), 4, RoundingMode.FLOOR);
        while (true) {
            BigDecimal amount = PaperAccount.money(shares.multiply(price));
            BigDecimal fee = PaperAccount.fee(amount, feeRate);
            if (budget.subtract(amount).subtract(fee).signum() >= 0 || shares.signum() <= 0) {
                return new Fill(shares, amount, fee);
            }
            shares = shares.subtract(STEP);
        }
    }

    /** 期末淨值。 */
    public BigDecimal finalNav() {
        return navs.isEmpty() ? capital : navs.get(navs.size() - 1);
    }

    /** 未實現損益（未扣手續費）= 期末市值 − Σ 買進金額。 */
    public BigDecimal unrealizedGross() {
        return finalValue.subtract(bought);
    }
}
