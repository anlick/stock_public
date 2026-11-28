package idv.anlick.stock.service;

import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.VolatilityStats;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 每天依日 K 線計算每檔股票的 14 日 ATR（平均真實波幅）與近 10 日高低點，
 * 盤前盤後警示用 ATR% 決定每檔各自的門檻，每日簡報也會列出供設定價位參考。
 */
@Service
public class VolatilityService {

    private static final Logger log = LoggerFactory.getLogger(VolatilityService.class);

    static final int ATR_PERIOD = 14;
    static final int RANGE_PERIOD = 10;

    private final YahooChartApi yahooChartApi;
    private final Map<String, VolatilityStats> statsBySymbol = new ConcurrentHashMap<>();

    public VolatilityService(YahooChartApi yahooChartApi) {
        this.yahooChartApi = yahooChartApi;
    }

    /** 重新計算；某檔抓不到資料時保留舊值。回傳成功更新的檔數。 */
    public int refresh(Collection<String> symbols, Instant now) {
        int updated = 0;
        for (String symbol : symbols) {
            String key = symbol.toUpperCase(Locale.ROOT);
            Optional<VolatilityStats> stats = compute(key, yahooChartApi.getDailyBars(key, now));
            if (stats.isPresent()) {
                statsBySymbol.put(key, stats.get());
                updated++;
            } else {
                log.warn("Not enough daily bars to compute ATR for {}; keeping the previous value", key);
            }
        }
        statsBySymbol.keySet().retainAll(symbols.stream()
                .map(symbol -> symbol.toUpperCase(Locale.ROOT)).toList());
        log.info("Volatility refreshed: {}/{} symbols", updated, symbols.size());
        return updated;
    }

    public Optional<VolatilityStats> get(String symbol) {
        return Optional.ofNullable(statsBySymbol.get(symbol.toUpperCase(Locale.ROOT)));
    }

    /** symbol → ATR%（0.03 = 3%）。 */
    public Map<String, BigDecimal> atrPercentBySymbol() {
        Map<String, BigDecimal> result = new HashMap<>();
        statsBySymbol.forEach((symbol, stats) -> result.put(symbol, stats.atrPercent()));
        return result;
    }

    /**
     * 真實波幅 TR = max(高 - 低, |高 - 前收|, |低 - 前收|)；ATR 取最近 14 個 TR 的簡單平均。
     * 需要至少 15 根日 K（第一根只提供前收）。
     */
    static Optional<VolatilityStats> compute(String symbol, List<DailyBar> bars) {
        if (bars.size() < ATR_PERIOD + 1) {
            return Optional.empty();
        }
        int last = bars.size() - 1;
        BigDecimal trSum = BigDecimal.ZERO;
        for (int i = last - ATR_PERIOD + 1; i <= last; i++) {
            DailyBar bar = bars.get(i);
            BigDecimal previousClose = bars.get(i - 1).close();
            BigDecimal trueRange = bar.high().subtract(bar.low())
                    .max(bar.high().subtract(previousClose).abs())
                    .max(bar.low().subtract(previousClose).abs());
            trSum = trSum.add(trueRange);
        }
        BigDecimal atr = trSum.divide(BigDecimal.valueOf(ATR_PERIOD), MathContext.DECIMAL64);
        BigDecimal lastClose = bars.get(last).close();
        BigDecimal atrPercent = atr.divide(lastClose, 6, RoundingMode.HALF_UP);

        BigDecimal high = null;
        BigDecimal low = null;
        for (int i = Math.max(0, last - RANGE_PERIOD + 1); i <= last; i++) {
            DailyBar bar = bars.get(i);
            high = high == null ? bar.high() : high.max(bar.high());
            low = low == null ? bar.low() : low.min(bar.low());
        }
        return Optional.of(new VolatilityStats(symbol, atr.setScale(4, RoundingMode.HALF_UP),
                atrPercent, lastClose, high, low, bars.get(last).date()));
    }
}
