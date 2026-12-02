package idv.anlick.stock.service;

import idv.anlick.stock.model.MarketSession;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.List;

/**
 * 買進 / 賣出訊號的強度。只計算「有幾個條件同時支持這個方向」，不是勝率，也沒有經過回測。
 *
 * <p>強度 = 規則的基礎分 + 下列調整，結果限制在 1（弱）～ 3（強）：
 * <pre>
 *                         買進    賣出
 * 趨勢向上（MA20 &gt; MA50 且現價在 MA50 之上）   +1      −1
 * 趨勢向下（MA20 &lt; MA50 且現價在 MA50 之下）   −1      +1
 * 當日量 ≥ 1.5 倍前 20 日均量（只有收盤訊號，
 *   且當日漲跌與訊號同方向：買進收漲、賣出收跌） +1      +1
 * 現價高於 MA20 超過 2×ATR（追高 / 漲多）       −1      +1
 * 財報在 7 天內（買進）/ 3 天內（賣出）          −1      +1
 * 盤前 / 盤後價格（成交量少）                    −1      −1
 * 同日收盤賣出訊號（只有便宜區，見 {@link CheapZone}） −1      —
 * </pre>
 * 缺資料的條件不加也不扣。規則專屬的加減分用 {@link Adjustment} 傳入，排在通用條件之後。
 */
public final class SignalStrength {

    public static final int BUY_EARNINGS_DAYS = 7;
    public static final int SELL_EARNINGS_DAYS = 3;
    static final BigDecimal STRETCH_ATR = new BigDecimal("2");
    static final double VOLUME_RATIO = 1.5;

    private SignalStrength() {
    }

    public enum Side {
        BUY("🟢", "買進"),
        SELL("🔴", "賣出");

        private final String icon;
        private final String label;

        Side(String icon, String label) {
            this.icon = icon;
            this.label = label;
        }

        public String icon() {
            return icon;
        }

        public String label() {
            return label;
        }

        /** 「🟢 買進訊號」：每則訊號訊息、收盤訊號每一段的開頭。 */
        public String title() {
            return icon + " " + label + "訊號";
        }
    }

    /** 訊息中是否有買進 / 賣出訊號（某一行以「🟢 買進訊號」或「🔴 賣出訊號」開頭）。 */
    public static boolean containsTradeSignal(String text) {
        if (text == null) {
            return false;
        }
        return text.lines().anyMatch(line -> {
            for (Side side : Side.values()) {
                if (line.startsWith(side.title())) {
                    return true;
                }
            }
            return false;
        });
    }

    /**
     * 每天更新一次、與當下價格無關的資料；不知道的欄位填 null。
     *
     * @param earningsInDays 距離下一次財報的天數（0 = 今天）
     */
    public record Daily(BigDecimal atr, BigDecimal ma20, BigDecimal ma50, Long earningsInDays) {

        public static final Daily NONE = new Daily(null, null, null, null);
    }

    /**
     * @param session     null 或 REGULAR 視為盤中；PRE / POST 扣分
     * @param volumeRatio 當日成交量 ÷ 前 20 日均量；盤中即時訊號沒有完整日量，填 null
     * @param dayChange   當日漲跌幅（0.02 = +2%）；放量只在漲跌和訊號同方向時加分，不知道時填 null
     */
    public record Inputs(BigDecimal price, Daily daily, MarketSession session,
                         Double volumeRatio, BigDecimal dayChange) {

        public Inputs(BigDecimal price, Daily daily, MarketSession session) {
            this(price, daily, session, null, null);
        }

        public Inputs(BigDecimal price, Daily daily, MarketSession session, Double volumeRatio) {
            this(price, daily, session, volumeRatio, null);
        }
    }

    /**
     * @param base        規則的基礎分
     * @param adjustments 例如「趨勢向上 +1」，依判斷順序
     */
    public record Result(Side side, int level, String rule, int base, List<String> adjustments, boolean fixed) {

        /** ★★☆ */
        public String stars() {
            return "★".repeat(level) + "☆".repeat(3 - level);
        }

        public String levelLabel() {
            return switch (level) {
                case 3 -> "強";
                case 2 -> "中";
                default -> "弱";
            };
        }

        /** 「🟢 買進訊號｜強度 ★★☆ 中」 */
        public String header() {
            return side.title() + "｜強度 " + stars() + " " + levelLabel();
        }

