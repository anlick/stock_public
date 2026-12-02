package idv.anlick.stock.service.backtest;

import idv.anlick.stock.service.PaperAccount.SignalInfo;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 回測交易明細的一列（買進、加碼、賣出、期末持有）。
 *
 * @param group       「第一組」「第二組」
 * @param signal      買進列：觸發的訊號；賣出、期末持有列：這個部位首次買進時的訊號
 * @param method      成交方式：隔日開盤、突破（日 K 近似）、回檔（日 K 近似）、停利線、停損線、開盤、期末收盤
 * @param approx      這個成交價是近似值
 * @param pnl         賣出列：已扣手續費的已實現損益；期末持有列：市值 − 部位成本
 * @param returnRate  損益 ÷ 部位成本
 * @param grossPnl    未扣手續費的損益：賣出（或期末市值）− 這個部位的 Σ 買進金額；摘要的帳平檢查用，不寫進明細
 */
public record TradeRow(String period, LocalDate date, String group, String symbol, String action, long shares,
                       BigDecimal price, BigDecimal amount, BigDecimal fee, BigDecimal cash, BigDecimal averageCost,
                       SignalInfo signal, String method, boolean approx, String exitReason, BigDecimal pnl,
                       BigDecimal returnRate, Integer holdingDays, BigDecimal grossPnl) {

    public static final String BUY = "買進";
    public static final String ADD = "加碼";
    public static final String SELL = "賣出";
    public static final String END_HOLDING = "期末持有";

    public static final String NEXT_OPEN = "隔日開盤";
    public static final String TAKE_PROFIT_LINE = "停利線";
    public static final String STOP_LINE = "停損線";
    public static final String OPEN = "開盤";
    public static final String END_CLOSE = "期末收盤";

    public boolean isBuy() {
        return BUY.equals(action) || ADD.equals(action);
    }

    public boolean isSell() {
        return SELL.equals(action);
    }

    public boolean isEndHolding() {
        return END_HOLDING.equals(action);
    }
}
