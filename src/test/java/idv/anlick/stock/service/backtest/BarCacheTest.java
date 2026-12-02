package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.DailyBar;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static idv.anlick.stock.service.backtest.BacktestFixtures.d;
import static idv.anlick.stock.service.backtest.BacktestFixtures.day;
import static idv.anlick.stock.service.backtest.BacktestFixtures.flat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 日 K 快取：抓取範圍、增量更新、分割偵測、失敗時沿用快取（AC-6、AC-7）。 */
@ExtendWith(OutputCaptureExtension.class)
class BarCacheTest {

    private static final LocalDate NEED_START = day(2019, 2, 1);
    private static final LocalDate LAST = day(2026, 12, 1);

    @TempDir
    Path cacheDir;

    /** 假 Yahoo：回傳 bars 裡 [from, to] 的部分（含今天還沒收完的 12/02，讓呼叫端自己濾掉）；failing 時失敗。 */
    static final class FakeSource implements BarCache.Source {
        List<DailyBar> bars;
        boolean failing;
        final List<LocalDate[]> calls = new ArrayList<>();

        FakeSource(List<DailyBar> bars) {
            this.bars = bars;
        }

        @Override
        public Optional<List<DailyBar>> fetch(String symbol, LocalDate from, LocalDate to) {
            calls.add(new LocalDate[]{from, to});
            if (failing) {
                return Optional.empty();
            }
            // Yahoo 的 period2 是迄日隔天：多回一根今天還沒收完的日 K
            List<DailyBar> result = bars.stream()
                    .filter(bar -> !bar.date().isBefore(from) && !bar.date().isAfter(to.plusDays(1)))
                    .toList();
            return result.isEmpty() ? Optional.empty() : Optional.of(result);
        }
    }

    private static List<DailyBar> history() {
        return flat(day(2019, 1, 2), day(2026, 12, 2), "100.00", "1.00");
    }

    /** 某一天的收盤改成 close。 */
    private static List<DailyBar> changeClose(List<DailyBar> bars, LocalDate date, String close) {
        return bars.stream()
                .map(bar -> bar.date().equals(date)
                        ? new DailyBar(date, bar.open(), bar.high(), bar.low(), d(close), bar.volume()) : bar)
                .toList();
    }

    @Test
    void firstRunDownloadsFromTheWarmupStartAndDropsTheUnfinishedDay() throws Exception {
        FakeSource source = new FakeSource(history());
        BarCache cache = new BarCache(source, cacheDir);

        BarCache.Loaded loaded = cache.load("AAA", NEED_START, LAST);

        assertEquals(1, source.calls.size());
        assertFalse(source.calls.get(0)[0].isAfter(NEED_START));
        assertEquals(LAST, loaded.bars().get(loaded.bars().size() - 1).date());
        assertNull(loaded.note());
        String csv = Files.readString(cacheDir.resolve("bars").resolve("AAA.csv"));
        assertTrue(csv.startsWith(BarCache.START_PREFIX + NEED_START));
        assertTrue(csv.contains("2026-12-01,"));
        assertFalse(csv.contains("2026-12-02"));
    }

    @Test
    void upToDateCacheSendsNoRequest() {
        FakeSource source = new FakeSource(history());
        List<DailyBar> first = new BarCache(source, cacheDir).load("AAA", NEED_START, LAST).bars();

        FakeSource second = new FakeSource(history());
        BarCache.Loaded loaded = new BarCache(second, cacheDir).load("AAA", NEED_START, LAST);

        assertEquals(0, second.calls.size());
        assertEquals(first, loaded.bars());
    }

