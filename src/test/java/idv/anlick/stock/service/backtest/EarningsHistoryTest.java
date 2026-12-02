package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.EarningsEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static idv.anlick.stock.service.backtest.BacktestFixtures.day;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 歷史財報：逐年查詢、限速、重試、快取、沒有資料的季（AC-9）。 */
class EarningsHistoryTest {

    private static final Duration PAUSE = Duration.ofSeconds(2);
    private static final Duration RETRY = Duration.ofSeconds(60);

    @TempDir
    Path cacheDir;

    /** 依 (代號, 年) 排好的回應；沒有排的年份回空清單。每次呼叫都記進 events。 */
    static final class FakeFinnhub implements EarningsHistory.Source {
        final Map<String, Deque<Optional<List<EarningsEvent>>>> responses = new HashMap<>();
        final List<String> events;

        FakeFinnhub(List<String> events) {
            this.events = events;
        }

        FakeFinnhub respond(String symbol, int year, Optional<List<EarningsEvent>> response) {
            responses.computeIfAbsent(symbol + year, key -> new ArrayDeque<>()).add(response);
            return this;
        }

        @Override
        public Optional<List<EarningsEvent>> earnings(String symbol, LocalDate from, LocalDate to) {
            events.add("call " + symbol + " " + from.getYear());
            Deque<Optional<List<EarningsEvent>>> queue = responses.get(symbol + from.getYear());
            if (queue == null || queue.isEmpty()) {
                return Optional.of(List.of());
            }
            return queue.size() > 1 ? queue.poll() : queue.peek();
        }
    }

    private static EarningsEvent event(String symbol, LocalDate date, String hour) {
        return new EarningsEvent(symbol, date, hour, null);
    }

    private static Optional<List<EarningsEvent>> ok(EarningsEvent... events) {
        return Optional.of(List.of(events));
    }

    private EarningsHistory history(FakeFinnhub finnhub, List<String> events) {
        return new EarningsHistory(finnhub, duration -> events.add("sleep " + duration.toSeconds()), cacheDir,
                PAUSE, RETRY);
    }

    @Test
    void everyCallIsPausedAndFailuresAreRetriedOnce() throws Exception {
        List<String> events = new ArrayList<>();
        FakeFinnhub finnhub = new FakeFinnhub(events)
                .respond("AAA", 2021, Optional.empty())           // 第一次 429
                .respond("AAA", 2021, ok(event("AAA", day(2021, 5, 20), "bmo")))
                .respond("AAA", 2022, Optional.empty())           // 兩次都失敗
                .respond("AAA", 2022, Optional.empty());

        EarningsBook book = history(finnhub, events).load(List.of("AAA"), 2021, 2023, 2026);

        // 每兩次呼叫之間至少等 finnhub-pause；失敗後等 finnhub-retry-delay 再重試一次
        assertEquals(List.of("call AAA 2021", "sleep 60", "call AAA 2021", "sleep 2", "call AAA 2022",
                "sleep 60", "call AAA 2022", "sleep 2", "call AAA 2023"), events);
        for (int i = 1; i < events.size(); i++) {
            if (events.get(i).startsWith("call")) {
                assertTrue(events.get(i - 1).startsWith("sleep"), events.toString());
            }
        }
        assertEquals(List.of(day(2021, 5, 20)), book.events("AAA").stream().map(EarningsEvent::date).toList());
        // 重試成功的年份寫快取；兩次都失敗的不寫
        assertTrue(Files.exists(cacheDir.resolve("earnings").resolve("AAA-2021.csv")));
        assertFalse(Files.exists(cacheDir.resolve("earnings").resolve("AAA-2022.csv")));
        assertTrue(Files.exists(cacheDir.resolve("earnings").resolve("AAA-2023.csv")));
    }

    @Test
    void pastYearsComeFromTheCacheOnTheSecondRun() throws Exception {
        List<String> events = new ArrayList<>();
        FakeFinnhub finnhub = new FakeFinnhub(events)
                .respond("AAA", 2025, ok(event("AAA", day(2025, 2, 6), "amc")))
                .respond("AAA", 2026, ok(event("AAA", day(2026, 11, 5), "amc")));
        history(finnhub, events).load(List.of("AAA"), 2024, 2027, 2026);
        assertEquals(4, events.stream().filter(line -> line.startsWith("call")).count());

        events.clear();
        EarningsBook book = history(finnhub, events).load(List.of("AAA"), 2024, 2027, 2026);

        // 2024、2025 從快取讀；今年 2026、明年 2027 照常查
        assertEquals(List.of("call AAA 2026", "sleep 2", "call AAA 2027"), events);
        assertEquals(List.of(day(2025, 2, 6), day(2026, 11, 5)),
                book.events("AAA").stream().map(EarningsEvent::date).toList());
        assertEquals("amc", book.events("AAA").get(0).hour());
        assertFalse(Files.exists(cacheDir.resolve("earnings").resolve("AAA-2026.csv")));
    }

    @Test
    void quartersWithoutEarningsAreListedAndMerged() throws Exception {
        List<String> events = new ArrayList<>();
        FakeFinnhub finnhub = new FakeFinnhub(events)
                .respond("AAA", 2021, ok(event("AAA", day(2021, 2, 10), "amc"), event("AAA", day(2021, 5, 20), "bmo"),
                        event("AAA", day(2021, 8, 5), "bmo"), event("AAA", day(2021, 11, 4), "bmo")))
                .respond("AAA", 2022, ok(event("AAA", day(2022, 10, 27), "amc")))
                .respond("AAA", 2023, ok())
                .respond("AAA", 2024, ok(event("AAA", day(2024, 2, 8), "amc")));

        EarningsBook book = history(finnhub, events).load(List.of("AAA"), 2021, 2024, 2026);

        assertEquals(List.of("AAA：2022-01-01～2022-09-30 無財報資料", "AAA：2023-01-01～2023-12-31 無財報資料"),
                book.gaps("AAA", day(2021, 1, 4), day(2024, 3, 28)));
        assertTrue(book.covered("AAA", day(2022, 11, 1)));
        assertFalse(book.covered("AAA", day(2023, 6, 1)));
        // 2021-05-20 財報：5/13 起 7 天內 → 強度財報天數 7
        assertEquals(7L, book.daysUntilWithin("AAA", day(2021, 5, 13), 7));
    }
}
