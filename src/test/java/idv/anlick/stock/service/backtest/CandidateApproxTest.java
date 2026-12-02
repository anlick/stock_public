package idv.anlick.stock.service.backtest;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.backtest.CandidateApprox.Kind;
import idv.anlick.stock.service.backtest.CandidateApprox.Levels;
import idv.anlick.stock.service.backtest.CandidateApprox.Result;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Optional;

import static idv.anlick.stock.service.backtest.BacktestFixtures.d;
import static idv.anlick.stock.service.backtest.BacktestFixtures.day;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 觀察買點的日 K 近似（AC-16）。 */
class CandidateApproxTest {

    private static final BigDecimal K = d("0.25");
    /** 只有突破會成立：沒有均線。 */
    private static final Levels BREAKOUT_ONLY = new Levels(d("50.00"), d("2.00"), null, null);
    /** MA20 100、MA50 95、ATR 4、k 0.25 → L = 101；H20 很高，突破不會成立。 */
    private static final Levels PULLBACK = new Levels(d("999"), d("4.00"), d("100.00"), d("95.00"));

    private static DailyBar bar(String open, String high, String low) {
        return new DailyBar(day(2025, 3, 11), d(open), d(high), d(low), d(open), 1_000_000);
    }

    private static Optional<Result> evaluate(Levels levels, String open, String high, String low) {
        return CandidateApprox.evaluate(levels, bar(open, high, low), K, null);
    }

    private static void assertFill(Optional<Result> result, Kind kind, String price) {
        assertTrue(result.isPresent());
        assertEquals(kind, result.get().kind());
        assertEquals(0, d(price).compareTo(result.get().price()), result.get().price().toPlainString());
    }

    @Test
    void breakoutFillsAtTheHigherOfOpenAndTheTwentyDayHigh() {
        assertFill(evaluate(BREAKOUT_ONLY, "49.00", "51.00", "48.50"), Kind.BREAKOUT, "50.00");
        assertEquals("突破（日 K 近似）", Kind.BREAKOUT.fillMethod());
        assertFill(evaluate(BREAKOUT_ONLY, "50.50", "51.00", "50.00"), Kind.BREAKOUT, "50.50");
        assertFalse(evaluate(BREAKOUT_ONLY, "49.00", "50.00", "48.50").isPresent());
    }

    @Test
    void pullbackFillsAtTheLowerOfOpenAndTheLine() {
        assertFill(evaluate(PULLBACK, "103.00", "103.50", "100.50"), Kind.PULLBACK, "101.00");
        assertEquals("回檔（日 K 近似）", Kind.PULLBACK.fillMethod());
        assertFill(evaluate(PULLBACK, "100.80", "101.50", "100.50"), Kind.PULLBACK, "100.80");
        assertFalse(evaluate(PULLBACK, "103.00", "103.50", "101.20").isPresent());
        // MA20 ≤ MA50：不是上升趨勢
        assertFalse(evaluate(new Levels(d("999"), d("4.00"), d("94.00"), d("95.00")),
                "103.00", "103.50", "93.00").isPresent());
        // 開盤就跌破 MA50（Q2）
        assertFalse(evaluate(PULLBACK, "94.00", "96.00", "93.00").isPresent());
    }

    @Test
    void onlyOneFillPerDayPreferringWhatTheOpenAlreadyMet() {
        Levels both = new Levels(d("105.00"), d("4.00"), d("100.00"), d("95.00"));
        // 開盤都不符合 → 取突破
        assertFill(evaluate(both, "102.00", "106.00", "100.50"), Kind.BREAKOUT, "105.00");
        // 開盤就在回檔區間 → 回檔
        assertFill(evaluate(both, "100.50", "106.00", "100.00"), Kind.PULLBACK, "100.50");
    }

    @Test
    void strengthIsLikeTheMainProgramAndIgnoresVolume() {
        Result result = evaluate(PULLBACK, "103.00", "103.50", "100.50").orElseThrow();
        assertEquals(3, result.strength().level());
        assertEquals("上升趨勢回檔至 20 日均線", result.strength().rule());
        assertEquals("基礎 2、趨勢向上 +1", result.strength().shortReasons());

        // 當天量是 20 日均量的 3 倍：強度一樣，依據裡沒有「量」
        DailyBar heavy = new DailyBar(day(2025, 3, 11), d("103.00"), d("103.50"), d("100.50"), d("103.00"),
                3_000_000);
        Result same = CandidateApprox.evaluate(PULLBACK, heavy, K, null).orElseThrow();
        assertEquals(3, same.strength().level());
        assertFalse(same.strength().shortReasons().contains("量"));

        // 7 天內有財報 −1
        assertEquals(2, CandidateApprox.evaluate(PULLBACK, heavy, K, 3L).orElseThrow().strength().level());
    }
}
