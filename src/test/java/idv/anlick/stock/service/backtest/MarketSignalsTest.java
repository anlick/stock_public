package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.CheapZone;
import idv.anlick.stock.service.CloseSignalDetector;
import idv.anlick.stock.service.PaperAccount;
import idv.anlick.stock.service.PaperGroup;
import idv.anlick.stock.service.PaperSettings;
import idv.anlick.stock.service.TradeSignal;
import idv.anlick.stock.service.TradingCalendar;
import idv.anlick.stock.service.backtest.BacktestEngine.BuySignal;
import idv.anlick.stock.service.backtest.BacktestEngine.PeriodRun;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static idv.anlick.stock.service.backtest.BacktestFixtures.CAPITAL;
import static idv.anlick.stock.service.backtest.BacktestFixtures.RULES;
import static idv.anlick.stock.service.backtest.BacktestFixtures.both;
import static idv.anlick.stock.service.backtest.BacktestFixtures.d;
import static idv.anlick.stock.service.backtest.BacktestFixtures.day;
import static idv.anlick.stock.service.backtest.BacktestFixtures.market;
import static idv.anlick.stock.service.backtest.BacktestFixtures.randomWalk;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用日 K 重算訊號：和主程式的算法一致、各來源的範圍、不偷看未來（AC-9A、AC-11）。 */
class MarketSignalsTest {

    /** 記下每天產生的訊號。 */
    static final class Recording implements BacktestEngine.SignalSource {
        final BacktestEngine.SignalSource delegate;
        final Map<LocalDate, List<BuySignal>> afterClose = new TreeMap<>();
        final Map<LocalDate, List<BuySignal>> intraday = new TreeMap<>();

        Recording(BacktestEngine.SignalSource delegate) {
            this.delegate = delegate;
        }

        @Override
        public List<BuySignal> afterClose(LocalDate day) {
            List<BuySignal> signals = delegate.afterClose(day);
            afterClose.put(day, signals);
            return signals;
        }

        @Override
        public List<BuySignal> intraday(LocalDate day) {
            List<BuySignal> signals = delegate.intraday(day);
            intraday.put(day, signals);
            return signals;
        }
    }

    /** 260 天每天小漲（盤中每天都突破 20 日高、每 30 天收盤跳漲突破一次），接著連跌 4 天（進入便宜區）。 */
    private static List<DailyBar> riseThenDrop() {
        List<DailyBar> bars = new ArrayList<>();
        BigDecimal close = d("100.00");
        LocalDate date = day(2024, 1, 2);
        for (int i = 0; i < 264; i++) {
            BigDecimal open = close;
            BigDecimal next = i >= 260 ? close.multiply(d("0.96"))
                    : close.add(i % 30 == 29 ? d("2.00") : d("0.10"));
            BigDecimal high = open.max(next).add(d("0.50"));
            BigDecimal low = open.min(next).subtract(d("0.50"));
            bars.add(new DailyBar(date, open, high, low, next, 1_000_000));
            close = next;
            date = TradingCalendar.next(date);
        }
        return bars;
    }

    @Test
    void eachSourceOnlyChecksItsOwnSymbols() {
        Map<String, List<DailyBar>> bars = new HashMap<>();
        for (String symbol : List.of("AAA", "BBB", "CCC", "DDD")) {
            bars.put(symbol, riseThenDrop());
        }
        MarketData market = market(bars);
        // AC-9A：便宜區 = AAA、BBB、DDD；收盤訊號 = 再加上 CCC；觀察買點 = BBB
        MarketSignals signals = new MarketSignals(market, EarningsBook.EMPTY, RULES,
                Set.of("AAA", "BBB", "DDD"), Set.of("AAA", "BBB", "CCC", "DDD"), Set.of("BBB"));

        Map<String, Set<String>> symbolsBySource = new HashMap<>();
        for (LocalDate day : market.series("AAA").datesBetween(day(2024, 6, 3), day(2025, 1, 31))) {
            for (BuySignal signal : signals.afterClose(day)) {
                symbolsBySource.computeIfAbsent(signal.info().source(), key -> new TreeSet<>()).add(signal.symbol());
            }
            for (BuySignal signal : signals.intraday(day)) {
                symbolsBySource.computeIfAbsent(signal.info().source(), key -> new TreeSet<>()).add(signal.symbol());
            }
        }

        assertEquals(Set.of("AAA", "BBB", "DDD"), symbolsBySource.get(TradeSignal.CHEAP_ZONE));
        assertEquals(Set.of("AAA", "BBB", "CCC", "DDD"), symbolsBySource.get(TradeSignal.CLOSE));
        assertEquals(Set.of("BBB"), symbolsBySource.get(TradeSignal.CANDIDATE));
    }

    @Test
    void signalsMatchTheMainProgramsDetectors() {
        List<DailyBar> bars = riseThenDrop();
        MarketData market = market(Map.of("AAA", bars));
        MarketSignals signals = new MarketSignals(market, EarningsBook.EMPTY, RULES, Set.of("AAA"), Set.of("AAA"),
                Set.of());
        BarSeries series = market.series("AAA");

        int cheapZoneDays = 0;
        for (LocalDate day : series.datesBetween(day(2024, 6, 3), day(2025, 1, 31))) {
            List<DailyBar> window = series.window(day);
            List<BuySignal> found = signals.afterClose(day);
            boolean entered = CheapZone.entered("AAA", window, RULES.cheapZone());
            assertEquals(entered, found.stream().anyMatch(s -> s.info().source().equals(TradeSignal.CHEAP_ZONE)));
            long bullish = CloseSignalDetector.detect("AAA", window, day, 20, List.of(20, 50)).stream()
                    .filter(s -> s.type().bullish()).count();
            assertEquals(bullish, found.stream().filter(s -> s.info().source().equals(TradeSignal.CLOSE)).count());
            for (BuySignal signal : found) {
                int minute = signal.info().source().equals(TradeSignal.CLOSE) ? 30 : 31;
                assertEquals(day.atTime(16, minute), signal.info().time());
                assertEquals(PaperAccount.money(series.on(day).close()), signal.info().price());
                assertEquals("收盤", signal.info().session());
            }
            if (entered) {
                cheapZoneDays++;
            }
        }
        assertTrue(cheapZoneDays > 0);
    }

