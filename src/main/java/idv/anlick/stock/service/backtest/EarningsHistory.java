package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.EarningsEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 從 Finnhub /calendar/earnings 逐檔、逐年（1/1～12/31）查歷史財報，並快取已經過完的年份。
 *
 * <ul>
 *   <li>每兩次呼叫之間至少間隔 finnhub-pause（主程式可能同時用同一把金鑰查報價）。</li>
 *   <li>呼叫失敗（非 200，包括 429）時等 finnhub-retry-delay 重試一次；還是失敗就當作這一檔這一年沒有資料，不寫快取。</li>
 *   <li>年份 &lt; 今年的查詢結果存進 cache-dir/earnings/，之後重跑不再查；今年和明年每次都重查。</li>
 * </ul>
 */
public final class EarningsHistory {

    private static final Logger log = LoggerFactory.getLogger(EarningsHistory.class);
    static final String HEADER = "date,hour";

    /** 財報來源（FinnhubApi::getEarnings）：失敗時為 empty，查無財報時為空清單。 */
    public interface Source {
        Optional<List<EarningsEvent>> earnings(String symbol, LocalDate from, LocalDate to);
    }

    /** 等待（測試注入假的，記錄要求等多久）。 */
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    private final Source source;
    private final Sleeper sleeper;
    private final Path cacheDir;
    private final Duration pause;
    private final Duration retryDelay;
    private boolean called;
    private int calls;

    /** @param cacheDir cache-dir（財報放在底下的 earnings/） */
    public EarningsHistory(Source source, Sleeper sleeper, Path cacheDir, Duration pause, Duration retryDelay) {
        this.source = source;
        this.sleeper = sleeper;
        this.cacheDir = cacheDir.resolve("earnings");
        this.pause = pause;
        this.retryDelay = retryDelay;
    }

    /** 這個物件發出的 Finnhub 呼叫次數（含重試）。 */
    public int calls() {
        return calls;
    }

    /**
     * 查 [fromYear, toYear] 每一年的財報。
     *
     * @param currentYear 今年（美東）；早於今年的年份才寫快取
     */
    public EarningsBook load(Collection<String> symbols, int fromYear, int toYear, int currentYear)
            throws InterruptedException {
        Map<String, List<EarningsEvent>> events = new LinkedHashMap<>();
        for (String symbol : symbols) {
            List<EarningsEvent> all = new ArrayList<>();
            int missing = 0;
            for (int year = fromYear; year <= toYear; year++) {
                Optional<List<EarningsEvent>> result = year < currentYear ? readCache(symbol, year) : Optional.empty();
                if (result.isEmpty()) {
                    result = query(symbol, year);
                    if (result.isPresent() && year < currentYear) {
                        writeCache(symbol, year, result.get());
                    }
                }
                if (result.isEmpty()) {
                    missing++;
                } else {
                    all.addAll(result.get());
                }
            }
            events.put(symbol, all);
            log.info("Backtest earnings for {}: {} event(s) in {}~{}{}", symbol, all.size(), fromYear, toYear,
                    missing == 0 ? "" : " (" + missing + " year(s) failed)");
        }
        return new EarningsBook(events);
    }

    private Optional<List<EarningsEvent>> query(String symbol, int year) throws InterruptedException {
        LocalDate from = LocalDate.of(year, 1, 1);
        LocalDate to = LocalDate.of(year, 12, 31);
        Optional<List<EarningsEvent>> result = call(symbol, from, to, pause);
        if (result.isEmpty()) {
            log.warn("Finnhub earnings for {} {} failed; retrying in {}", symbol, year, retryDelay);
            result = call(symbol, from, to, retryDelay.compareTo(pause) > 0 ? retryDelay : pause);
            if (result.isEmpty()) {
                log.warn("Finnhub earnings for {} {} failed twice; treating the year as having no data",
                        symbol, year);
            }
        }
        return result;
    }

    private Optional<List<EarningsEvent>> call(String symbol, LocalDate from, LocalDate to, Duration wait)
            throws InterruptedException {
        if (called && !wait.isZero() && !wait.isNegative()) {
            sleeper.sleep(wait);
        }
        called = true;
        calls++;
        Optional<List<EarningsEvent>> result = source.earnings(symbol, from, to);
        return result.map(list -> list.stream()
                .filter(event -> !event.date().isBefore(from) && !event.date().isAfter(to))
                .toList());
    }

    Path cacheFile(String symbol, int year) {
        return cacheDir.resolve(BarCache.fileName(symbol) + "-" + year + ".csv");
    }

    private Optional<List<EarningsEvent>> readCache(String symbol, int year) {
        Path file = cacheFile(symbol, year);
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<EarningsEvent> events = new ArrayList<>();
            for (String line : lines) {
                if (line.isBlank() || line.startsWith(HEADER)) {
                    continue;
                }
                String[] parts = line.split(",", -1);
                events.add(new EarningsEvent(symbol, LocalDate.parse(parts[0].strip()),
                        parts.length > 1 ? parts[1].strip() : "", null));
            }
            return Optional.of(events);
        } catch (Exception e) {
            log.warn("Cannot read earnings cache {}; querying again: {}", file, e.toString());
            return Optional.empty();
        }
    }

    private void writeCache(String symbol, int year, List<EarningsEvent> events) {
        Path file = cacheFile(symbol, year);
        try {
            Files.createDirectories(file.getParent());
            List<String> lines = new ArrayList<>();
            lines.add(HEADER);
            events.forEach(event -> lines.add(event.date() + "," + (event.hour() == null ? "" : event.hour())));
            Files.write(file, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("Cannot write earnings cache {}: {}", file, e.toString());
        }
    }
}
