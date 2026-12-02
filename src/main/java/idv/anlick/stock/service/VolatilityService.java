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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 每天依近一年日 K 線計算每檔股票的：
 * <ul>
 *   <li>14 日 ATR（平均真實波幅）與 ATR%：盤前盤後警示門檻、每日簡報</li>
 *   <li>ATR% 在近一年的百分位：判斷波動正在擴大還是收縮</li>
 *   <li>近 20 日（約一個月）高低點與平均成交金額</li>
 *   <li>清單內股票的日報酬相關性：找出常同漲同跌的組合</li>
 * </ul>
 */
@Service
public class VolatilityService {

    private static final Logger log = LoggerFactory.getLogger(VolatilityService.class);

    static final int ATR_PERIOD = 14;
    static final int RANGE_PERIOD = 20;
    static final int DOLLAR_VOLUME_PERIOD = 20;
    /** 算百分位至少要有約 3 個月的 ATR 序列，才不會被少量樣本誤導。 */
    static final int MIN_PERCENTILE_SAMPLES = 60;
    static final int MIN_CORRELATION_SAMPLES = 30;

    private final YahooChartApi yahooChartApi;
    private final Map<String, VolatilityStats> statsBySymbol = new ConcurrentHashMap<>();
    private final Map<String, List<DailyBar>> barsBySymbol = new ConcurrentHashMap<>();

    public VolatilityService(YahooChartApi yahooChartApi) {
        this.yahooChartApi = yahooChartApi;
    }

    /** 重新計算；某檔抓不到資料時保留舊值。回傳成功更新的檔數。 */
    public int refresh(Collection<String> symbols, Instant now) {
        int updated = 0;
        for (String symbol : symbols) {
            String key = symbol.toUpperCase(Locale.ROOT);
            List<DailyBar> bars = yahooChartApi.getDailyBars(key, now);
            Optional<VolatilityStats> stats = compute(key, bars);
            if (stats.isPresent()) {
                statsBySymbol.put(key, stats.get());
                barsBySymbol.put(key, List.copyOf(bars));
                updated++;
            } else {
                log.warn("Not enough daily bars to compute ATR for {}; keeping the previous value", key);
            }
        }
        List<String> keys = symbols.stream().map(symbol -> symbol.toUpperCase(Locale.ROOT)).toList();
        statsBySymbol.keySet().retainAll(keys);
        barsBySymbol.keySet().retainAll(keys);
        log.info("Volatility refreshed: {}/{} symbols", updated, symbols.size());
        return updated;
    }

    public Optional<VolatilityStats> get(String symbol) {
        return Optional.ofNullable(statsBySymbol.get(symbol.toUpperCase(Locale.ROOT)));
    }

    /**
     * 只替還沒有資料的代號抓日 K（例如當天才加進 Settings 的股票），不影響其他代號的快取。
     */
    public void ensure(Collection<String> symbols, Instant now) {
        for (String symbol : symbols) {
            String key = symbol.toUpperCase(Locale.ROOT);
            if (statsBySymbol.containsKey(key)) {
                continue;
            }
            List<DailyBar> bars = yahooChartApi.getDailyBars(key, now);
            compute(key, bars).ifPresent(stats -> {
                statsBySymbol.put(key, stats);
                barsBySymbol.put(key, List.copyOf(bars));
            });
        }
    }

    /** 上次更新時抓到的日 K（舊到新，不含今天）；沒有資料時為空清單。 */
    public List<DailyBar> bars(String symbol) {
        return barsBySymbol.getOrDefault(symbol.toUpperCase(Locale.ROOT), List.of());
    }

    /** 最近 period 根已收完日 K 的收盤均價（不含今天）；資料不足時為 empty。 */
    public Optional<BigDecimal> movingAverage(String symbol, int period) {
        List<DailyBar> bars = barsBySymbol.get(symbol.toUpperCase(Locale.ROOT));
        if (bars == null || period < 1 || bars.size() < period) {
            return Optional.empty();
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = bars.size() - period; i < bars.size(); i++) {
            sum = sum.add(bars.get(i).close());
        }
        return Optional.of(sum.divide(BigDecimal.valueOf(period), MathContext.DECIMAL64));
    }

    /** symbol → ATR%（0.03 = 3%）。 */
    public Map<String, BigDecimal> atrPercentBySymbol() {
        Map<String, BigDecimal> result = new HashMap<>();
        statsBySymbol.forEach((symbol, stats) -> result.put(symbol, stats.atrPercent()));
        return result;
    }