        /** 「依據：突破 20 日高點 基礎 2、趨勢向上 +1」 */
        public String basis() {
            return "依據：" + rule + " " + shortReasons();
        }

        /** 「基礎 2、趨勢向上 +1」：規則名稱已寫在別處時使用。 */
        public String shortReasons() {
            if (fixed) {
                return "固定為" + levelLabel();
            }
            List<String> parts = new ArrayList<>();
            parts.add("基礎 " + base);
            parts.addAll(adjustments);
            return String.join("、", parts);
        }
    }

    /**
     * 只有某個規則才有的加減分，例如便宜區的「同日跌破 20 日低點 −1」。
     *
     * @param delta 加減的分數
     * @param label 依據裡顯示的文字，要自己帶正負號
     */
    public record Adjustment(int delta, String label) {
    }

    /** 不做加減分的訊號，例如依自己設定觸發的停損。 */
    public static Result fixed(Side side, int level, String rule) {
        return new Result(side, clamp(level), rule, level, List.of(), true);
    }

    public static Result score(Side side, int base, String rule, Inputs inputs) {
        return score(side, base, rule, inputs, List.of());
    }

    /**
     * @param extra 規則專屬的加減分，在通用條件之後、限制到 1～3 之前加上
     */
    public static Result score(Side side, int base, String rule, Inputs inputs, List<Adjustment> extra) {
        boolean buy = side == Side.BUY;
        Daily daily = inputs.daily() == null ? Daily.NONE : inputs.daily();
        BigDecimal price = inputs.price();
        List<String> adjustments = new ArrayList<>();
        int score = base;

        if (price != null && daily.ma20() != null && daily.ma50() != null) {
            boolean up = daily.ma20().compareTo(daily.ma50()) > 0 && price.compareTo(daily.ma50()) > 0;
            boolean down = daily.ma20().compareTo(daily.ma50()) < 0 && price.compareTo(daily.ma50()) < 0;
            if (up) {
                score += buy ? 1 : -1;
                adjustments.add("趨勢向上 " + (buy ? "+1" : "−1"));
            } else if (down) {
                score += buy ? -1 : 1;
                adjustments.add("趨勢向下 " + (buy ? "−1" : "+1"));
            }
        }

        Double volumeRatio = inputs.volumeRatio();
        if (volumeRatio != null && volumeRatio >= VOLUME_RATIO) {
            // 放量確認的是當天的走勢：買進要收漲、賣出要收跌才加分
            BigDecimal change = inputs.dayChange();
            boolean agrees = change == null || (buy ? change.signum() > 0 : change.signum() < 0);
            if (agrees) {
                score += 1;
                adjustments.add(String.format("量 %.1f 倍 +1", volumeRatio));
            } else {
                adjustments.add(String.format("量 %.1f 倍但當日%s，不加分", volumeRatio,
                        change.signum() == 0 ? "平盤" : (change.signum() > 0 ? "收漲" : "收跌")));
            }
        }

        if (price != null && daily.ma20() != null
                && daily.atr() != null && daily.atr().signum() > 0) {
            BigDecimal stretch = price.subtract(daily.ma20()).divide(daily.atr(), MathContext.DECIMAL64);
            if (stretch.compareTo(STRETCH_ATR) > 0) {
                score += buy ? -1 : 1;
                adjustments.add(String.format("高於 MA20 %.1f×ATR（%s）%s",
                        stretch.doubleValue(), buy ? "追高" : "漲多", buy ? "−1" : "+1"));
            }
        }

        Long days = daily.earningsInDays();
        if (days != null && days >= 0) {
            if (buy && days <= BUY_EARNINGS_DAYS) {
                score -= 1;
                adjustments.add(countdown(days) + "財報 −1");
            } else if (!buy && days <= SELL_EARNINGS_DAYS) {
                score += 1;
                adjustments.add(countdown(days) + "財報 +1");
            }
        }

        MarketSession session = inputs.session();
        if (session != null && session.isExtendedHours()) {
            score -= 1;
            adjustments.add(session.label() + "量少 −1");
        }

        for (Adjustment adjustment : extra) {
            score += adjustment.delta();
            adjustments.add(adjustment.label());
        }

        return new Result(side, clamp(score), rule, base, List.copyOf(adjustments), false);
    }

    private static int clamp(int score) {
        return Math.max(1, Math.min(3, score));
    }

    private static String countdown(long days) {
        if (days == 0) {
            return "今天";
        }
        return days == 1 ? "明天" : days + " 天後";
    }
}
