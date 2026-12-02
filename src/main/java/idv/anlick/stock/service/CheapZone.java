package idv.anlick.stock.service;

import idv.anlick.stock.model.DailyBar;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 便宜區：以最後一根日 K 的收盤，判斷股價相對「自己近期走勢」是否偏低。只看技術面，不看估值。
 *
 * <p>三個條件（門檻見 {@link Rules}，可在 application.yml 調整）：
 * <ol>
 *   <li>收盤低於 MA20 至少 1 個 ATR：(收盤 − MA20) ÷ ATR ≤ −1</li>
 *   <li>RSI(14) ≤ 35</li>
 *   <li>52 週位置 ≤ 25%：(收盤 − 52 週最低) ÷ (52 週最高 − 52 週最低)</li>
 * </ol>
 * 至少符合 {@link Rules#minConditions()} 條（預設 1，即任一條）才算在便宜區，再依長期趨勢分成：
 * <ul>
 *   <li>回檔便宜：收盤在 MA200 之上（長期向上、短期回檔）</li>
 *   <li>超跌（趨勢向下）：收盤在 MA200 之下（跌深，但可能繼續跌）</li>
 * </ul>
 * 不足 200 根日 K 時改用 MA50 判斷長期趨勢；不足 50 根不判斷。
 * 強度沿用 {@link SignalStrength}：基礎分 = 符合條件數，再做趨勢、放量、財報等加減分。
 */
public final class CheapZone {

    public static final int RSI_PERIOD = 14;
    static final int MA_PERIOD = 20;
    public static final int LONG_MA = 200;
    public static final int FALLBACK_MA = 50;
    /** 約一年的交易日。 */
    static final int YEAR_BARS = 252;
    public static final int CONDITIONS = 3;

    private CheapZone() {
    }

    /**
     * @param belowMa20Atr    收盤低於 MA20 至少幾個 ATR（正數，1.0 = 一個 ATR）
     * @param rsiMax          RSI(14) 小於等於此值算偏低
     * @param yearPositionMax 52 週位置小於等於此值算低檔（0.25 = 25%）
     * @param minConditions   至少符合幾條才算在便宜區（1～3）
     * @param reentryDays     前幾個交易日都不在便宜區，今天進入才推播（避免指標在門檻附近來回時重複通知）
     */
    public record Rules(BigDecimal belowMa20Atr, double rsiMax, BigDecimal yearPositionMax,
                        int minConditions, int reentryDays) {

        public static final Rules DEFAULT = new Rules(BigDecimal.ONE, 35, new BigDecimal("0.25"), 1, 5);

        public Rules {
            minConditions = Math.max(1, Math.min(CONDITIONS, minConditions));
        }

        /** 「至少符合 2 條」；設為 1 時為「符合任一條」。 */
        public String requirement() {
            return minConditions == 1 ? "符合任一條" : "至少符合 " + minConditions + " 條";
        }

        /** 「收盤低於 MA20 ≥ 1 ATR、RSI ≤ 35、52 週位置 ≤ 25%」 */
        public String describe() {
            return String.format("收盤低於 MA20 ≥ %s ATR、RSI ≤ %s、52 週位置 ≤ %s%%",
                    belowMa20Atr.stripTrailingZeros().toPlainString(),
                    BigDecimal.valueOf(rsiMax).stripTrailingZeros().toPlainString(),
                    yearPositionMax.movePointRight(2).stripTrailingZeros().toPlainString());
        }
    }

    public enum Zone {
        PULLBACK("回檔便宜"),
        OVERSOLD("超跌（趨勢向下）");

        private final String label;

        Zone(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /**
     * 一檔股票在某天收盤的便宜區讀數；算不出來的欄位為 null，對應條件視為不符合。
     *
     * @param changeRatio  當日漲跌（0.02 = +2%）
     * @param ma20Distance (收盤 − MA20) ÷ ATR，負數 = 在 MA20 之下
     * @param yearPosition 收盤在 52 週（不足一年時用現有資料）高低區間的位置：0 = 最低，1 = 最高
     * @param longMa        判斷長期趨勢的均線（MA200，不足 200 根時為 MA50）
     * @param minConditions 至少符合幾條才算在便宜區
     * @param prices        下一個交易日收盤跌到多少就符合各條件（估計）；算不出來時為 null
     */
    public record Reading(String symbol, LocalDate date, BigDecimal close, BigDecimal changeRatio,
                          BigDecimal ma20, BigDecimal atr, BigDecimal ma20Distance, Double rsi,
                          BigDecimal yearLow, BigDecimal yearHigh, BigDecimal yearPosition,
                          BigDecimal longMa, int longMaPeriod,
                          boolean belowMa20, boolean rsiLow, boolean nearYearLow,
                          int minConditions, Prices prices) {

        /** 便宜價；算不出來時為 null。 */
        public BigDecimal cheapPrice() {
            return prices == null ? null : prices.cheapPrice();
        }

        /** 便宜價 ÷ 收盤 − 1：-0.034 = 再跌 3.4% 就進便宜區；正數 = 持平或小漲也會符合。 */
        public BigDecimal cheapDistance() {
            BigDecimal cheap = cheapPrice();
            return cheap == null || close.signum() <= 0 ? null
                    : cheap.divide(close, MathContext.DECIMAL64).subtract(BigDecimal.ONE);
        }

        public int conditionsMet() {
            return (belowMa20 ? 1 : 0) + (rsiLow ? 1 : 0) + (nearYearLow ? 1 : 0);
        }

        /** 不在便宜區時為 null。 */
        public Zone zone() {
            if (conditionsMet() < Math.max(1, minConditions) || longMa == null) {
                return null;
            }
            return close.compareTo(longMa) >= 0 ? Zone.PULLBACK : Zone.OVERSOLD;
        }

        public boolean inZone() {
            return zone() != null;
        }

        /** 「MA200 138.50 之上」；不足 200 根日 K 時「MA50 138.50 之上（不足 200 日）」。 */
        public String longMaLabel() {
            String side = close.compareTo(longMa) >= 0 ? "之上" : "之下";
            return "MA" + longMaPeriod + " " + price(longMa) + " " + side
                    + (longMaPeriod < LONG_MA ? "（不足 " + LONG_MA + " 日）" : "");
        }

        /** 只列出符合的條件，例如「距 MA20 -1.3 ATR、RSI 32」。 */
        public String metConditions() {
            List<String> parts = new ArrayList<>();
            if (belowMa20) {
                parts.add(ma20Text());
            }
            if (rsiLow) {
                parts.add(rsiText());
            }
            if (nearYearLow) {
                parts.add(yearText());
            }
            return String.join("、", parts);
        }

        /** 三個條件都列出，符合的加 ✓：「距 MA20 -1.3 ATR ✓｜RSI 32 ✓｜52 週位置 41%」 */
        public String allConditions() {
            return ma20Text() + (belowMa20 ? " ✓" : "")
                    + "｜" + rsiText() + (rsiLow ? " ✓" : "")
                    + "｜" + yearText() + (nearYearLow ? " ✓" : "");
        }

        private String ma20Text() {
            return ma20Distance == null ? "距 MA20 --" : String.format("距 MA20 %+.1f ATR", ma20Distance.doubleValue());
        }

        private String rsiText() {
            return rsi == null ? "RSI --" : String.format("RSI %.0f", rsi);
        }

        private String yearText() {
            return yearPosition == null ? "52 週位置 --"
                    : String.format("52 週位置 %.0f%%", yearPosition.movePointRight(2).doubleValue());
        }
    }

    /** 以 bars 最後一根（舊到新）計算；不足 50 根日 K 時為 empty。 */
    public static Optional<Reading> read(String symbol, List<DailyBar> bars, Rules rules) {
        int n = bars.size();
        if (n < FALLBACK_MA) {
            return Optional.empty();
        }
        DailyBar last = bars.get(n - 1);
        BigDecimal close = last.close();
        BigDecimal previousClose = bars.get(n - 2).close();
        BigDecimal changeRatio = previousClose.signum() > 0
                ? close.subtract(previousClose).divide(previousClose, 6, RoundingMode.HALF_UP) : null;

        BigDecimal ma20 = average(bars, MA_PERIOD);
        BigDecimal atr = VolatilityService.compute(symbol, bars).map(stats -> stats.atr()).orElse(null);
        BigDecimal ma20Distance = atr == null || atr.signum() <= 0 ? null
                : close.subtract(ma20).divide(atr, MathContext.DECIMAL64);
        Double rsi = rsi(bars, RSI_PERIOD);

        BigDecimal yearHigh = null;
        BigDecimal yearLow = null;
        for (int i = Math.max(0, n - YEAR_BARS); i < n; i++) {
            DailyBar bar = bars.get(i);
            yearHigh = yearHigh == null ? bar.high() : yearHigh.max(bar.high());
            yearLow = yearLow == null ? bar.low() : yearLow.min(bar.low());
        }
        BigDecimal yearPosition = yearHigh.compareTo(yearLow) <= 0 ? null
                : close.subtract(yearLow).divide(yearHigh.subtract(yearLow), MathContext.DECIMAL64);

        int longMaPeriod = n >= LONG_MA ? LONG_MA : FALLBACK_MA;
        BigDecimal longMa = average(bars, longMaPeriod);

        boolean belowMa20 = ma20Distance != null && ma20Distance.compareTo(rules.belowMa20Atr().negate()) <= 0;
        boolean rsiLow = rsi != null && rsi <= rules.rsiMax();
        boolean nearYearLow = yearPosition != null && yearPosition.compareTo(rules.yearPositionMax()) <= 0;

        return Optional.of(new Reading(symbol, last.date(), close, changeRatio, ma20, atr, ma20Distance, rsi,
                yearLow, yearHigh, yearPosition, longMa, longMaPeriod, belowMa20, rsiLow, nearYearLow,
                rules.minConditions(),
                prices(bars, atr, yearLow, yearHigh, rules)));
    }

    /**
     * 今天「新進入」便宜區：最後一根在便宜區，且前 reentryDays 個交易日都不在便宜區。
     * 已經在便宜區好幾天的股票不重複推播（每日簡報仍會列出）。
     */
    public static boolean entered(String symbol, List<DailyBar> bars, Rules rules) {
        Optional<Reading> today = read(symbol, bars, rules);
        if (today.isEmpty() || !today.get().inZone()) {
            return false;
        }
        for (int back = 1; back <= rules.reentryDays(); back++) {
            Optional<Reading> earlier = read(symbol, bars.subList(0, bars.size() - back), rules);
            if (earlier.isEmpty()) {
                break;
            }
            if (earlier.get().inZone()) {
                return false;
            }
        }
        return true;
    }

    /** 便宜區的買進強度：基礎分 = 符合條件數（1～3），規則名稱 = 「回檔便宜」或「超跌（趨勢向下）」。 */
    public static SignalStrength.Result strength(Reading reading, SignalStrength.Inputs inputs) {
        return strength(reading, inputs, List.of());
    }

    /**
     * 同上，另外在同一天收盤也出現賣出訊號時扣 1 分（價格便宜了但還在跌）。
     * 依據寫「同日跌破 20 日低點 −1」；好幾個賣出訊號時以「／」分隔，仍只扣 1 分。
     *
     * @param sameDaySells 同一天的收盤賣出訊號名稱，例如「跌破 20 日低點」；沒有時為空 list
     */
    public static SignalStrength.Result strength(Reading reading, SignalStrength.Inputs inputs,
                                                 List<String> sameDaySells) {
        List<SignalStrength.Adjustment> extra = sameDaySells.isEmpty() ? List.of()
                : List.of(new SignalStrength.Adjustment(-1, "同日" + String.join("／", sameDaySells) + " −1"));
        return SignalStrength.score(SignalStrength.Side.BUY, reading.conditionsMet(),
                reading.zone().label(), inputs, extra);
    }

    /**
     * 下一個交易日收盤跌到多少（含）就符合各條件；條件 ① 假設 ATR 不變、條件 ③ 假設 52 週高低不變，所以是估計值。
     * 算不出來（資料不足、價格 ≤ 0）的欄位為 null。
     *
     * @param ma20Price  ① 收盤 = 含當天的 MA20 − N×ATR
     * @param rsiPrice   ② 收盤讓 RSI(14) 剛好降到門檻；比今天收盤高代表持平或小漲 RSI 也會在門檻以下
     * @param yearPrice  ③ 52 週最低 + 門檻 × (52 週最高 − 52 週最低)
     * @param cheapPrice 便宜價：三個價格由高到低的第 minConditions 個，收盤跌到這裡就符合至少 minConditions 條
     */
    public record Prices(BigDecimal ma20Price, BigDecimal rsiPrice, BigDecimal yearPrice, BigDecimal cheapPrice) {
    }

    static Prices prices(List<DailyBar> bars, BigDecimal atr, BigDecimal yearLow, BigDecimal yearHigh, Rules rules) {
        int n = bars.size();
        BigDecimal close = bars.get(n - 1).close();

        // ① P − (前 19 天收盤合計 + P) ÷ 20 = −N×ATR → P = (前 19 天合計 − 20×N×ATR) ÷ 19
        BigDecimal ma20Price = null;
        if (atr != null && atr.signum() > 0 && n >= MA_PERIOD - 1) {
            BigDecimal sum = BigDecimal.ZERO;
            for (int i = n - (MA_PERIOD - 1); i < n; i++) {
                sum = sum.add(bars.get(i).close());
            }
            ma20Price = sum.subtract(atr.multiply(rules.belowMa20Atr()).multiply(BigDecimal.valueOf(MA_PERIOD)))
                    .divide(BigDecimal.valueOf(MA_PERIOD - 1), MathContext.DECIMAL64);
        }

        // ② 明天漲跌 d 之後：平均漲幅 = (13g + max(d, 0)) ÷ 14、平均跌幅 = (13l + max(−d, 0)) ÷ 14，
        //   RSI ≤ 門檻 ⇔ 平均漲幅 ÷ 平均跌幅 ≤ r = 門檻 ÷ (100 − 門檻)
        BigDecimal rsiPrice = null;
        double[] averages = wilderAverages(bars, RSI_PERIOD);
        if (averages != null && rules.rsiMax() > 0 && rules.rsiMax() < 100) {
            double r = rules.rsiMax() / (100 - rules.rsiMax());
            double k = RSI_PERIOD - 1;
            double gain = averages[0];
            double loss = averages[1];
            double move = gain <= loss * r
                    ? k * (loss * r - gain)       // 小漲也會在門檻以下
                    : -(k * gain / r - k * loss); // 要跌這麼多
            rsiPrice = close.add(BigDecimal.valueOf(move));
        }

        BigDecimal yearPrice = yearHigh.compareTo(yearLow) > 0
                ? yearLow.add(yearHigh.subtract(yearLow).multiply(rules.yearPositionMax()))
                : null;

        ma20Price = positive(ma20Price);
        rsiPrice = positive(rsiPrice);
        yearPrice = positive(yearPrice);
        List<BigDecimal> available = new ArrayList<>();
        for (BigDecimal value : new BigDecimal[]{ma20Price, rsiPrice, yearPrice}) {
            if (value != null) {
                available.add(value);
            }
        }
        available.sort(java.util.Comparator.reverseOrder());
        BigDecimal cheapPrice = available.size() >= rules.minConditions()
                ? available.get(rules.minConditions() - 1) : null;
        return new Prices(ma20Price, rsiPrice, yearPrice, cheapPrice);
    }

    /** 四捨五入到 0.01；小於等於 0（跌到 0 也達不到）時為 null。 */
    private static BigDecimal positive(BigDecimal value) {
        if (value == null) {
            return null;
        }
        BigDecimal rounded = value.setScale(2, RoundingMode.HALF_UP);
        return rounded.signum() > 0 ? rounded : null;
    }

    /**
     * Wilder 平滑法的 RSI：前 period 個漲跌取簡單平均，之後每天以 (前值 × (period − 1) + 今日) ÷ period 更新。
     * 資料不足 period + 1 根時為 null；整段沒有漲跌時為 50。
     */
    static Double rsi(List<DailyBar> bars, int period) {
        double[] averages = wilderAverages(bars, period);
        if (averages == null) {
            return null;
        }
        double gain = averages[0];
        double loss = averages[1];
        if (loss == 0) {
            return gain == 0 ? 50.0 : 100.0;
        }
        return 100 - 100 / (1 + gain / loss);
    }

    /** [平均漲幅, 平均跌幅]（Wilder 平滑，到最後一根為止）；資料不足 period + 1 根時為 null。 */
    private static double[] wilderAverages(List<DailyBar> bars, int period) {
        int n = bars.size();
        if (n < period + 1) {
            return null;
        }
        double gain = 0;
        double loss = 0;
        for (int i = 1; i <= period; i++) {
            double change = change(bars, i);
            gain += Math.max(change, 0);
            loss += Math.max(-change, 0);
        }
        gain /= period;
        loss /= period;
        for (int i = period + 1; i < n; i++) {
            double change = change(bars, i);
            gain = (gain * (period - 1) + Math.max(change, 0)) / period;
            loss = (loss * (period - 1) + Math.max(-change, 0)) / period;
        }
        return new double[]{gain, loss};
    }

    private static double change(List<DailyBar> bars, int i) {
        return bars.get(i).close().subtract(bars.get(i - 1).close()).doubleValue();
    }

    /** 最後 period 根的收盤均價（含最後一根）。 */
    private static BigDecimal average(List<DailyBar> bars, int period) {
        int n = bars.size();
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = n - period; i < n; i++) {
            sum = sum.add(bars.get(i).close());
        }
        return sum.divide(BigDecimal.valueOf(period), MathContext.DECIMAL64);
    }

    private static String price(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }
}