    /**
     * 近 window 個共同交易日的日報酬相關係數 ≥ threshold 的股票分組：組內任兩檔都必須 ≥ threshold。
     * 一檔股票只會出現在一組；只回傳兩檔以上的組，依組內第一個代號排序。
     */
    public List<CorrelationGroup> correlationGroups(double threshold, int window) {
        return correlationGroups(Map.copyOf(barsBySymbol), threshold, window);
    }

    static List<CorrelationGroup> correlationGroups(
            Map<String, List<DailyBar>> barsBySymbol, double threshold, int window) {
        List<String> symbols = new ArrayList<>(new TreeSet<>(barsBySymbol.keySet()));
        Map<String, Map<LocalDate, Double>> returns = new HashMap<>();
        for (String symbol : symbols) {
            returns.put(symbol, dailyReturns(barsBySymbol.get(symbol)));
        }

        // 兩兩相關係數
        Map<String, Double> pairs = new HashMap<>();
        List<String[]> strongPairs = new ArrayList<>();
        for (int i = 0; i < symbols.size(); i++) {
            for (int j = i + 1; j < symbols.size(); j++) {
                String a = symbols.get(i);
                String b = symbols.get(j);
                Optional<Double> value = correlation(returns.get(a), returns.get(b), window);
                if (value.isPresent()) {
                    pairs.put(pairKey(a, b), value.get());
                    if (value.get() >= threshold) {
                        strongPairs.add(new String[]{a, b});
                    }
                }
            }
        }
        strongPairs.sort((x, y) -> Double.compare(
                pairs.get(pairKey(y[0], y[1])), pairs.get(pairKey(x[0], x[1]))));

        // 由最相關的一對開始合併；只有兩組之間「每一對」都 ≥ 門檻才合併，
        // 避免 A~B、B~C 把彼此不相關的 A、C 串成同一組
        Map<String, List<String>> clusterOf = new HashMap<>();
        symbols.forEach(symbol -> clusterOf.put(symbol, new ArrayList<>(List.of(symbol))));
        for (String[] pair : strongPairs) {
            List<String> first = clusterOf.get(pair[0]);
            List<String> second = clusterOf.get(pair[1]);
            if (first == second || !allPairsAtLeast(first, second, pairs, threshold)) {
                continue;
            }
            first.addAll(second);
            second.forEach(symbol -> clusterOf.put(symbol, first));
        }

        Map<String, List<String>> distinct = new TreeMap<>();
        for (List<String> cluster : new java.util.LinkedHashSet<>(clusterOf.values())) {
            if (cluster.size() < 2) {
                continue;
            }
            List<String> sorted = cluster.stream().sorted().toList();
            distinct.put(sorted.get(0), sorted);
        }
        List<CorrelationGroup> groups = new ArrayList<>();
        for (List<String> group : distinct.values()) {
            double sum = 0;
            int count = 0;
            for (int i = 0; i < group.size(); i++) {
                for (int j = i + 1; j < group.size(); j++) {
                    sum += pairs.get(pairKey(group.get(i), group.get(j)));
                    count++;
                }
            }
            groups.add(new CorrelationGroup(group, sum / count));
        }
        return groups;
    }

    private static boolean allPairsAtLeast(List<String> first, List<String> second,
                                           Map<String, Double> pairs, double threshold) {
        for (String a : first) {
            for (String b : second) {
                Double value = pairs.get(pairKey(a, b));
                if (value == null || value < threshold) {
                    return false;
                }
            }
        }
        return true;
    }

    private static String pairKey(String a, String b) {
        return a.compareTo(b) < 0 ? a + "|" + b : b + "|" + a;
    }

    private static Map<LocalDate, Double> dailyReturns(List<DailyBar> bars) {
        Map<LocalDate, Double> returns = new LinkedHashMap<>();
        for (int i = 1; i < bars.size(); i++) {
            double previous = bars.get(i - 1).close().doubleValue();
            if (previous > 0) {
                returns.put(bars.get(i).date(), bars.get(i).close().doubleValue() / previous - 1);
            }
        }
        return returns;
    }

    /** 兩檔共同交易日中最近 window 天的皮爾森相關係數；樣本不足時為 empty。 */
    static Optional<Double> correlation(Map<LocalDate, Double> a, Map<LocalDate, Double> b, int window) {
        List<LocalDate> common = new ArrayList<>(new TreeSet<>(a.keySet()));
        common.retainAll(b.keySet());
        if (common.size() > window) {
            common = common.subList(common.size() - window, common.size());
        }
        int n = common.size();
        if (n < MIN_CORRELATION_SAMPLES) {
            return Optional.empty();
        }
        double meanA = 0;
        double meanB = 0;
        for (LocalDate date : common) {
            meanA += a.get(date);
            meanB += b.get(date);
        }
        meanA /= n;
        meanB /= n;
        double covariance = 0;
        double varianceA = 0;
        double varianceB = 0;
        for (LocalDate date : common) {
            double da = a.get(date) - meanA;
            double db = b.get(date) - meanB;
            covariance += da * db;
            varianceA += da * da;
            varianceB += db * db;
        }
        if (varianceA == 0 || varianceB == 0) {
            return Optional.empty();
        }
        return Optional.of(covariance / Math.sqrt(varianceA * varianceB));
    }

