package idv.anlick.stock.service;

import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.model.PriceTarget;
import idv.anlick.stock.model.SessionSummary;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 盤前 / 盤後警示規則：
 * <ol>
 *   <li>分級漲跌警示：相對最近收盤價的漲跌幅第一次越過某一級門檻時通知一次，
 *       同一時段內同方向只在升到更高一級時才再通知。
 *       門檻預設依每檔的 14 日 ATR% 乘上倍數（預設 1× / 2×），
 *       沒有 ATR 資料時退回固定門檻（例如 3% / 5% / 8%）。</li>
 *   <li>時段摘要：盤前結束前 N 分鐘、盤後開始 M 分鐘後，各發一則所有標的的漲跌排行。</li>
 *   <li>買入 / 賣出價：沿用 portfolio.xlsx 的設定，盤前盤後價格觸及時通知，
 *       訊息開頭標示買進 / 賣出訊號與強度（{@link SignalStrength}）。分級漲跌警示只是價格異動，不標示買賣。</li>
 * </ol>
 * 狀態只保存在記憶體，換到新的時段（或新的一天）就重置。
 */
@Component
public class ExtendedHoursAlertEvaluator {

    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final int PERCENTAGE_SCALE = 4;

    private final List<BigDecimal> fixedThresholds;
    private final boolean atrMode;
    private final List<BigDecimal> atrMultipliers;
    private final BigDecimal minThreshold;
    private final Duration preSummaryBeforeEnd;
    private final Duration postSummaryAfterStart;

    private SessionKey currentKey;
    private final Map<String, Integer> upTierBySymbol = new HashMap<>();
    private final Map<String, Integer> downTierBySymbol = new HashMap<>();
    private final Set<String> priceAlertsSent = new HashSet<>();
    private boolean summarySent;

    /** 只用固定門檻。 */
    public ExtendedHoursAlertEvaluator(
            List<BigDecimal> thresholds,
            long preSummaryMinutesBeforeEnd,
            long postSummaryMinutesAfterStart) {
        this(thresholds, preSummaryMinutesBeforeEnd, postSummaryMinutesAfterStart,
                "fixed", List.of(), BigDecimal.ZERO);
    }

    @Autowired
    public ExtendedHoursAlertEvaluator(
            @Value("${stock.extended-alert.thresholds:0.03,0.05,0.08}")
            List<BigDecimal> thresholds,
            @Value("${stock.extended-alert.pre-summary-minutes-before-end:10}")
            long preSummaryMinutesBeforeEnd,
            @Value("${stock.extended-alert.post-summary-minutes-after-start:30}")
            long postSummaryMinutesAfterStart,
            @Value("${stock.extended-alert.threshold-mode:atr}")
            String thresholdMode,
            @Value("${stock.extended-alert.atr-multipliers:1.0,2.0}")
            List<BigDecimal> atrMultipliers,
            @Value("${stock.extended-alert.min-threshold:0.01}")
            BigDecimal minThreshold) {
        this.fixedThresholds = positiveSorted(thresholds);
        this.atrMode = "atr".equalsIgnoreCase(thresholdMode.strip());
        this.atrMultipliers = positiveSorted(atrMultipliers);
        this.minThreshold = minThreshold == null ? BigDecimal.ZERO : minThreshold.abs();
        this.preSummaryBeforeEnd = Duration.ofMinutes(preSummaryMinutesBeforeEnd);
        this.postSummaryAfterStart = Duration.ofMinutes(postSummaryMinutesAfterStart);
    }

    private static List<BigDecimal> positiveSorted(List<BigDecimal> values) {
        return values.stream()
                .filter(Objects::nonNull)
                .map(BigDecimal::abs)
                .filter(value -> value.compareTo(BigDecimal.ZERO) > 0)
                .distinct()
                .sorted()
                .toList();
    }

    public List<String> evaluate(List<ExtendedHoursQuote> quotes, Instant now) {
        return evaluate(quotes, AlertContext.EMPTY, now);
    }

    public List<String> evaluate(
            List<ExtendedHoursQuote> quotes, Map<String, PriceTarget> targets, Instant now) {
        return evaluate(quotes, new AlertContext(targets, Map.of(), List.of()), now);
    }

