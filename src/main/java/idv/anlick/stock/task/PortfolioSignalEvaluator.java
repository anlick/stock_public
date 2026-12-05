package idv.anlick.stock.task;

import idv.anlick.stock.model.EarningsEvent;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.model.VolatilityStats;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.SignalStrength.Side;
import idv.anlick.stock.service.TradeSignal;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 帳本持股與股票清單的賣點 / 買點規則（全部以 ATR 與日線為基準，參數可在 application.yml 調整）。
 *
 * <p>持股（持有股數 &gt; 0）的賣點提醒：
 * <ul>
 *   <li>停損：現價 ≤ 平均成本 − stop-atr × ATR</li>
 *   <li>停利：現價 ≥ 平均成本 + take-profit-atr × ATR</li>
 *   <li>趨勢轉弱：現價跌破前 20 日最低價</li>
 *   <li>財報將至：holding-earnings-days 天內有財報</li>
 * </ul>
 *
 * <p>觀察標的（Settings 清單中目前未持有）的買點提醒：
 * <ul>
 *   <li>回檔：20 日均線 &gt; 50 日均線（上升趨勢），現價仍在 50 日均線之上，且回到 20 日均線 + pullback-atr × ATR 以內</li>
 *   <li>突破：現價高於前 20 日最高價</li>
 * </ul>
 * 觀察標的的賣點（candidate-break-low，預設開）：現價跌破前 20 日最低價，和持股同一條規則。
 * 停損、停利要用平均成本，未持有算不出來，所以只有這一條。訊息第一行最後加「👀 未持有」、標題前加 👀，
 * 一眼就能和持股的賣點分開；同一檔和持股的跌破共用「今天已通知」。
 * 每則買賣點訊息開頭標示「買進 / 賣出訊號」與強度（{@link SignalStrength}）；停損固定為強。
 * 財報將至只是提醒，不標示買賣。
 * 每個規則每檔每天最多通知一次；換日（紐約時間）重置。muted-symbols.txt 可靜音單一股票或單一規則。
 * 這些只是依固定規則篩出的價位，是否買賣由使用者自行判斷。
 */
@Component
class PortfolioSignalEvaluator {

    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MM/dd");
    /** 觀察股賣點的標誌：加在第一行（強度）最後，手機通知只看得到第一行時也分得出不是持股。 */
    static final String CANDIDATE_SELL_MARK = "｜👀 未持有";

    private final BigDecimal stopAtr;
    private final BigDecimal takeProfitAtr;
    private final BigDecimal pullbackAtr;
    private final int holdingEarningsDays;
    private final int buyEarningsWarningDays;
    private final boolean candidateBreakLow;

    private LocalDate stateDate;
    private final Set<String> sent = new HashSet<>();

    /** 觀察股跌破 20 日低點照預設開啟。 */
    PortfolioSignalEvaluator(BigDecimal stopAtr, BigDecimal takeProfitAtr, BigDecimal pullbackAtr,
                             int holdingEarningsDays, int buyEarningsWarningDays) {
        this(stopAtr, takeProfitAtr, pullbackAtr, holdingEarningsDays, buyEarningsWarningDays, true);
    }

    @Autowired
    PortfolioSignalEvaluator(
            @Value("${stock.portfolio-signal.stop-atr:2}") BigDecimal stopAtr,
            @Value("${stock.portfolio-signal.take-profit-atr:1.5}") BigDecimal takeProfitAtr,
            @Value("${stock.portfolio-signal.pullback-atr:0.25}") BigDecimal pullbackAtr,
            @Value("${stock.portfolio-signal.holding-earnings-days:3}") int holdingEarningsDays,
            @Value("${stock.portfolio-signal.buy-earnings-warning-days:7}") int buyEarningsWarningDays,
            @Value("${stock.portfolio-signal.candidate-break-low:true}") boolean candidateBreakLow) {
        this.stopAtr = stopAtr;
        this.takeProfitAtr = takeProfitAtr;
        this.pullbackAtr = pullbackAtr;
        this.holdingEarningsDays = holdingEarningsDays;
        this.buyEarningsWarningDays = buyEarningsWarningDays;
        this.candidateBreakLow = candidateBreakLow;
    }

    /** 持股的賣點提醒（只取訊息文字）。 */
    List<String> evaluateHolding(PortfolioSheetReader.Holding holding, ExtendedHoursQuote quote,
                                 VolatilityStats stats, BigDecimal ma20, BigDecimal ma50,
                                 Optional<EarningsEvent> nextEarnings, LocalDate today,
                                 MuteList.Rules mutes) {
        return messages(holdingAlerts(holding, quote, stats, ma20, ma50, nextEarnings, today, mutes));
    }