    /**
     * date 當天每日簡報會顯示的 ATR：只用 date 之前（不含 date）的日 K 計算。資料不足時為 empty。
     * 模擬交易補算關機期間的停利停損時，每一天用當天的 ATR。
     */
    public static Optional<BigDecimal> atrBefore(String symbol, List<DailyBar> bars, LocalDate date) {
        return compute(symbol, bars.stream().filter(bar -> bar.date().isBefore(date)).toList())
                .map(VolatilityStats::atr);
    }

    /**
     * 真實波幅 TR = max(高 - 低, |高 - 前收|, |低 - 前收|)；ATR 取最近 14 個 TR 的簡單平均。
     * 需要至少 15 根日 K（第一根只提供前收）。
     */
    public static Optional<VolatilityStats> compute(String symbol, List<DailyBar> bars) {
        if (bars.size() < ATR_PERIOD + 1) {
            return Optional.empty();
        }
        int last = bars.size() - 1;

        // trueRanges[i] 對應 bars[i]（i ≥ 1）
        BigDecimal[] trueRanges = new BigDecimal[bars.size()];
        for (int i = 1; i <= last; i++) {
            DailyBar bar = bars.get(i);
            BigDecimal previousClose = bars.get(i - 1).close();
            trueRanges[i] = bar.high().subtract(bar.low())
                    .max(bar.high().subtract(previousClose).abs())
                    .max(bar.low().subtract(previousClose).abs());
        }

        // 每一天的 ATR%，用來算目前 ATR% 的年百分位
        List<BigDecimal> atrPercents = new ArrayList<>();
        BigDecimal windowSum = BigDecimal.ZERO;
        BigDecimal atr = null;
        for (int i = 1; i <= last; i++) {
            windowSum = windowSum.add(trueRanges[i]);
            if (i > ATR_PERIOD) {
                windowSum = windowSum.subtract(trueRanges[i - ATR_PERIOD]);
            }
            if (i >= ATR_PERIOD) {
                atr = windowSum.divide(BigDecimal.valueOf(ATR_PERIOD), MathContext.DECIMAL64);
                atrPercents.add(atr.divide(bars.get(i).close(), 6, RoundingMode.HALF_UP));
            }
        }
        BigDecimal lastClose = bars.get(last).close();
        BigDecimal atrPercent = atrPercents.get(atrPercents.size() - 1);

        BigDecimal percentile = null;
        if (atrPercents.size() >= MIN_PERCENTILE_SAMPLES) {
            long atOrBelow = atrPercents.stream().filter(value -> value.compareTo(atrPercent) <= 0).count();
            percentile = BigDecimal.valueOf(atOrBelow)
                    .divide(BigDecimal.valueOf(atrPercents.size()), 4, RoundingMode.HALF_UP);
        }

        BigDecimal high = null;
        BigDecimal low = null;
        for (int i = Math.max(0, last - RANGE_PERIOD + 1); i <= last; i++) {
            DailyBar bar = bars.get(i);
            high = high == null ? bar.high() : high.max(bar.high());
            low = low == null ? bar.low() : low.min(bar.low());
        }

        BigDecimal dollarVolume = BigDecimal.ZERO;
        int volumeDays = 0;
        for (int i = Math.max(0, last - DOLLAR_VOLUME_PERIOD + 1); i <= last; i++) {
            DailyBar bar = bars.get(i);
            if (bar.volume() > 0) {
                dollarVolume = dollarVolume.add(bar.close().multiply(BigDecimal.valueOf(bar.volume())));
                volumeDays++;
            }
        }
        BigDecimal avgDollarVolume = volumeDays == 0 ? null
                : dollarVolume.divide(BigDecimal.valueOf(volumeDays), 0, RoundingMode.HALF_UP);

        return Optional.of(new VolatilityStats(symbol, atr.setScale(4, RoundingMode.HALF_UP),
                atrPercent, percentile, lastClose, high, low, avgDollarVolume, bars.get(last).date()));
    }

    /** @param averageCorrelation 組內兩兩相關係數的平均 */
    public record CorrelationGroup(List<String> symbols, double averageCorrelation) {
    }
}
