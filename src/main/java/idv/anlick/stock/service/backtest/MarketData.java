package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.VolatilityStats;
import idv.anlick.stock.service.VolatilityService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 回測用的日 K（代號 → {@link BarSeries}），加上「第 D 天盤中看得到的波動度」的快取：
 * 出場檢查、成交前檢查、觀察買點每天都要用同一個 ATR，只算一次。
 */
public final class MarketData {

    private final Map<String, BarSeries> series;
    private final Map<String, Map<LocalDate, Optional<VolatilityStats>>> statsBefore = new HashMap<>();

    /** @param series 大寫代號 → 日 K */
    public MarketData(Map<String, BarSeries> series) {
        this.series = Map.copyOf(series);
    }

    /** 沒有這一檔時為 null。 */
    public BarSeries series(String symbol) {
        return series.get(symbol);
    }

    public Map<String, BarSeries> all() {
        return series;
    }

    /**
     * 第 D 天每日簡報會顯示的波動度：只用 (D − 1 年, D) 的日 K 計算（{@link VolatilityService#compute}）。
     * 資料不足時為 empty。
     */
    public Optional<VolatilityStats> statsBefore(String symbol, LocalDate date) {
        BarSeries bars = series.get(symbol);
        if (bars == null) {
            return Optional.empty();
        }
        return statsBefore.computeIfAbsent(symbol, key -> new HashMap<>())
                .computeIfAbsent(date, day -> VolatilityService.compute(symbol, bars.windowBefore(day)));
    }

    /** {@code VolatilityService.atrBefore(symbol, bars, D)}；沒有時為 null。 */
    public BigDecimal atrBefore(String symbol, LocalDate date) {
        return statsBefore(symbol, date).map(VolatilityStats::atr).orElse(null);
    }
}
