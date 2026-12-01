package idv.anlick.stock.service;

import idv.anlick.stock.api.YahooChartApi;
import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.service.VolatilityService.CorrelationGroup;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 便宜區的成因線索：看進入便宜區當天往前 {@link #WINDOW} 個交易日，分成三類
 * <ol>
 *   <li>大盤 / 產業連動：基準 ETF 或相關性同組股票的跌幅，達到個股跌幅的一半以上</li>
 *   <li>疑似個股消息：不是連動，且有一天跌超過 {@link #BIG_DROP_ATR} ATR，
 *       同時當天量比 ≥ {@link #HIGH_VOLUME} 或期間內有財報</li>
 *   <li>技術性回落：其他（找不到消息的跡象，不代表一定沒有消息）</li>
 * </ol>
 * 只是依價量與事件推測，不讀新聞內容；分類不影響訊號強度。
 */
@Component
public class CheapZoneCause {

    public static final int WINDOW = 5;
    static final BigDecimal BIG_DROP_ATR = new BigDecimal("2");
    static final double HIGH_VOLUME = 2.0;
    static final int VOLUME_DAYS = 20;
    /** 最大單日跌幅超過幾個 ATR 才在說明裡列出。 */
    private static final BigDecimal NOTABLE_DROP_ATR = BigDecimal.ONE;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM/dd");

    public enum Category {
        MARKET("大盤 / 產業連動"),
        NEWS("疑似個股消息"),
        TECHNICAL("技術性回落");

        private final String label;

        Category(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /**
     * @param change          個股 WINDOW 日漲跌
     * @param benchmarkChange 基準 ETF 同期漲跌；缺資料時為 null
     * @param peerChange      同組股票同期平均漲跌；沒有同組時為 null
     * @param dropDate        期間內跌最多的一天
     * @param dropAtr         那一天的漲跌（×ATR，負數為下跌）
     * @param volumeRatio     那一天的成交量 ÷ 前 20 日均量；缺資料時為 null
     * @param earningsDate    期間內的財報日；沒有時為 null
     */
    public record Result(Category category, BigDecimal change,
                         String benchmark, BigDecimal benchmarkChange, BigDecimal peerChange,
                         LocalDate dropDate, BigDecimal dropAtr, Double volumeRatio, LocalDate earningsDate) {

        /** 例如「疑似個股消息｜5 日 -11.8%（QQQ -2.0%、同組 -3.5%）、11/26 單日 -2.4 ATR（量 2.1×）、財報 11/25」。 */
        public String text() {
            StringBuilder text = new StringBuilder(category.label())
                    .append("｜").append(WINDOW).append(" 日 ").append(percent(change));
            List<String> compared = new ArrayList<>();
            if (benchmarkChange != null) {
                compared.add(benchmark + " " + percent(benchmarkChange));
            }
            if (peerChange != null) {
                compared.add("同組 " + percent(peerChange));
            }
            if (!compared.isEmpty()) {
                text.append("（").append(String.join("、", compared)).append("）");
            }
            if (dropAtr != null && dropAtr.compareTo(NOTABLE_DROP_ATR.negate()) <= 0) {
                text.append("、").append(DATE.format(dropDate)).append(" 單日 ")
                        .append(String.format("%.1f", dropAtr)).append(" ATR");
                if (volumeRatio != null) {
                    text.append(String.format("（量 %.1f×）", volumeRatio));
                }
            }
            if (earningsDate != null) {
                text.append("、財報 ").append(DATE.format(earningsDate));
            }
            return text.toString();
        }

        private static String percent(BigDecimal ratio) {
            return String.format("%+.1f%%", ratio.movePointRight(2));
        }
    }

    private final YahooChartApi yahooChartApi;
    private final VolatilityService volatilityService;
    private final EarningsCalendarService earningsCalendar;
    private final String benchmark;
    private final double correlationThreshold;
    private final int correlationWindow;

    public CheapZoneCause(
            YahooChartApi yahooChartApi,
            VolatilityService volatilityService,
            EarningsCalendarService earningsCalendar,
            @Value("${stock.cheap-zone.benchmark:QQQ}") String benchmark,
            @Value("${stock.briefing.correlation-threshold:0.7}") double correlationThreshold,
            @Value("${stock.briefing.correlation-window-days:60}") int correlationWindow) {
        this.yahooChartApi = yahooChartApi;
        this.volatilityService = volatilityService;
        this.earningsCalendar = earningsCalendar;
        this.benchmark = benchmark.strip().toUpperCase(Locale.ROOT);
        this.correlationThreshold = correlationThreshold;
        this.correlationWindow = correlationWindow;
    }

    /**
     * 替便宜區的每一檔找成因。同組股票沿用每日簡報「相關性」的分組（門檻與天數相同）。
     *
     * @param barsBySymbol 大寫代號 → 日 K；同組股票不在這裡時改用 VolatilityService 的快取
     * @param includeToday 抓基準 ETF 日 K 時是否包含今天（收盤後的推播為 true）
     * @return 代號 → 成因；資料不足的代號不會出現
     */
    public Map<String, Result> explain(Collection<CheapZone.Reading> readings,
                                       Map<String, List<DailyBar>> barsBySymbol,
                                       Instant now, boolean includeToday) {
        Map<String, Result> causes = new HashMap<>();
        if (readings.isEmpty()) {
            return causes;
        }
        List<DailyBar> benchmarkBars = yahooChartApi.getDailyBars(benchmark, now, includeToday);
        List<CorrelationGroup> groups = volatilityService.correlationGroups(correlationThreshold, correlationWindow);
        for (CheapZone.Reading reading : readings) {
            String symbol = reading.symbol().toUpperCase(Locale.ROOT);
            List<DailyBar> bars = barsBySymbol.getOrDefault(symbol, List.of());
            List<List<DailyBar>> peers = peersOf(symbol, groups).stream()
                    .map(peer -> barsBySymbol.getOrDefault(peer, volatilityService.bars(peer)))
                    .toList();
            List<LocalDate> earnings = bars.size() <= WINDOW ? List.of()
                    : earningsCalendar.between(bars.get(bars.size() - 1 - WINDOW).date(), reading.date()).stream()
                    .filter(event -> event.symbol().equalsIgnoreCase(symbol))
                    .map(EarningsEvent::date)
                    .toList();
            classify(bars, reading.atr(), benchmark, benchmarkBars, peers, earnings)
                    .ifPresent(result -> causes.put(symbol, result));
        }
        return causes;
    }

    static List<String> peersOf(String symbol, List<CorrelationGroup> groups) {
        return groups.stream()
                .filter(group -> group.symbols().contains(symbol))
                .findFirst()
                .map(group -> group.symbols().stream().filter(peer -> !peer.equals(symbol)).toList())
                .orElse(List.of());
    }

    /**
     * @param bars      個股日 K，最後一根是判斷日
     * @param atr       判斷日的 ATR
     * @param peers     同組其他股票的日 K（判斷日或期間起點沒有資料的略過）
     * @param earnings  個股的財報日
     * @return 日 K 不足 WINDOW + 1 根或沒有 ATR 時為 empty
     */
    public static Optional<Result> classify(List<DailyBar> bars, BigDecimal atr,
                                            String benchmark, List<DailyBar> benchmarkBars,
                                            List<List<DailyBar>> peers, Collection<LocalDate> earnings) {
        int last = bars.size() - 1;
        if (last < WINDOW || atr == null || atr.signum() <= 0) {
            return Optional.empty();
        }
        LocalDate from = bars.get(last - WINDOW).date();
        LocalDate to = bars.get(last).date();
        BigDecimal change = changeBetween(bars, from, to);
        BigDecimal benchmarkChange = changeBetween(benchmarkBars, from, to);
        BigDecimal peerChange = average(peers.stream().map(peer -> changeBetween(peer, from, to)).toList());

        int dropIndex = last;
        BigDecimal dropAtr = null;
        for (int i = last - WINDOW + 1; i <= last; i++) {
            BigDecimal move = bars.get(i).close().subtract(bars.get(i - 1).close()).divide(atr, MathContext.DECIMAL64);
            if (dropAtr == null || move.compareTo(dropAtr) < 0) {
                dropAtr = move;
                dropIndex = i;
            }
        }
        Double volumeRatio = volumeRatio(bars, dropIndex);
        LocalDate earningsDate = earnings.stream()
                .filter(date -> !date.isBefore(from) && !date.isAfter(to))
                .max(LocalDate::compareTo)
                .orElse(null);

        Category category;
        if (change != null && change.signum() < 0 && (atLeastHalf(benchmarkChange, change)
                || atLeastHalf(peerChange, change))) {
            category = Category.MARKET;
        } else if (dropAtr.compareTo(BIG_DROP_ATR.negate()) <= 0
                && ((volumeRatio != null && volumeRatio >= HIGH_VOLUME) || earningsDate != null)) {
            category = Category.NEWS;
        } else {
            category = Category.TECHNICAL;
        }
        return Optional.of(new Result(category, change, benchmark, benchmarkChange, peerChange,
                bars.get(dropIndex).date(), dropAtr, volumeRatio, earningsDate));
    }

    /** 對照組跌幅達到個股跌幅（負數）的一半以上。 */
    private static boolean atLeastHalf(BigDecimal other, BigDecimal change) {
        return other != null && other.compareTo(change.divide(BigDecimal.valueOf(2), MathContext.DECIMAL64)) <= 0;
    }

    /** from 到 to 兩天收盤的漲跌；任一天沒有日 K 時為 null。 */
    private static BigDecimal changeBetween(List<DailyBar> bars, LocalDate from, LocalDate to) {
        BigDecimal start = null;
        BigDecimal end = null;
        for (DailyBar bar : bars) {
            if (bar.date().equals(from)) {
                start = bar.close();
            } else if (bar.date().equals(to)) {
                end = bar.close();
            }
        }
        if (start == null || end == null || start.signum() <= 0) {
            return null;
        }
        return end.divide(start, MathContext.DECIMAL64).subtract(BigDecimal.ONE);
    }

    private static BigDecimal average(List<BigDecimal> values) {
        List<BigDecimal> present = values.stream().filter(value -> value != null).toList();
        if (present.isEmpty()) {
            return null;
        }
        return present.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(present.size()), MathContext.DECIMAL64);
    }

    /** 第 index 根的成交量 ÷ 前 20 根均量；資料不足或沒有量時為 null。 */
    private static Double volumeRatio(List<DailyBar> bars, int index) {
        if (index < VOLUME_DAYS || bars.get(index).volume() <= 0) {
            return null;
        }
        double sum = 0;
        for (int i = index - VOLUME_DAYS; i < index; i++) {
            sum += bars.get(i).volume();
        }
        return sum <= 0 ? null : bars.get(index).volume() / (sum / VOLUME_DAYS);
    }
}
