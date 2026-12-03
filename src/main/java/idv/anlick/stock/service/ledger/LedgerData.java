package idv.anlick.stock.service.ledger;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** 帳本的輸入資料，依活頁簿的列順序。空白的數字是 null。計算在 {@link LedgerCalculator}。 */
public record LedgerData(List<Transaction> transactions, List<Stock> stocks, List<Setting> settings,
                         List<DailyAsset> dailyAssets, List<MonthlyAsset> monthlyAssets) {

    static final String FEE_RATE = "手續費率";
    static final String MANUAL_RATE = "手動匯率";
    static final String CURRENT_RATE = "目前匯率";
    static final String START_MONTH = "績效起始月份";

    /** 計算只需要這些欄位；帳戶、交易所、成交匯率、備註、Order ID 只存不算。 */
    public record Transaction(LocalDate date, String type, String ticker, Double shares, Double price,
                              Double amount, Double fee, Double tax) {
    }

    public record Stock(String ticker, Double targetAllocation, Double manualPrice) {
    }

    /** @param value Double、String、LocalDate（績效起始月份）或 null */
    public record Setting(String label, Object value) {
    }

    public record DailyAsset(LocalDate date, Double totalUsd, Object note) {
    }

    public record MonthlyAsset(YearMonth month, Double totalUsd) {
    }

    static LedgerData of(Map<LedgerTable, List<List<Object>>> rows) {
        return new LedgerData(
                rows.get(LedgerTable.TRANSACTIONS).stream().map(LedgerData::transaction).toList(),
                rows.get(LedgerTable.STOCKS).stream().map(v -> new Stock((String) v.get(0),
                        (Double) v.get(4), (Double) v.get(5))).toList(),
                rows.get(LedgerTable.SETTINGS).stream()
                        .map(v -> new Setting((String) v.get(0), v.get(1))).toList(),
                rows.get(LedgerTable.DAILY_ASSETS).stream().map(v -> new DailyAsset((LocalDate) v.get(0),
                        (Double) v.get(1), v.get(3))).toList(),
                rows.get(LedgerTable.MONTHLY_ASSETS).stream()
                        .map(v -> new MonthlyAsset((YearMonth) v.get(0), (Double) v.get(1))).toList());
    }

    private static Transaction transaction(List<Object> v) {
        return new Transaction((LocalDate) v.get(0), (String) v.get(2), (String) v.get(3), (Double) v.get(5),
                (Double) v.get(6), (Double) v.get(7), (Double) v.get(8), (Double) v.get(9));
    }

    /** 標籤含有 name 的第一個設定值；沒有或空白時為 null。 */
    private Object setting(String name) {
        return settings.stream().filter(setting -> setting.label().contains(name))
                .map(Setting::value).filter(Objects::nonNull).findFirst().orElse(null);
    }

    double feeRate() {
        return setting(FEE_RATE) instanceof Double rate ? rate : 0;
    }

    /** 手動匯率，沒填才用目前匯率；都空白是 0（和活頁簿的公式相同）。 */
    double effectiveRate() {
        if (setting(MANUAL_RATE) instanceof Double manual) {
            return manual;
        }
        return setting(CURRENT_RATE) instanceof Double current ? current : 0;
    }

    /** 績效起始月份；空白時為 null。 */
    YearMonth startMonth() {
        return setting(START_MONTH) instanceof LocalDate date ? YearMonth.from(date) : null;
    }

    /** 比對用的代號：去掉頭尾空白、不分大小寫。空白時為 null。 */
    static String tickerKey(String ticker) {
        return ticker == null || ticker.isBlank() ? null : ticker.strip().toUpperCase(Locale.ROOT);
    }
}
