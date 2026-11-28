package idv.anlick.stock.model;

import java.math.BigDecimal;

/**
 * 日線收盤訊號。
 *
 * @param period      N 日（高低點的回看天數，或均線天數）
 * @param close       今日收盤價
 * @param level       被突破 / 跌破的價位（前 N 日高低點，或今日的 N 日均線）
 * @param changeRatio 今日漲跌幅（0.02 = +2%）
 */
public record CloseSignal(
        String symbol,
        Type type,
        int period,
        BigDecimal close,
        BigDecimal level,
        BigDecimal changeRatio) {

    public enum Type {
        BREAKOUT_HIGH("⬆", "突破 %d 日高點", "前高"),
        BREAKDOWN_LOW("⬇", "跌破 %d 日低點", "前低"),
        CROSS_ABOVE_MA("↗", "站上 %d 日均線", "MA%d"),
        CROSS_BELOW_MA("↘", "跌破 %d 日均線", "MA%d");

        private final String icon;
        private final String titleFormat;
        private final String levelFormat;

        Type(String icon, String titleFormat, String levelFormat) {
            this.icon = icon;
            this.titleFormat = titleFormat;
            this.levelFormat = levelFormat;
        }

        public String icon() {
            return icon;
        }

        public String title(int period) {
            return String.format(titleFormat, period);
        }

        public String levelLabel(int period) {
            return levelFormat.contains("%d") ? String.format(levelFormat, period) : levelFormat;
        }
    }
}
