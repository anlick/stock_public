package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.DailyBar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * 回測的日 K 快取：cache-dir/bars/&lt;代號&gt;.csv，每檔一個檔，第一行記錄完整下載時的起始日，
 * 之後是「日期,開,高,低,收,量」。已經收盤的歷史 K 線重跑時不重抓：
 * <ul>
 *   <li>快取已經到最後一個完整交易日 → 不發請求。</li>
 *   <li>快取只到 L 日 → 只抓 L − 5 天之後的資料，合併（重疊的日期以新抓的為準）後寫回。</li>
 *   <li>重疊的日子裡任一天收盤差超過 0.5%（疑似分割或資料修正），或需要的起始日早於快取的起始日 → 整檔重新下載。</li>
 * </ul>
 * 只保留日期 ≤ 最後一個完整交易日的日 K；還沒收完的那根不用，也不寫進快取。
 */
public final class BarCache {

    private static final Logger log = LoggerFactory.getLogger(BarCache.class);

    static final String START_PREFIX = "# start=";
    static final String HEADER = "date,open,high,low,close,volume";
    static final int OVERLAP_DAYS = 5;
    static final BigDecimal SPLIT_TOLERANCE = new BigDecimal("0.005");

    /** 日 K 來源（YahooChartApi::getDailyBarsBetween）：失敗或沒有任何日 K 時為 empty。 */
    public interface Source {
        Optional<List<DailyBar>> fetch(String symbol, LocalDate from, LocalDate to);
    }

    /**
     * 一檔的結果。
     *
     * @param bars 抓不到也沒有快取時為空清單
     * @param note 「說明」要寫的話（沿用快取、抓不到日 K）；正常時為 null
     */
    public record Loaded(String symbol, List<DailyBar> bars, String note) {

        public boolean failed() {
            return bars.isEmpty();
        }
    }

    private final Source source;
    private final Path dir;
    private int requests;

    /** @param cacheDir cache-dir（日 K 放在底下的 bars/） */
    public BarCache(Source source, Path cacheDir) {
        this.source = source;
        this.dir = cacheDir.resolve("bars");
    }

    /** 這個物件發出的請求數。 */
    public int requests() {
        return requests;
    }

    /**
     * @param needStart    這次需要的起始日（最早一段期間的起日 − warmup-calendar-days）
     * @param lastComplete 最後一個完整交易日
     */
    public Loaded load(String symbol, LocalDate needStart, LocalDate lastComplete) {
        Path file = file(symbol);
        Cached cached = read(file);
        if (cached != null && !cached.start().isAfter(needStart) && !cached.bars().isEmpty()) {
            LocalDate last = cached.bars().get(cached.bars().size() - 1).date();
            if (!last.isBefore(lastComplete)) {
                return new Loaded(symbol, upTo(cached.bars(), lastComplete), null);
            }
            Optional<List<DailyBar>> fresh = fetch(symbol, last.minusDays(OVERLAP_DAYS), lastComplete);
            if (fresh.isEmpty()) {
                return usingCache(symbol, cached, lastComplete);
            }
            if (!splitSuspected(symbol, cached.bars(), fresh.get())) {
                List<DailyBar> merged = merge(cached.bars(), fresh.get());
                write(file, cached.start(), merged);
                return new Loaded(symbol, merged, null);
            }
        } else if (cached != null && cached.start().isAfter(needStart)) {
            log.info("Backtest cache for {} starts {} but {} is needed; downloading again", symbol,
                    cached.start(), needStart);
        }

        Optional<List<DailyBar>> full = fetch(symbol, needStart, lastComplete);
        if (full.isPresent()) {
            List<DailyBar> bars = merge(List.of(), full.get());
            write(file, needStart, bars);
            return new Loaded(symbol, bars, null);
        }
        if (cached != null && !cached.bars().isEmpty()) {
            return usingCache(symbol, cached, lastComplete);
        }
        log.warn("Backtest: no daily bars for {} and no cache; skipping it", symbol);
        return new Loaded(symbol, List.of(), symbol + "：抓不到日 K，略過");
    }

