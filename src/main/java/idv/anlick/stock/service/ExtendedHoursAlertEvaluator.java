package idv.anlick.stock.service;

import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.MarketSession;
import idv.anlick.stock.model.PriceTarget;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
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
 *   <li>分級漲跌警示：相對最近收盤價的漲跌幅第一次越過某一級門檻（例如 3% / 5% / 8%）時通知一次，
 *       同一時段內同方向只在升到更高一級時才再通知。</li>
 *   <li>時段摘要：盤前結束前 N 分鐘、盤後開始 M 分鐘後，各發一則所有標的的漲跌排行。</li>
 *   <li>買入 / 賣出價：沿用 portfolio.xlsx 的設定，盤前盤後價格觸及時通知。</li>
 * </ol>
 * 狀態只保存在記憶體，換到新的時段（或新的一天）就重置。
 */
@Component
public class ExtendedHoursAlertEvaluator {

    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final int PERCENTAGE_SCALE = 4;

    private final List<BigDecimal> thresholds;
    private final Duration preSummaryBeforeEnd;
    private final Duration postSummaryAfterStart;

    private SessionKey currentKey;
    private final Map<String, Integer> upTierBySymbol = new HashMap<>();
    private final Map<String, Integer> downTierBySymbol = new HashMap<>();
    private final Set<String> priceAlertsSent = new HashSet<>();
    private boolean summarySent;

    public ExtendedHoursAlertEvaluator(
            @Value("${stock.extended-alert.thresholds:0.03,0.05,0.08}")
            List<BigDecimal> thresholds,
            @Value("${stock.extended-alert.pre-summary-minutes-before-end:10}")
            long preSummaryMinutesBeforeEnd,
            @Value("${stock.extended-alert.post-summary-minutes-after-start:30}")
            long postSummaryMinutesAfterStart) {
        this.thresholds = thresholds.stream()
                .filter(Objects::nonNull)
                .map(BigDecimal::abs)
                .filter(value -> value.compareTo(BigDecimal.ZERO) > 0)
                .distinct()
                .sorted()
                .toList();
        this.preSummaryBeforeEnd = Duration.ofMinutes(preSummaryMinutesBeforeEnd);
        this.postSummaryAfterStart = Duration.ofMinutes(postSummaryMinutesAfterStart);
    }

    /**
     * 依本輪抓到的報價產生要送出的訊息；非盤前 / 盤後的報價會被忽略。
     */
    public List<String> evaluate(List<ExtendedHoursQuote> quotes, Instant now) {
        return evaluate(quotes, Map.of(), now);
    }