    // ---- AC-11 ----

    private static Map<String, List<DailyBar>> randomMarket() {
        Map<String, List<DailyBar>> bars = new LinkedHashMap<>();
        for (int i = 0; i < 6; i++) {
            bars.put("S" + i, randomWalk(100 + i, day(2023, 1, 3), day(2025, 12, 31), 50 + i * 10));
        }
        return bars;
    }

    /** 日期 > d 的日 K 開高低收 ×2、量 ×3。 */
    private static Map<String, List<DailyBar>> doubledAfter(Map<String, List<DailyBar>> bars, LocalDate d) {
        Map<String, List<DailyBar>> result = new LinkedHashMap<>();
        BigDecimal two = BigDecimal.valueOf(2);
        bars.forEach((symbol, list) -> result.put(symbol, list.stream()
                .map(bar -> bar.date().isAfter(d) ? new DailyBar(bar.date(), bar.open().multiply(two),
                        bar.high().multiply(two), bar.low().multiply(two), bar.close().multiply(two),
                        bar.volume() * 3) : bar)
                .toList()));
        return result;
    }

    private record Run(PeriodRun result, Recording signals) {
    }

    private static Run run(Map<String, List<DailyBar>> bars, Period period, Map<PaperGroup, PaperSettings> settings) {
        MarketData market = market(bars);
        Set<String> all = bars.keySet();
        Recording recording = new Recording(new MarketSignals(market, EarningsBook.EMPTY, RULES, all, all, all));
        PeriodRun result = new BacktestEngine(period, CAPITAL, settings, market, EarningsBook.EMPTY, recording).run();
        return new Run(result, recording);
    }

    @Test
    void changingTheFutureDoesNotChangeThePast() {
        PaperSettings settings = new PaperSettings(d("0.035"), null, d("0.07"), null, d("0.05"), d("0.08"), 30, 1,
                List.of(TradeSignal.CHEAP_ZONE, TradeSignal.CANDIDATE, TradeSignal.CLOSE), 3, 14, 28, d("0.0008"));
        Map<PaperGroup, PaperSettings> both = both(settings);
        Period period = Period.of(Period.TUNING, day(2024, 3, 1), day(2025, 6, 30));
        Map<String, List<DailyBar>> original = randomMarket();
        Run first = run(original, period, both);

        // D：當天有收盤後的訊號、有觀察買點、第一組有持倉，而且 D 的收盤訊號隔天有成交
        LocalDate chosen = null;
        for (LocalDate day : period.days().subList(20, period.days().size() - 1)) {
            LocalDate next = TradingCalendar.next(day);
            boolean filledNext = first.result().rows().stream().anyMatch(row -> row.group().equals("第一組")
                    && row.isBuy() && row.date().equals(next) && row.signal().time().toLocalDate().equals(day));
            boolean holding = first.result().rows().stream().anyMatch(row -> row.group().equals("第一組")
                    && row.isBuy() && row.date().isBefore(day));
            if (!first.signals().afterClose.get(day).isEmpty() && !first.signals().intraday.get(day).isEmpty()
                    && filledNext && holding) {
                chosen = day;
                break;
            }
        }
        assertNotNull(chosen, "no suitable day in the fake data");
        LocalDate d = chosen;

        Run second = run(doubledAfter(original, d), period, both);

        // 訊號日期 ≤ D 的訊號完全相同
        for (LocalDate day : period.days()) {
            if (day.isAfter(d)) {
                break;
            }
            assertEquals(first.signals().afterClose.get(day), second.signals().afterClose.get(day), day.toString());
            assertEquals(first.signals().intraday.get(day), second.signals().intraday.get(day), day.toString());
        }
        // 日期 ≤ D 的交易與每日淨值相同
        assertEquals(first.result().rows().stream().filter(row -> !row.date().isAfter(d)).toList(),
                second.result().rows().stream().filter(row -> !row.date().isAfter(d)).toList());
        int index = period.days().indexOf(d);
        for (PaperGroup group : PaperGroup.values()) {
            assertEquals(first.result().navs().get(group).subList(0, index + 1),
                    second.result().navs().get(group).subList(0, index + 1));
        }
        // D 的訊號在下一個交易日、以第二份資料那天的開盤價成交
        LocalDate next = TradingCalendar.next(d);
        List<TradeRow> fills = second.result().rows().stream()
                .filter(row -> row.isBuy() && row.date().equals(next) && row.signal().time().toLocalDate().equals(d))
                .toList();
        assertFalse(fills.isEmpty());
        Map<String, List<DailyBar>> changed = doubledAfter(original, d);
        for (TradeRow fill : fills) {
            DailyBar bar = changed.get(fill.symbol()).stream().filter(b -> b.date().equals(next)).findFirst()
                    .orElseThrow();
            assertEquals(PaperAccount.money(bar.open()), fill.price());
        }
    }
}