    /**
     * 依本輪抓到的報價產生要送出的訊息；非盤前 / 盤後的報價會被忽略。
     */
    public List<String> evaluate(
            List<ExtendedHoursQuote> quotes, AlertContext context, Instant now) {
        return evaluateWithSummary(quotes, context, now).messages();
    }

    /** 同 {@link #evaluate}，另外帶出本輪產生的時段摘要資料（沒有產生摘要時為 empty）。 */
    public synchronized Evaluation evaluateWithSummary(
            List<ExtendedHoursQuote> quotes, AlertContext context, Instant now) {
        List<ExtendedHoursQuote> extended = quotes.stream()
                .filter(quote -> quote.session().isExtendedHours())
                .filter(quote -> quote.sessionStart() != null)
                .toList();
        if (extended.isEmpty()) {
            return new Evaluation(List.of(), Optional.empty(), List.of());
        }

        ExtendedHoursQuote sample = extended.get(0);
        resetIfNewSession(new SessionKey(sample.sessionDate(), sample.session()));

        List<String> messages = new ArrayList<>();
        List<TradeSignal> signals = new ArrayList<>();
        for (ExtendedHoursQuote quote : extended) {
            String key = quote.symbol().toUpperCase(Locale.ROOT);
            // 靜音的股票不發警示，但仍列在時段摘要中
            if (context.mutedSymbols().contains(key)) {
                continue;
            }
            tierAlert(quote, tiersFor(key, context)).ifPresent(messages::add);
            PriceTarget target = context.targets().get(key);
            if (target != null) {
                priceTargetAlert(quote, target,
                        context.daily().getOrDefault(key, SignalStrength.Daily.NONE))
                        .ifPresent(alert -> {
                            messages.add(alert.message());
                            signals.add(alert.signal());
                        });
            }
        }
        Optional<SessionSummary> summaryData = Optional.empty();
        if (!summarySent && isSummaryDue(sample, now)) {
            summarySent = true;
            messages.add(summary(extended, sample, context, now));
            summaryData = Optional.of(summaryData(extended, sample, context, now));
        }
        return new Evaluation(messages, summaryData, signals);
    }

    private static SessionSummary summaryData(List<ExtendedHoursQuote> quotes, ExtendedHoursQuote sample,
                                              AlertContext context, Instant now) {
        List<SessionSummary.Row> rows = quotes.stream()
                .sorted(Comparator.comparing(ExtendedHoursQuote::symbol))
                .map(quote -> new SessionSummary.Row(quote.symbol(), quote.lastPrice(),
                        quote.referencePrice(), quote.changeRatio().orElse(null),
                        context.atrPercent().get(quote.symbol().toUpperCase(Locale.ROOT)),
                        quote.lastTradeTime()))
                .toList();
        return new SessionSummary(sample.session(), sample.sessionDate(), now, rows);
    }

    /** 本輪要送出的訊息、有產生時段摘要時的摘要資料，以及本輪送出的買賣訊號。 */
    public record Evaluation(List<String> messages, Optional<SessionSummary> summary,
                             List<TradeSignal> signals) {
    }

    private void resetIfNewSession(SessionKey key) {
        if (!key.equals(currentKey)) {
            currentKey = key;
            upTierBySymbol.clear();
            downTierBySymbol.clear();
            priceAlertsSent.clear();
            summarySent = false;
        }
    }

    /** 這檔股票適用的門檻，由低到高。 */
    List<Tier> tiersFor(String symbol, AlertContext context) {
        BigDecimal atrPercent = context.atrPercent().get(symbol);
        if (atrMode && !atrMultipliers.isEmpty()
                && atrPercent != null && atrPercent.compareTo(BigDecimal.ZERO) > 0) {
            List<Tier> tiers = new ArrayList<>();
            for (BigDecimal multiplier : atrMultipliers) {
                BigDecimal ratio = atrPercent.multiply(multiplier).max(minThreshold);
                // 低波動股票的多個倍數可能都被下限墊到同一個值，只保留第一級
                if (!tiers.isEmpty() && ratio.compareTo(tiers.get(tiers.size() - 1).ratio()) <= 0) {
                    continue;
                }
                tiers.add(new Tier(ratio, plain(multiplier) + "×ATR（" + plainPercent(ratio) + "）"));
            }
            return tiers;
        }
        return fixedThresholds.stream()
                .map(ratio -> new Tier(ratio, plainPercent(ratio)))
                .toList();
    }