    /**
     * @param targets portfolio.xlsx 的買入 / 賣出價，key 為大寫代號
     */
    public synchronized List<String> evaluate(
            List<ExtendedHoursQuote> quotes, Map<String, PriceTarget> targets, Instant now) {
        List<ExtendedHoursQuote> extended = quotes.stream()
                .filter(quote -> quote.session().isExtendedHours())
                .filter(quote -> quote.sessionStart() != null)
                .toList();
        if (extended.isEmpty()) {
            return List.of();
        }

        ExtendedHoursQuote sample = extended.get(0);
        resetIfNewSession(new SessionKey(sample.sessionDate(), sample.session()));

        List<String> messages = new ArrayList<>();
        for (ExtendedHoursQuote quote : extended) {
            tierAlert(quote).ifPresent(messages::add);
            PriceTarget target = targets.get(quote.symbol().toUpperCase(Locale.ROOT));
            if (target != null) {
                priceTargetAlert(quote, target).ifPresent(messages::add);
            }
        }
        if (!summarySent && isSummaryDue(sample, now)) {
            summarySent = true;
            messages.add(summary(extended, sample, now));
        }
        return messages;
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

    /**
     * 與盤中 {@code Scheduler} 相同的判斷：
     * 現價高於賣出價超過 percentage → 賣出告警；現價低於買入價超過 percentage → 買入告警。
     * 盤前盤後成交稀疏，同一時段、同一個價位只通知一次；在 xlsx 改了價位就會重新監控。
     */
    private Optional<String> priceTargetAlert(ExtendedHoursQuote quote, PriceTarget target) {
        BigDecimal price = quote.lastPrice();
        if (price == null || price.compareTo(BigDecimal.ZERO) <= 0 || target.percentage() == null) {
            return Optional.empty();
        }

        if (target.hasSellPrice()) {
            BigDecimal rise = price.subtract(target.sellPrice())
                    .divide(target.sellPrice(), PERCENTAGE_SCALE, RoundingMode.HALF_DOWN);
            if (rise.compareTo(target.percentage()) > 0
                    && priceAlertsSent.add(quote.symbol() + "|SELL|" + plain(target.sellPrice()))) {
                return Optional.of(priceTargetMessage(quote, "賣出", target.sellPrice(), rise));
            }
        }
        if (target.hasBuyPrice()) {
            BigDecimal drop = target.buyPrice().subtract(price)
                    .divide(target.buyPrice(), PERCENTAGE_SCALE, RoundingMode.HALF_DOWN);
            if (drop.compareTo(target.percentage()) > 0
                    && priceAlertsSent.add(quote.symbol() + "|BUY|" + plain(target.buyPrice()))) {
                return Optional.of(priceTargetMessage(
                        quote, "買入", target.buyPrice(), drop.negate()));
            }
        }
        return Optional.empty();
    }

    private String priceTargetMessage(
            ExtendedHoursQuote quote, String side, BigDecimal targetPrice, BigDecimal distance) {
        return String.format("%s %s%s告警 %s%n%s價 %s｜現價 %s（%s）%n%s",
                quote.session().icon(),
                quote.session().label(),
                side,
                quote.symbol(),
                side,
                plain(targetPrice),
                plain(quote.lastPrice()),
                percent(distance),
                timeLine(quote.lastTradeTime()));
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private Optional<String> tierAlert(ExtendedHoursQuote quote) {
        Optional<BigDecimal> change = quote.changeRatio();
        if (change.isEmpty() || thresholds.isEmpty()) {
            return Optional.empty();
        }
        BigDecimal ratio = change.get();
        int tier = tierOf(ratio.abs());
        if (tier < 0) {
            return Optional.empty();
        }

        Map<String, Integer> tiers = ratio.signum() > 0 ? upTierBySymbol : downTierBySymbol;
        int alreadyAlerted = tiers.getOrDefault(quote.symbol(), -1);
        if (tier <= alreadyAlerted) {
            return Optional.empty();
        }
        tiers.put(quote.symbol(), tier);

        String direction = ratio.signum() > 0 ? "上漲" : "下跌";
        String message = String.format("%s %s%s %s %s（越過 %s 門檻）%n現價 %s｜基準收盤 %s%n%s",
                quote.session().icon(),
                quote.session().label(),
                direction,
                quote.symbol(),
                percent(ratio),
                plainPercent(thresholds.get(tier)),
                quote.lastPrice().stripTrailingZeros().toPlainString(),
                quote.referencePrice().stripTrailingZeros().toPlainString(),
                timeLine(quote.lastTradeTime()));
        return Optional.of(message);
    }

    private int tierOf(BigDecimal absRatio) {
        int tier = -1;
        for (int i = 0; i < thresholds.size(); i++) {
            if (absRatio.compareTo(thresholds.get(i)) >= 0) {
                tier = i;
            }
        }
        return tier;
    }

    private boolean isSummaryDue(ExtendedHoursQuote sample, Instant now) {
        if (sample.session() == MarketSession.PRE) {
            return sample.sessionEnd() != null
                    && !now.isBefore(sample.sessionEnd().minus(preSummaryBeforeEnd));
        }
        return !now.isBefore(sample.sessionStart().plus(postSummaryAfterStart));
    }

    private String summary(List<ExtendedHoursQuote> quotes, ExtendedHoursQuote sample, Instant now) {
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

        StringBuilder text = new StringBuilder()
                .append(sample.session().icon()).append(' ')
                .append(sample.session().label()).append("摘要｜")
                .append(timeLine(now));
        for (ExtendedHoursQuote quote : traded) {
            text.append(System.lineSeparator())
                    .append(String.format("%-5s %8s  %s",
                            quote.symbol(),
                            percent(quote.changeRatio().orElseThrow()),
                            quote.lastPrice().stripTrailingZeros().toPlainString()));
        }
        if (!noTrade.isEmpty()) {
            text.append(System.lineSeparator())
                    .append("尚無成交：").append(String.join(", ", noTrade));
        }
        return text.toString();
    }

    private static String percent(BigDecimal ratio) {
        return String.format("%+.2f%%", ratio.movePointRight(2));
    }

    private static String plainPercent(BigDecimal ratio) {
        return ratio.movePointRight(2).stripTrailingZeros().toPlainString() + "%";
    }

    private static String timeLine(Instant time) {
        if (time == null) {
            return "";
        }
        return "美東 " + TIME.format(time.atZone(ExtendedHoursQuote.NEW_YORK))
                + "／台北 " + TIME.format(time.atZone(TAIPEI));
    }

    private record SessionKey(LocalDate date, MarketSession session) {
    }
}
