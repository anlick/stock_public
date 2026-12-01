package idv.anlick.stock.service;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.PaperAccount.NavRow;
import idv.anlick.stock.service.PaperAccount.Position;
import idv.anlick.stock.service.PaperAccount.Trade;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 🧪 模擬交易的 Telegram 訊息。開頭一律是 🧪，不會有任何一行以「🟢 買進訊號」「🔴 賣出訊號」開頭，
 * 避免和真的買賣訊號混淆。
 */
public final class PaperTradingMessages {

    static final String ICON = "🧪";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM/dd");
    private static final String[] WEEKDAYS = {"一", "二", "三", "四", "五", "六", "日"};

    private PaperTradingMessages() {
    }

    /**
     * 模擬買進 / 加碼：
     * <pre>
     * 🧪 模擬買進 NKE 80 股 @ $37.32（第一組）
     * 便宜區 ★★☆ 中｜訊號 12/01 收盤 $37.80
     * 金額 $2,985.60（淨值 10.0%）｜手續費 $2.39｜現金 $27,012.01
     * 停利 $38.63（+3.5%）｜停損 $34.71（-7%）
     * </pre>
     *
     * @param position 成交後的部位
     * @param nav      算部位大小用的盤中淨值
     * @param atr      這一檔的 ATR；% 的組可以是 null
     */
    public static String buy(Trade trade, Position position, PaperSettings settings, BigDecimal nav, BigDecimal atr) {
        String newline = System.lineSeparator();
        PaperAccount.SignalInfo signal = trade.signal();
        StringBuilder text = new StringBuilder(firstLine(trade));
        text.append(newline).append(signal.source()).append(' ').append(stars(signal.strength())).append(' ')
                .append(levelLabel(signal.strength())).append("｜訊號 ").append(DATE.format(signal.time()))
                .append(' ').append(signal.session()).append(" $").append(price(signal.price()));
        text.append(newline).append("金額 ").append(money(trade.amount()))
                .append(String.format(Locale.ROOT, "（淨值 %.1f%%）", percentValue(trade.amount(), nav)))
                .append("｜手續費 ").append(money(trade.fee()))
                .append("｜現金 ").append(money(trade.cashAfter()));
        text.append(newline);
        if (trade.action() == PaperAccount.Action.ADD) {
            text.append("持有 ").append(position.shares()).append(" 股｜均價 ")
                    .append(price(position.averageCost())).append('｜');
        }
        text.append(lines(position, settings, atr));
        return text.toString();
    }

    /** 「停利 $38.63（+3.5%）｜停損 $34.71（-7%）」；用到 ×ATR 時最後加上「｜ATR 1.20」。 */
    static String lines(Position position, PaperSettings settings, BigDecimal atr) {
        StringBuilder text = new StringBuilder("停利 ")
                .append(settings.takeProfitLine(position.averageCost(), atr).map(PaperTradingMessages::dollar)
                        .orElse("--"))
                .append("（").append(settings.takeProfitLabel()).append("）｜停損 ")
                .append(settings.stopLine(position.averageCost(), atr).map(PaperTradingMessages::dollar)
                        .orElse("--"))
                .append("（").append(settings.stopLabel()).append("）");
        if (settings.usesAtr() && atr != null) {
            text.append("｜ATR ").append(price(atr));
        }
        return text.toString();
    }

    /**
     * 模擬賣出：
     * <pre>
     * 🧪 模擬賣出 NKE 80 股 @ $38.70（第一組）
     * 停利｜損益 +$105.53（+3.53%）｜持有 2 天
     * 金額 $3,096.00｜手續費 $2.48｜現金 $30,105.53
     * </pre>
     * 補算的賣出多一行「補算：12/08 日 K 高 39.00／低 37.00，碰到停利線 38.63」。
     *
     * @param bar  補算時觸發的那根日 K；即時賣出為 null
     * @param line 補算時碰到的線（停利線或停損線）
     */
    public static String sell(Trade trade, DailyBar bar, BigDecimal line) {
        String newline = System.lineSeparator();
        StringBuilder text = new StringBuilder(firstLine(trade))
                .append(newline).append(trade.exitReason()).append("｜損益 ").append(signedMoney(trade.realized()))
                .append("（").append(percent(trade.returnRate())).append("）｜持有 ")
                .append(trade.holdingDays()).append(" 天")
                .append(newline).append("金額 ").append(money(trade.amount()))
                .append("｜手續費 ").append(money(trade.fee()))
                .append("｜現金 ").append(money(trade.cashAfter()));
        if (bar != null) {
            text.append(newline).append("補算：").append(DATE.format(bar.date())).append(" 日 K 高 ")
                    .append(price(bar.high())).append("／低 ").append(price(bar.low())).append("，碰到")
                    .append(trade.exitReason()).append("線 ").append(price(line));
        }
        return text.toString();
    }

    /** 「🧪 模擬買進 NKE 80 股 @ $37.32（第一組）」 */
    static String firstLine(Trade trade) {
        return ICON + " 模擬" + trade.action().label() + " " + trade.symbol() + " " + trade.shares() + " 股 @ $"
                + price(trade.price()) + "（" + trade.group().label() + "）";
    }

