package idv.anlick.stock.service.backtest;

import idv.anlick.stock.service.PaperAccount.SkipReason;

import java.util.EnumMap;
import java.util.Map;

/**
 * 一段期間、一組的買進訊號去向。恆等式：
 * <ul>
 *   <li>買進訊號數 = 來源不符 + 強度不足 + 候選</li>
 *   <li>候選 = 成交 + 各略過原因（同日已買～現金不足）+ 無當日 K 線 + 期末未成交</li>
 * </ul>
 */
public final class SkipStats {

    int signals;
    int sourceMismatch;
    int weak;
    int candidates;
    int filled;
    final Map<SkipReason, Integer> skips = new EnumMap<>(SkipReason.class);
    int noBar;
    int endOfPeriod;

    public int signals() {
        return signals;
    }

    public int sourceMismatch() {
        return sourceMismatch;
    }

    public int weak() {
        return weak;
    }

    public int candidates() {
        return candidates;
    }

    public int filled() {
        return filled;
    }

    public int skipped(SkipReason reason) {
        return skips.getOrDefault(reason, 0);
    }

    public int noBar() {
        return noBar;
    }

    public int endOfPeriod() {
        return endOfPeriod;
    }

    /** 兩條恆等式都成立。 */
    public boolean balanced() {
        int reasons = skips.values().stream().mapToInt(Integer::intValue).sum() + noBar + endOfPeriod;
        return signals == sourceMismatch + weak + candidates && candidates == filled + reasons;
    }
}