    /** 觀察標的（未持有）的買點與跌破 20 日低點提醒（只取訊息文字）。 */
    List<String> evaluateCandidate(String symbol, ExtendedHoursQuote quote, VolatilityStats stats,
                                   BigDecimal ma20, BigDecimal ma50, Optional<EarningsEvent> nextEarnings,
                                   LocalDate today, MuteList.Rules mutes) {
        return messages(candidateAlerts(symbol, quote, stats, ma20, ma50, nextEarnings, today, mutes));
    }

    private static List<String> messages(List<TradeSignal.Alert> alerts) {
        return alerts.stream().map(TradeSignal.Alert::message).toList();
    }

    /** 持股的賣點提醒；停損、停利、跌破帶有買賣訊號，財報提醒沒有。 */
    synchronized List<TradeSignal.Alert> holdingAlerts(PortfolioSheetReader.Holding holding,
                                                       ExtendedHoursQuote quote,
                                                       VolatilityStats stats,
                                                       BigDecimal ma20,
                                                       BigDecimal ma50,
                                                       Optional<EarningsEvent> nextEarnings,
                                                       LocalDate today,
                                                       MuteList.Rules mutes) {
        resetIfNewDay(today);
        List<TradeSignal.Alert> messages = new ArrayList<>();
        BigDecimal price = quote.lastPrice();
        BigDecimal cost = holding.averageCost();
        if (price == null || price.signum() <= 0) {
            return messages;
        }
        String symbol = holding.symbol();
        String session = quote.session().label();
        BigDecimal atr = stats == null ? null : stats.atr();
        boolean hasCost = cost.signum() > 0;
        SignalStrength.Inputs inputs = inputs(quote, stats, ma20, ma50, nextEarnings, today);

        if (hasCost && atr != null) {
            BigDecimal stopLine = cost.subtract(atr.multiply(stopAtr));
            BigDecimal profitLine = cost.add(atr.multiply(takeProfitAtr));
            if (price.compareTo(stopLine) <= 0 && shouldNotify(mutes, symbol, MuteList.STOP)) {
                messages.add(signal(SignalStrength.fixed(Side.SELL, 3, "停損線"), String.format(
                        "持股停損提醒 %s（%s）%n%s%n停損線 %s（均價 − %s×ATR，ATR %s）",
                        symbol, session, positionLine(holding, price), money(stopLine),
                        plain(stopAtr), money(atr)), quote, symbol, TradeSignal.HOLDING));
            } else if (price.compareTo(profitLine) >= 0 && shouldNotify(mutes, symbol, MuteList.TAKE_PROFIT)) {
                messages.add(signal(SignalStrength.score(Side.SELL, 1, "停利線", inputs), String.format(
                        "持股停利提醒 %s（%s）%n%s%n停利線 %s（均價 + %s×ATR，ATR %s）",
                        symbol, session, positionLine(holding, price), money(profitLine),
                        plain(takeProfitAtr), money(atr)), quote, symbol, TradeSignal.HOLDING));
            }
        }

        if (stats != null && stats.rangeLow() != null
                && price.compareTo(stats.rangeLow()) < 0 && shouldNotify(mutes, symbol, MuteList.BREAK_LOW)) {
            messages.add(signal(SignalStrength.score(Side.SELL, 2, "跌破 20 日低點", inputs), String.format(
                    "持股跌破 20 日低點 %s（%s）%n現價 %s｜20 日低 %s%s",
                    symbol, session, money(price), money(stats.rangeLow()),
                    hasCost ? "｜均價 " + money(cost) + "（" + percent(ratio(price, cost)) + "）" : ""),
                    quote, symbol, TradeSignal.HOLDING));
        }

        nextEarnings.ifPresent(event -> {
            long days = ChronoUnit.DAYS.between(today, event.date());
            if (days >= 0 && days <= holdingEarningsDays && shouldNotify(mutes, symbol, MuteList.EARNINGS)) {
                messages.add(new TradeSignal.Alert(String.format("📅 持股財報將至 %s：%s（%s）%s｜%s%n%s",
                        symbol, day(event.date()), weekday(event.date()), event.hourLabel(),
                        countdown(days),
                        hasCost ? positionLine(holding, price) : "現價 " + money(price)), null));
            }
        });
        return messages;
    }