    /**
     * 收盤摘要裡一組的內容。
     *
     * @param positions 收盤後的持倉（{@link Position#close()} 已更新）
     * @param skips     今天各原因的略過次數，依檢查順序
     */
    public record GroupSummary(PaperGroup group, NavRow nav, List<Position> positions, int maxHoldings,
                               Map<PaperAccount.SkipReason, Integer> skips) {
    }

    /**
     * 每個交易日收盤後的摘要：
     * <pre>
     * 🧪 模擬交易｜12/04（五）收盤
     * 第一組｜淨值 $29,450.00（今日 -5.00%）
     * 　累計 -1.83%｜最大回撤 -5.00%｜現金 $24,000.00
     * 　持倉 2/6 檔｜今日 買 1、賣 0｜已實現 +$105.53
     * 　・NKE 80 股 均價 37.32｜收盤 36.10（-3.27%）
     * 　略過：現金不足 1、財報將至 1
     * 第二組｜…
     * ⚠️ 設定檔第一組有誤（停利 % 與停利 ×ATR 都有填），沿用 12/01 的設定
     * </pre>
     * 每檔持倉的百分比是收盤 ÷ 均價 − 1。
     *
     * @param warnings 「⚠️ 設定檔…」各一行；沒有時為空
     */
    public static String summary(LocalDate date, List<GroupSummary> groups, List<String> warnings) {
        String newline = System.lineSeparator();
        StringBuilder text = new StringBuilder(ICON).append(" 模擬交易｜").append(day(date)).append("收盤");
        for (GroupSummary group : groups) {
            NavRow nav = group.nav();
            text.append(newline).append(group.group().label()).append("｜淨值 ").append(money(nav.nav()))
                    .append("（今日 ").append(percent(nav.dayReturn())).append("）")
                    .append(newline).append("　累計 ").append(percent(nav.cumulativeReturn()))
                    .append("｜最大回撤 ").append(percent(nav.maxDrawdown()))
                    .append("｜現金 ").append(money(nav.cash()))
                    .append(newline).append("　持倉 ").append(nav.holdings()).append('/').append(group.maxHoldings())
                    .append(" 檔｜今日 買 ").append(nav.buys()).append("、賣 ").append(nav.sells())
                    .append("｜已實現 ").append(signedMoney(nav.cumulativeRealized()));
            for (Position position : group.positions()) {
                text.append(newline).append("　・").append(position.symbol()).append(' ').append(position.shares())
                        .append(" 股 均價 ").append(price(position.averageCost()));
                if (position.close() != null) {
                    BigDecimal close = position.close().close();
                    text.append("｜收盤 ").append(price(close)).append("（")
                            .append(percent(PaperAccount.ratio(close.subtract(position.averageCost()),
                                    position.averageCost())))
                            .append("）");
                }
            }
            if (!group.skips().isEmpty()) {
                text.append(newline).append("　略過：").append(String.join("、", group.skips().entrySet().stream()
                        .map(entry -> entry.getKey().label() + " " + entry.getValue())
                        .toList()));
            }
        }
        warnings.forEach(warning -> text.append(newline).append(warning));
        return text.toString();
    }

    /** 「12/04（五）」 */
    static String day(LocalDate date) {
        return DATE.format(date) + "（" + WEEKDAYS[date.getDayOfWeek().getValue() - 1] + "）";
    }

    static String stars(int level) {
        int clamped = Math.max(1, Math.min(3, level));
        return "★".repeat(clamped) + "☆".repeat(3 - clamped);
    }

    static String levelLabel(int level) {
        return switch (level) {
            case 3 -> "強";
            case 2 -> "中";
            default -> "弱";
        };
    }

    /** 「37.32」 */
    static String price(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    /** 「$38.63」 */
    static String dollar(BigDecimal value) {
        return "$" + price(value);
    }

    /** 「$2,985.60」 */
    static String money(BigDecimal value) {
        return String.format(Locale.US, "$%,.2f", value.setScale(2, RoundingMode.HALF_UP));
    }

    /** 「+$105.53」「-$213.41」；0 不帶正負號 */
    static String signedMoney(BigDecimal value) {
        BigDecimal rounded = value.setScale(2, RoundingMode.HALF_UP);
        return (rounded.signum() < 0 ? "-" : rounded.signum() > 0 ? "+" : "") + money(rounded.abs());
    }

    /** 比例 → 「+3.53%」；0 不帶正負號（「0.00%」） */
    static String percent(BigDecimal ratio) {
        BigDecimal value = ratio.movePointRight(2).setScale(2, RoundingMode.HALF_UP);
        return value.signum() == 0 ? "0.00%" : String.format(Locale.ROOT, "%+.2f%%", value);
    }

    private static double percentValue(BigDecimal part, BigDecimal whole) {
        return whole.signum() == 0 ? 0 : part.movePointRight(2).divide(whole, 4, RoundingMode.HALF_UP).doubleValue();
    }
}