    @Test
    void staleCacheFetchesOnlyTheTailAndMerges() {
        new BarCache(new FakeSource(history()), cacheDir).load("AAA", NEED_START, day(2026, 11, 20));

        // 11/21 以後的資料是新的（收盤 101）；重疊的 11/15～11/20 不變
        List<DailyBar> fresh = history().stream()
                .map(bar -> bar.date().isAfter(day(2026, 11, 20))
                        ? new DailyBar(bar.date(), bar.open(), bar.high(), bar.low(), d("101.00"), bar.volume())
                        : bar)
                .toList();
        FakeSource source = new FakeSource(fresh);
        BarCache.Loaded loaded = new BarCache(source, cacheDir).load("AAA", NEED_START, LAST);

        assertEquals(1, source.calls.size());
        assertFalse(source.calls.get(0)[0].isAfter(day(2026, 11, 15)));
        List<DailyBar> bars = loaded.bars();
        for (int i = 1; i < bars.size(); i++) {
            assertTrue(bars.get(i).date().isAfter(bars.get(i - 1).date()), "sorted, no duplicates");
        }
        assertEquals(LAST, bars.get(bars.size() - 1).date());
        assertEquals(0, d("101.00").compareTo(bars.get(bars.size() - 1).close()));
        assertEquals(0, d("100.00").compareTo(bars.stream()
                .filter(bar -> bar.date().equals(day(2026, 11, 20))).findFirst().orElseThrow().close()));
    }

    @Test
    void closeChangedMoreThanHalfAPercentInTheOverlapRedownloads(CapturedOutput output) {
        new BarCache(new FakeSource(history()), cacheDir).load("AAA", NEED_START, day(2026, 11, 20));

        FakeSource split = new FakeSource(changeClose(history(), day(2026, 11, 18), "100.60"));
        new BarCache(split, cacheDir).load("AAA", NEED_START, LAST);
        assertEquals(2, split.calls.size()); // 增量 + 整檔
        assertEquals(NEED_START, split.calls.get(1)[0]);
        assertTrue(output.getAll().contains("疑似分割或資料修正"));
    }

    @Test
    void closeChangedLessThanHalfAPercentIsMerged() {
        new BarCache(new FakeSource(history()), cacheDir).load("AAA", NEED_START, day(2026, 11, 20));

        FakeSource small = new FakeSource(changeClose(history(), day(2026, 11, 18), "100.40"));
        BarCache.Loaded loaded = new BarCache(small, cacheDir).load("AAA", NEED_START, LAST);

        assertEquals(1, small.calls.size());
        assertEquals(0, d("100.40").compareTo(loaded.bars().stream()
                .filter(bar -> bar.date().equals(day(2026, 11, 18))).findFirst().orElseThrow().close()));
    }

    @Test
    void earlierStartThanTheCacheRedownloads() {
        new BarCache(new FakeSource(history()), cacheDir).load("AAA", NEED_START, LAST);

        FakeSource source = new FakeSource(history());
        LocalDate earlier = day(2020, 1, 1).minusDays(700);
        new BarCache(source, cacheDir).load("AAA", earlier, LAST);

        assertEquals(1, source.calls.size());
        assertEquals(earlier, source.calls.get(0)[0]);
    }

    @Test
    void failuresUseTheCacheOrSkipTheSymbol() {
        new BarCache(new FakeSource(history()), cacheDir).load("AAA", NEED_START, day(2026, 11, 20));

        FakeSource down = new FakeSource(history());
        down.failing = true;
        BarCache.Loaded cached = new BarCache(down, cacheDir).load("AAA", NEED_START, LAST);
        assertFalse(cached.failed());
        assertTrue(cached.note().contains("沿用快取，資料只到 2026-11-20"), cached.note());

        BarCache.Loaded missing = new BarCache(down, cacheDir).load("ZZZ", NEED_START, LAST);
        assertTrue(missing.failed());
        assertTrue(missing.note().contains("抓不到日 K"), missing.note());
    }

    @Test
    void cacheKeepsTheOpenPrice() {
        new BarCache(new FakeSource(history()), cacheDir).load("AAA", NEED_START, LAST);
        BarCache.Loaded loaded = new BarCache(new FakeSource(List.of()), cacheDir).load("AAA", NEED_START, LAST);

        BigDecimal open = loaded.bars().get(0).open();
        assertEquals(0, d("100.00").compareTo(open));
    }
}
