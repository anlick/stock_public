package idv.anlick.stock.service.backtest;

import java.util.Set;
import java.util.TreeSet;

/**
 * 三種訊號來源各自檢查的代號（大寫）。
 *
 * @param source 清單來源：「主程式觀察清單」或清單檔路徑
 */
public record SymbolScopes(Set<String> cheapZone, Set<String> close, Set<String> candidate, String source) {

    public static final String MAIN_WATCHLIST = "主程式觀察清單";

    public SymbolScopes {
        cheapZone = Set.copyOf(cheapZone);
        close = Set.copyOf(close);
        candidate = Set.copyOf(candidate);
    }

    /** 回測清單 = 三個範圍的聯集，依代號排序。 */
    public Set<String> all() {
        Set<String> all = new TreeSet<>(cheapZone);
        all.addAll(close);
        all.addAll(candidate);
        return all;
    }

    /** 「便宜區、收盤訊號」：這一檔屬於哪些來源。 */
    public String sourcesOf(String symbol) {
        StringBuilder text = new StringBuilder();
        append(text, cheapZone.contains(symbol), "便宜區");
        append(text, close.contains(symbol), "收盤訊號");
        append(text, candidate.contains(symbol), "觀察買點");
        return text.toString();
    }

    private static void append(StringBuilder text, boolean member, String label) {
        if (member) {
            text.append(text.isEmpty() ? "" : "、").append(label);
        }
    }
}
