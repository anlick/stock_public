package idv.anlick.stock.service;

import idv.anlick.stock.model.CloseSignal;
import idv.anlick.stock.model.CloseSignal.Type;
import idv.anlick.stock.model.DailyBar;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 依日 K 判斷今日收盤是否出現：
 * <ul>
 *   <li>收盤高於前 N 日最高價（突破）／低於前 N 日最低價（跌破）</li>
 *   <li>收盤由下往上穿過 / 由上往下跌破 M 日簡單均線（昨收在線的另一側）</li>
 * </ul>
 */
public final class CloseSignalDetector {

    private CloseSignalDetector() {
    }

    /**
     * @param bars          舊到新，最後一根必須是 tradingDate 的完整日 K，否則視為今天沒有交易或資料未更新
     * @param breakoutDays  突破 / 跌破的回看天數（不含今天）
     * @param maPeriods     均線天數，例如 20、50
     */
    public static List<CloseSignal> detect(String symbol, List<DailyBar> bars, LocalDate tradingDate,
                                           int breakoutDays, List<Integer> maPeriods) {
        List<CloseSignal> signals = new ArrayList<>();
        int n = bars.size();
        if (n < 2 || !bars.get(n - 1).date().equals(tradingDate)) {
            return signals;
        }
        DailyBar today = bars.get(n - 1);
        BigDecimal close = today.close();
        BigDecimal previousClose = bars.get(n - 2).close();
        BigDecimal change = close.subtract(previousClose)
                .divide(previousClose, 6, RoundingMode.HALF_UP);

        if (breakoutDays > 0 && n >= breakoutDays + 1) {
            BigDecimal priorHigh = null;
            BigDecimal priorLow = null;
            for (int i = n - 1 - breakoutDays; i <= n - 2; i++) {
                DailyBar bar = bars.get(i);
                priorHigh = priorHigh == null ? bar.high() : priorHigh.max(bar.high());
                priorLow = priorLow == null ? bar.low() : priorLow.min(bar.low());
            }
            if (close.compareTo(priorHigh) > 0) {
                signals.add(new CloseSignal(symbol, Type.BREAKOUT_HIGH, breakoutDays, close, priorHigh, change));
            } else if (close.compareTo(priorLow) < 0) {
                signals.add(new CloseSignal(symbol, Type.BREAKDOWN_LOW, breakoutDays, close, priorLow, change));
            }
        }

        for (int period : maPeriods) {
            if (period < 2 || n < period + 1) {
                continue;
            }
            BigDecimal maToday = average(bars, n - period, n - 1);
            BigDecimal maYesterday = average(bars, n - 1 - period, n - 2);
            boolean wasAtOrBelow = previousClose.compareTo(maYesterday) <= 0;
            boolean wasAtOrAbove = previousClose.compareTo(maYesterday) >= 0;
            if (wasAtOrBelow && close.compareTo(maToday) > 0) {
                signals.add(new CloseSignal(symbol, Type.CROSS_ABOVE_MA, period, close,
                        maToday.setScale(2, RoundingMode.HALF_UP), change));
            } else if (wasAtOrAbove && close.compareTo(maToday) < 0) {
                signals.add(new CloseSignal(symbol, Type.CROSS_BELOW_MA, period, close,
                        maToday.setScale(2, RoundingMode.HALF_UP), change));
            }
        }
        return signals;
    }

    /** bars[from..to]（含）的收盤均價。 */
    private static BigDecimal average(List<DailyBar> bars, int from, int to) {
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = from; i <= to; i++) {
            sum = sum.add(bars.get(i).close());
        }
        return sum.divide(BigDecimal.valueOf(to - from + 1L), MathContext.DECIMAL64);
    }
}