    /** 觀察標的（未持有）的買點提醒，以及跌破 20 日低點（👀，candidate-break-low 開啟時）。 */
    synchronized List<TradeSignal.Alert> candidateAlerts(String symbol,
                                                         ExtendedHoursQuote quote,
                                                         VolatilityStats stats,
                                                         BigDecimal ma20,
                                                         BigDecimal ma50,
                                                         Optional<EarningsEvent> nextEarnings,
                                                         LocalDate today,
                                                         MuteList.Rules mutes) {
        resetIfNewDay(today);
        List<TradeSignal.Alert> messages = new ArrayList<>();
        BigDecimal price = quote.lastPrice();
        if (price == null || price.signum() <= 0 || stats == null) {
            return messages;
        }
        candidateBuy(symbol, quote, stats, ma20, ma50, nextEarnings, today, mutes).ifPresent(messages::add);
        if (candidateBreakLow) {
            candidateBreakLow(symbol, quote, stats, ma20, ma50, nextEarnings, today, mutes).ifPresent(messages::add);
        }
        return messages;
    }

    /**
     * 觀察股跌破 20 日低點：和持股的跌破同一條規則與強度，來源記成「觀察股賣點」。
     * 沒有 ATR 時照樣提醒，只是不列 ATR。
     */
    private Optional<TradeSignal.Alert> candidateBreakLow(String symbol, ExtendedHoursQuote quote,
                                                          VolatilityStats stats, BigDecimal ma20, BigDecimal ma50,
                                                          Optional<EarningsEvent> nextEarnings, LocalDate today,
                                                          MuteList.Rules mutes) {
        BigDecimal price = quote.lastPrice();
        BigDecimal low = stats.rangeLow();
        if (low == null || low.signum() <= 0 || price.compareTo(low) >= 0
                || !shouldNotify(mutes, symbol, MuteList.BREAK_LOW)) {
            return Optional.empty();
        }
        StringBuilder text = new StringBuilder(String.format("👀 觀察股跌破 20 日低點 %s（%s）%n現價 %s｜20 日低 %s（%s）",
                symbol, quote.session().label(), money(price), money(low), percent(ratio(price, low))));
        if (stats.atr() != null && stats.atrPercent() != null) {
            text.append(String.format("｜ATR %s（%s）", money(stats.atr()), plainPercent(stats.atrPercent())));
        }
        earningsWarning(nextEarnings, today).ifPresent(line -> text.append(System.lineSeparator()).append(line));
        return Optional.of(signal(SignalStrength.score(Side.SELL, 2, "跌破 20 日低點",
                        inputs(quote, stats, ma20, ma50, nextEarnings, today)), CANDIDATE_SELL_MARK, text.toString(),
                quote, symbol, TradeSignal.CANDIDATE_SELL));
    }

    /** 「⚠️ 6 天後財報：12/06（日）盤前」：buy-earnings-warning-days 天內有財報時。 */
    private Optional<String> earningsWarning(Optional<EarningsEvent> nextEarnings, LocalDate today) {
        return nextEarnings.flatMap(event -> {
            long days = ChronoUnit.DAYS.between(today, event.date());
            return days >= 0 && days <= buyEarningsWarningDays
                    ? Optional.of(String.format("⚠️ %s財報：%s（%s）%s",
                    countdown(days), day(event.date()), weekday(event.date()), event.hourLabel()))
                    : Optional.empty();
        });
    }

    /** 觀察買點：突破 20 日高點，或上升趨勢回檔至 20 日均線；要有 ATR。 */
    private Optional<TradeSignal.Alert> candidateBuy(String symbol, ExtendedHoursQuote quote, VolatilityStats stats,
                                                     BigDecimal ma20, BigDecimal ma50,
                                                     Optional<EarningsEvent> nextEarnings, LocalDate today,
                                                     MuteList.Rules mutes) {
        BigDecimal price = quote.lastPrice();
        if (stats.atr() == null) {
            return Optional.empty();
        }
        BigDecimal atr = stats.atr();
        String session = quote.session().label();

        String reason = null;
        String levels = null;
        String rule = null;
        if (stats.rangeHigh() != null && price.compareTo(stats.rangeHigh()) > 0) {
            rule = MuteList.BREAKOUT;
            reason = "突破 20 日高點";
            levels = "20 日高 " + money(stats.rangeHigh());
        } else if (ma20 != null && ma50 != null
                && ma20.compareTo(ma50) > 0
                && price.compareTo(ma50) > 0
                && price.compareTo(ma20.add(atr.multiply(pullbackAtr))) <= 0) {
            rule = MuteList.PULLBACK;
            reason = "上升趨勢回檔至 20 日均線";
            levels = "MA20 " + money(ma20) + "｜MA50 " + money(ma50);
        }
        if (rule == null || !shouldNotify(mutes, symbol, rule)) {
            return Optional.empty();
        }

        BigDecimal referenceStop = price.subtract(atr.multiply(stopAtr));
        SignalStrength.Result strength = SignalStrength.score(Side.BUY, 2, reason,
                inputs(quote, stats, ma20, ma50, nextEarnings, today));
        StringBuilder text = new StringBuilder(String.format(
                "觀察買點 %s（%s）｜%s%n現價 %s｜%s%n參考停損 %s（現價 − %s×ATR）｜ATR %s（%s）",
                symbol, session, reason, money(price), levels, money(referenceStop),
                plain(stopAtr), money(atr), plainPercent(stats.atrPercent())));
        earningsWarning(nextEarnings, today).ifPresent(line -> text.append(System.lineSeparator()).append(line));
        return Optional.of(signal(strength, text.toString(), quote, symbol, TradeSignal.CANDIDATE));
    }