    private Optional<String> tierAlert(ExtendedHoursQuote quote, List<Tier> tiers) {
        Optional<BigDecimal> change = quote.changeRatio();
        if (change.isEmpty() || tiers.isEmpty()) {
            return Optional.empty();
        }
        BigDecimal ratio = change.get();
        int tier = -1;
        for (int i = 0; i < tiers.size(); i++) {
            if (ratio.abs().compareTo(tiers.get(i).ratio()) >= 0) {
                tier = i;
            }
        }
        if (tier < 0) {
            return Optional.empty();
        }

        Map<String, Integer> alerted = ratio.signum() > 0 ? upTierBySymbol : downTierBySymbol;
        if (tier <= alerted.getOrDefault(quote.symbol(), -1)) {
            return Optional.empty();
        }
        alerted.put(quote.symbol(), tier);

        String direction = ratio.signum() > 0 ? "上漲" : "下跌";
        return Optional.of(String.format("%s %s%s %s %s（越過 %s 門檻）%n現價 %s｜基準收盤 %s%n%s",
                quote.session().icon(),
                quote.session().label(),
                direction,
                quote.symbol(),
                percent(ratio),
                tiers.get(tier).label(),
                plain(quote.lastPrice()),
                plain(quote.referencePrice()),
                timeLine(quote.lastTradeTime())));
    }

    /**
     * 與盤中 {@code Scheduler} 相同的判斷：
     * 現價高於賣出價超過 percentage → 賣出告警；現價低於買入價超過 percentage → 買入告警。
     * 盤前盤後成交稀疏，同一時段、同一個價位只通知一次；在 xlsx 改了價位就會重新監控。
     */
    private Optional<TradeSignal.Alert> priceTargetAlert(ExtendedHoursQuote quote, PriceTarget target,
                                                         SignalStrength.Daily daily) {
        BigDecimal price = quote.lastPrice();
        if (price == null || price.compareTo(BigDecimal.ZERO) <= 0 || target.percentage() == null) {
            return Optional.empty();
        }

        if (target.hasSellPrice()) {
            BigDecimal rise = price.subtract(target.sellPrice())
                    .divide(target.sellPrice(), PERCENTAGE_SCALE, RoundingMode.HALF_DOWN);
            if (rise.compareTo(target.percentage()) > 0
                    && priceAlertsSent.add(quote.symbol() + "|SELL|" + plain(target.sellPrice()))) {
                return Optional.of(priceTargetMessage(quote, SignalStrength.Side.SELL,
                        target.sellPrice(), rise, daily));
            }
        }
        if (target.hasBuyPrice()) {
            BigDecimal drop = target.buyPrice().subtract(price)
                    .divide(target.buyPrice(), PERCENTAGE_SCALE, RoundingMode.HALF_DOWN);
            if (drop.compareTo(target.percentage()) > 0
                    && priceAlertsSent.add(quote.symbol() + "|BUY|" + plain(target.buyPrice()))) {
                return Optional.of(priceTargetMessage(quote, SignalStrength.Side.BUY,
                        target.buyPrice(), drop.negate(), daily));
            }
        }
        return Optional.empty();
    }

    private TradeSignal.Alert priceTargetMessage(ExtendedHoursQuote quote, SignalStrength.Side side,
                                                 BigDecimal targetPrice, BigDecimal distance,
                                                 SignalStrength.Daily daily) {
        String word = side == SignalStrength.Side.BUY ? "買入" : "賣出";
        SignalStrength.Result strength = SignalStrength.score(side, 2,
                "portfolio.xlsx " + word + "價",
                new SignalStrength.Inputs(quote.lastPrice(), daily, quote.session()));
        TradeSignal signal = new TradeSignal(quote.symbol(), strength, TradeSignal.PRICE_TARGET,
                quote.session().label(), quote.lastPrice());
        return new TradeSignal.Alert(String.format("%s%n%s %s%s告警 %s%n%s價 %s｜現價 %s（%s）%n%s%n%s",
                strength.header(),
                quote.session().icon(),
                quote.session().label(),
                word,
                quote.symbol(),
                word,
                plain(targetPrice),
                plain(quote.lastPrice()),
                percent(distance),
                strength.basis(),
                timeLine(quote.lastTradeTime())), signal);
    }