    private Loaded usingCache(String symbol, Cached cached, LocalDate lastComplete) {
        List<DailyBar> bars = upTo(cached.bars(), lastComplete);
        LocalDate last = bars.isEmpty() ? null : bars.get(bars.size() - 1).date();
        log.warn("Backtest: cannot download {}; using the cache up to {}", symbol, last);
        return new Loaded(symbol, bars, symbol + "：抓不到日 K，沿用快取，資料只到 " + last);
    }

    private Optional<List<DailyBar>> fetch(String symbol, LocalDate from, LocalDate to) {
        requests++;
        return source.fetch(symbol, from, to).map(bars -> upTo(bars, to)).filter(bars -> !bars.isEmpty());
    }

    /** 重疊的日子裡，任一天收盤和快取差超過 0.5%。 */
    private static boolean splitSuspected(String symbol, List<DailyBar> cached, List<DailyBar> fresh) {
        Map<LocalDate, BigDecimal> closes = new TreeMap<>();
        cached.forEach(bar -> closes.put(bar.date(), bar.close()));
        for (DailyBar bar : fresh) {
            BigDecimal old = closes.get(bar.date());
            if (old == null || old.signum() == 0) {
                continue;
            }
            BigDecimal diff = bar.close().subtract(old).abs().divide(old, MathContext.DECIMAL64);
            if (diff.compareTo(SPLIT_TOLERANCE) > 0) {
                log.warn("Backtest: {} close on {} changed from {} to {}（疑似分割或資料修正）; downloading again",
                        symbol, bar.date(), old, bar.close());
                return true;
            }
        }
        return false;
    }

    /** 依日期合併，同一天以 fresh 為準。 */
    static List<DailyBar> merge(List<DailyBar> cached, List<DailyBar> fresh) {
        Map<LocalDate, DailyBar> byDate = new TreeMap<>();
        cached.forEach(bar -> byDate.put(bar.date(), bar));
        fresh.forEach(bar -> byDate.put(bar.date(), bar));
        return List.copyOf(byDate.values());
    }

    private static List<DailyBar> upTo(List<DailyBar> bars, LocalDate last) {
        return bars.stream().filter(bar -> !bar.date().isAfter(last)).toList();
    }

    Path file(String symbol) {
        return dir.resolve(fileName(symbol) + ".csv");
    }

    /** 代號裡檔名不能用的字元換成 _。 */
    static String fileName(String symbol) {
        return symbol.replaceAll("[^A-Za-z0-9.\\-]", "_");
    }

    private record Cached(LocalDate start, List<DailyBar> bars) {
    }

    private static Cached read(Path file) {
        if (!Files.exists(file)) {
            return null;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            LocalDate start = null;
            List<DailyBar> bars = new ArrayList<>();
            for (String line : lines) {
                if (line.startsWith(START_PREFIX)) {
                    start = LocalDate.parse(line.substring(START_PREFIX.length()).strip());
                } else if (!line.isBlank() && !line.startsWith(HEADER)) {
                    String[] parts = line.split(",", -1);
                    bars.add(new DailyBar(LocalDate.parse(parts[0]), decimal(parts[1]), new BigDecimal(parts[2]),
                            new BigDecimal(parts[3]), new BigDecimal(parts[4]), Long.parseLong(parts[5])));
                }
            }
            if (start == null) {
                log.warn("Backtest cache {} has no start line; downloading again", file);
                return null;
            }
            return new Cached(start, merge(List.of(), bars));
        } catch (Exception e) {
            log.warn("Cannot read backtest cache {}; downloading again: {}", file, e.toString());
            return null;
        }
    }

    private static BigDecimal decimal(String text) {
        return text.isBlank() ? null : new BigDecimal(text);
    }

    private static void write(Path file, LocalDate start, List<DailyBar> bars) {
        List<String> lines = new ArrayList<>();
        lines.add(START_PREFIX + start);
        lines.add(HEADER);
        for (DailyBar bar : bars) {
            lines.add(bar.date() + "," + (bar.open() == null ? "" : bar.open().toPlainString()) + ","
                    + bar.high().toPlainString() + "," + bar.low().toPlainString() + ","
                    + bar.close().toPlainString() + "," + bar.volume());
        }
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("Cannot write backtest cache {}: {}", file, e.toString());
        }
    }
}