    private static SignalStrength.Inputs inputs(ExtendedHoursQuote quote, VolatilityStats stats,
                                                BigDecimal ma20, BigDecimal ma50,
                                                Optional<EarningsEvent> nextEarnings, LocalDate today) {
        Long earningsInDays = nextEarnings
                .map(event -> ChronoUnit.DAYS.between(today, event.date()))
                .orElse(null);
        return new SignalStrength.Inputs(quote.lastPrice(),
                new SignalStrength.Daily(stats == null ? null : stats.atr(), ma20, ma50, earningsInDays),
                quote.session());
    }

    /** 第一行標示買進 / 賣出與強度，接著是內容、強度依據與成交時間。 */
    private static TradeSignal.Alert signal(SignalStrength.Result strength, String body,
                                            ExtendedHoursQuote quote, String symbol, String source) {
        return signal(strength, "", body, quote, symbol, source);
    }

    /** mark：接在第一行（「🔴 賣出訊號｜強度 …」）後面的標誌；第一行仍以買賣訊號開頭，照樣響鈴。 */
    private static TradeSignal.Alert signal(SignalStrength.Result strength, String mark, String body,
                                            ExtendedHoursQuote quote, String symbol, String source) {
        String newline = System.lineSeparator();
        String time = timeLine(quote);
        String message = strength.header() + mark + newline + body + newline + strength.basis()
                + (time.isEmpty() ? "" : newline + time);
        return new TradeSignal.Alert(message, new TradeSignal(symbol, strength, source,
                quote.session().label(), quote.lastPrice()));
    }

    private void resetIfNewDay(LocalDate today) {
        if (!today.equals(stateDate)) {
            stateDate = today;
            sent.clear();
        }
    }

    /**
     * 先看是否被 muted-symbols.txt 靜音（不記錄為已通知，所以當天解除靜音後仍會通知），
     * 再看今天是否已通知過。
     */
    private boolean shouldNotify(MuteList.Rules mutes, String symbol, String rule) {
        if (mutes.mutes(symbol, rule)) {
            return false;
        }
        return sent.add(symbol + "|" + rule);
    }

    private static String positionLine(PortfolioSheetReader.Holding holding, BigDecimal price) {
        BigDecimal cost = holding.averageCost();
        BigDecimal unrealized = price.subtract(cost).multiply(holding.shares());
        return String.format("現價 %s｜均價 %s（%s）%n持有 %s 股｜未實現 %s",
                money(price), money(cost), percent(ratio(price, cost)),
                holding.shares().stripTrailingZeros().toPlainString(),
                signedMoney(unrealized));
    }

    private static BigDecimal ratio(BigDecimal price, BigDecimal cost) {
        return price.subtract(cost).divide(cost, 6, RoundingMode.HALF_UP);
    }

    private static String timeLine(ExtendedHoursQuote quote) {
        if (quote.lastTradeTime() == null) {
            return "";
        }
        return "美東 " + TIME.format(quote.lastTradeTime().atZone(ExtendedHoursQuote.NEW_YORK))
                + "／台北 " + TIME.format(quote.lastTradeTime().atZone(TAIPEI));
    }

    private static String countdown(long days) {
        if (days == 0) {
            return "今天";
        }
        return days == 1 ? "明天" : days + " 天後";
    }

    private static String day(LocalDate date) {
        return DATE.format(date);
    }

    private static String weekday(LocalDate date) {
        return "一二三四五六日".substring(date.getDayOfWeek().getValue() - 1, date.getDayOfWeek().getValue());
    }

    private static String money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String signedMoney(BigDecimal value) {
        return (value.signum() >= 0 ? "+" : "") + value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String percent(BigDecimal ratio) {
        return String.format("%+.2f%%", ratio.movePointRight(2));
    }

    private static String plainPercent(BigDecimal ratio) {
        return ratio.movePointRight(2).setScale(2, RoundingMode.HALF_UP).toPlainString() + "%";
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
