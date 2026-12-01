package idv.anlick.stock.service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/**
 * 模擬交易一組的規則（paper-trading-settings.xlsx 的一欄）。百分比存成比例（0.035 = 3.5%）。
 *
 * <p>停利、停損各自只會用「%」或「×ATR」其中一個，另一個是 null。
 *
 * @param takeProfitPercent 停利線 = 平均成本 × (1 + N)
 * @param takeProfitAtr     停利線 = 平均成本 + N × ATR
 * @param stopPercent       停損線 = 平均成本 × (1 − N)
 * @param stopAtr           停損線 = 平均成本 − N × ATR
 * @param positionSize      新買一檔的金額 = 盤中淨值 × N
 * @param maxPosition       加碼後這檔的市值不超過盤中淨值 × N
 * @param maxHoldings       同時持有的檔數上限
 * @param minStrength       訊號強度 ≥ N 才買
 * @param sources           要跟的訊號來源（{@link TradeSignal} 的來源名稱）
 * @param cooldownDays      賣出當天與之後 N 個交易日不買
 * @param earningsDays      財報日 − 成交日 ≤ N 天時不買
 * @param timeStopDays      首次買進日 + N 天檢查時間停損
 * @param feeRate           手續費率
 */
public record PaperSettings(
        BigDecimal takeProfitPercent, BigDecimal takeProfitAtr,
        BigDecimal stopPercent, BigDecimal stopAtr,
        BigDecimal positionSize, BigDecimal maxPosition,
        int maxHoldings, int minStrength, List<String> sources,
        int cooldownDays, int earningsDays, int timeStopDays, BigDecimal feeRate) {

    /** 設定檔「訊號來源」可以填的名稱，也就是 {@link TradeSignal} 的買進來源。 */
    public static final List<String> KNOWN_SOURCES = List.of(
            TradeSignal.CHEAP_ZONE, TradeSignal.CANDIDATE, TradeSignal.CLOSE, TradeSignal.PRICE_TARGET);

    public PaperSettings {
        // 去掉尾端的 0，內容相同的設定 equals 才會相等（判斷設定有沒有變）
        takeProfitPercent = normalize(takeProfitPercent);
        takeProfitAtr = normalize(takeProfitAtr);
        stopPercent = normalize(stopPercent);
        stopAtr = normalize(stopAtr);
        positionSize = normalize(positionSize);
        maxPosition = normalize(maxPosition);
        feeRate = normalize(feeRate);
        sources = List.copyOf(sources);
    }

    /** 內建預設值（等於 paper-trading-settings.xlsx 預設檔的內容）。 */
    public static PaperSettings defaults(PaperGroup group) {
        boolean first = group == PaperGroup.FIRST;
        return new PaperSettings(
                first ? new BigDecimal("0.035") : null, first ? null : new BigDecimal("1.5"),
                first ? new BigDecimal("0.07") : null, first ? null : new BigDecimal("2"),
                new BigDecimal("0.10"), new BigDecimal("0.16"), 6, 2,
                List.of(TradeSignal.CHEAP_ZONE, TradeSignal.CANDIDATE), 3, 14, 28, new BigDecimal("0.0008"));
    }

    /** 停利或停損有用到 ATR。 */
    public boolean usesAtr() {
        return takeProfitAtr != null || stopAtr != null;
    }

    /** 停利線；用 ×ATR 但沒有 ATR 時為 empty。線本身不四捨五入。 */
    public Optional<BigDecimal> takeProfitLine(BigDecimal averageCost, BigDecimal atr) {
        if (takeProfitPercent != null) {
            return Optional.of(averageCost.multiply(BigDecimal.ONE.add(takeProfitPercent)));
        }
        return atr == null ? Optional.empty() : Optional.of(averageCost.add(takeProfitAtr.multiply(atr)));
    }

    /** 停損線；用 ×ATR 但沒有 ATR 時為 empty。線本身不四捨五入。 */
    public Optional<BigDecimal> stopLine(BigDecimal averageCost, BigDecimal atr) {
        if (stopPercent != null) {
            return Optional.of(averageCost.multiply(BigDecimal.ONE.subtract(stopPercent)));
        }
        return atr == null ? Optional.empty() : Optional.of(averageCost.subtract(stopAtr.multiply(atr)));
    }

    /** 「+3.5%」或「+1.5×ATR」 */
    public String takeProfitLabel() {
        return takeProfitPercent != null ? "+" + plain(takeProfitPercent.movePointRight(2)) + "%"
                : "+" + plain(takeProfitAtr) + "×ATR";
    }

    /** 「-7%」或「-2×ATR」 */
    public String stopLabel() {
        return stopPercent != null ? "-" + plain(stopPercent.movePointRight(2)) + "%"
                : "-" + plain(stopAtr) + "×ATR";
    }

    /** 「便宜區、觀察買點」 */
    public String sourcesText() {
        return String.join("、", sources);
    }

    static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static BigDecimal normalize(BigDecimal value) {
        if (value == null) {
            return null;
        }
        BigDecimal stripped = value.stripTrailingZeros();
        // 0E-8 之類的 0 統一成 0；整數不要變成 1E+1 這種科學記號
        return stripped.signum() == 0 ? BigDecimal.ZERO : stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }
}
