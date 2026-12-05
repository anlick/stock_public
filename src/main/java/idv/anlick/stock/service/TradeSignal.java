package idv.anlick.stock.service;

import java.math.BigDecimal;

/**
 * 一則已送出的買進 / 賣出訊號，供訊號紀錄（Excel）使用。
 *
 * @param source  訊號來源，例如「收盤訊號」「持股賣點」「觀察買點」「觀察股賣點」「portfolio.xlsx 價位」「便宜區」
 * @param session 「盤前」「盤中」「盤後」「收盤」
 * @param price   觸發訊號時的價格
 * @param cause   成因分類（目前只有便宜區有，例如「疑似個股消息」）；其他來源為 null
 */
public record TradeSignal(String symbol, SignalStrength.Result strength, String source,
                          String session, BigDecimal price, String cause) {

    public TradeSignal(String symbol, SignalStrength.Result strength, String source,
                       String session, BigDecimal price) {
        this(symbol, strength, source, session, price, null);
    }

    public static final String CLOSE = "收盤訊號";
    public static final String HOLDING = "持股賣點";
    public static final String CANDIDATE = "觀察買點";
    /** 股票清單中未持有的標的跌破 20 日低點（👀）。 */
    public static final String CANDIDATE_SELL = "觀察股賣點";
    public static final String PRICE_TARGET = "portfolio.xlsx 價位";
    public static final String CHEAP_ZONE = "便宜區";

    /** 一則要送出的訊息，以及它代表的買賣訊號（不是買賣訊號時為 null）。 */
    public record Alert(String message, TradeSignal signal) {
    }
}