    private boolean isSummaryDue(ExtendedHoursQuote sample, Instant now) {
        if (sample.session() == MarketSession.PRE) {
            return sample.sessionEnd() != null
                    && !now.isBefore(sample.sessionEnd().minus(preSummaryBeforeEnd));
        }
        return !now.isBefore(sample.sessionStart().plus(postSummaryAfterStart));
    }

    private String summary(List<ExtendedHoursQuote> quotes, ExtendedHoursQuote sample,
                           AlertContext context, Instant now) {
        List<ExtendedHoursQuote> traded = quotes.stream()
                .filter(quote -> quote.changeRatio().isPresent())
                .sorted(Comparator.comparing(
                        (ExtendedHoursQuote quote) -> quote.changeRatio().orElseThrow())
                        .reversed())
                .toList();
        List<String> noTrade = quotes.stream()
                .filter(quote -> quote.changeRatio().isEmpty())
                .map(ExtendedHoursQuote::symbol)
                .sorted()
                .toList();

        String newline = System.lineSeparator();
        StringBuilder text = new StringBuilder()
                .append(sample.session().icon()).append(' ')
                .append(sample.session().label()).append("摘要｜")
                .append(timeLine(now));
        for (ExtendedHoursQuote quote : traded) {
            BigDecimal ratio = quote.changeRatio().orElseThrow();
            text.append(newline).append(String.format("%-5s %8s  %s%s",
                    quote.symbol(),
                    percent(ratio),
                    plain(quote.lastPrice()),
                    atrMultiple(ratio, context.atrPercent().get(quote.symbol()))));
        }
        if (!noTrade.isEmpty()) {
            text.append(newline).append("尚無成交：").append(String.join(", ", noTrade));
        }
        for (String note : context.summaryNotes()) {
            text.append(newline).append(note);
        }
        return text.toString();
    }

    /** 「（1.6×ATR）」：這次漲跌是平常日波動的幾倍。 */
    private static String atrMultiple(BigDecimal ratio, BigDecimal atrPercent) {
        if (atrPercent == null || atrPercent.compareTo(BigDecimal.ZERO) <= 0) {
            return "";
        }
        BigDecimal multiple = ratio.abs().divide(atrPercent, MathContext.DECIMAL64);
        return String.format("（%.1f×ATR）", multiple);
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static String percent(BigDecimal ratio) {
        return String.format("%+.2f%%", ratio.movePointRight(2));
    }

    private static String plainPercent(BigDecimal ratio) {
        return ratio.movePointRight(2).setScale(2, RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString() + "%";
    }

    private static String timeLine(Instant time) {
        if (time == null) {
            return "";
        }
        return "美東 " + TIME.format(time.atZone(ExtendedHoursQuote.NEW_YORK))
                + "／台北 " + TIME.format(time.atZone(TAIPEI));
    }

    /**
     * 每輪判斷需要的外部資料。
     *
     * @param targets      portfolio.xlsx 的買入 / 賣出價，key 為大寫代號
     * @param atrPercent   大寫代號 → 14 日 ATR%（0.03 = 3%）
     * @param summaryNotes 附在時段摘要最後的文字，例如當日財報
     * @param mutedSymbols muted-symbols.txt 中整檔靜音的大寫代號：不發警示，仍列在摘要
     * @param daily        大寫代號 → 判斷買賣訊號強度用的均線、ATR、財報資料
     */
    public record AlertContext(
            Map<String, PriceTarget> targets,
            Map<String, BigDecimal> atrPercent,
            List<String> summaryNotes,
            Set<String> mutedSymbols,
            Map<String, SignalStrength.Daily> daily) {

        public static final AlertContext EMPTY = new AlertContext(Map.of(), Map.of(), List.of());

        public AlertContext(Map<String, PriceTarget> targets,
                            Map<String, BigDecimal> atrPercent,
                            List<String> summaryNotes) {
            this(targets, atrPercent, summaryNotes, Set.of());
        }

        public AlertContext(Map<String, PriceTarget> targets,
                            Map<String, BigDecimal> atrPercent,
                            List<String> summaryNotes,
                            Set<String> mutedSymbols) {
            this(targets, atrPercent, summaryNotes, mutedSymbols, Map.of());
        }
    }

    record Tier(BigDecimal ratio, String label) {
    }

    private record SessionKey(LocalDate date, MarketSession session) {
    }
}
