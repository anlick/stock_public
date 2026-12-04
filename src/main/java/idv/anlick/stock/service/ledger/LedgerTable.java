package idv.anlick.stock.service.ledger;

import java.util.List;

/**
 * SQLite 帳本的資料表與欄位，同時是活頁簿輸入欄的表頭對照與網頁 JSON 的鍵。只有輸入資料，沒有任何算出來的欄位。
 * 每一列的值依 {@link #fields()} 的順序放在 List 裡，空白是 null。
 */
enum LedgerTable {

    TRANSACTIONS("transactions", "transactions", List.of(
            new Field("日期", "trade_date", Kind.DATE, "date"),
            new Field("帳戶", "account", Kind.ANY, "account"),
            new Field("類型", "type", Kind.TEXT, "type"),
            new Field("Ticker", "ticker", Kind.TEXT, "ticker"),
            new Field("Exchange", "exchange", Kind.ANY, "exchange"),
            new Field("股數", "shares", Kind.NUMBER, "shares"),
            new Field("成交價 (USD)", "price", Kind.NUMBER, "price"),
            new Field("其他金額/股息 (USD)", "amount", Kind.NUMBER, "amount"),
            new Field("手續費 (USD)", "fee", Kind.NUMBER, "fee"),
            new Field("稅額 (USD)", "tax", Kind.NUMBER, "tax"),
            new Field("成交匯率 TWD/USD", "fx_rate", Kind.NUMBER, "fxRate"),
            new Field("備註", "note", Kind.ANY, "note"),
            new Field("Order ID", "order_id", Kind.ANY, "orderId"))),

    STOCKS("stocks", "stocks", List.of(
            new Field("Ticker", "ticker", Kind.TEXT, "ticker"),
            new Field("Exchange", "exchange", Kind.ANY, "exchange"),
            new Field("名稱/分類", "name", Kind.ANY, "name"),
            new Field("策略", "strategy", Kind.ANY, "strategy"),
            new Field("目標配置", "target_allocation", Kind.NUMBER, "targetAllocation"),
            new Field("手動價格", "manual_price", Kind.NUMBER, "manualPrice"),
            new Field("備註", "note", Kind.ANY, "note"))),

    SETTINGS("settings", "settings", List.of(
            new Field("設定項目", "label", Kind.TEXT, "label"),
            new Field("值", "value", Kind.ANY, "value"))),

    DAILY_ASSETS("daily_assets", "dailyAssets", List.of(
            new Field("日期", "asset_date", Kind.DATE, "date"),
            new Field("收盤總資產 (USD)", "total_usd", Kind.NUMBER, "totalUsd"),
            new Field("收盤總資產 (TWD)", "total_twd", Kind.NUMBER, "totalTwd"),
            new Field("備註", "note", Kind.ANY, "note"))),

    MONTHLY_ASSETS("monthly_assets", "monthlyAssets", List.of(
            new Field("月份", "month", Kind.MONTH, "month"),
            new Field("期末總資產 (USD)", "total_usd", Kind.NUMBER, "totalUsd")));

    /** 欄位型別。ANY 保留原本的型別（數字或文字），所以資料庫欄位不能有型別親和性，否則 00123 會變成 123。 */
    enum Kind {
        DATE("TEXT"), MONTH("TEXT"), TEXT("TEXT"), NUMBER("REAL"), ANY("");

        private final String affinity;

        Kind(String affinity) {
            this.affinity = affinity;
        }

        String affinity() {
            return affinity;
        }
    }

    /**
     * @param header 活頁簿的表頭
     * @param column 資料庫欄名
     * @param key    網頁 JSON（{@code GET /api/ledger} 與寫入介面）的鍵
     */
    record Field(String header, String column, Kind kind, String key) {

        /** 給人看的欄位名稱，例如「日期（date）」。 */
        String label() {
            return header + "（" + key + "）";
        }
    }

    private final String tableName;
    private final String apiName;
    private final List<Field> fields;

    LedgerTable(String tableName, String apiName, List<Field> fields) {
        this.tableName = tableName;
        this.apiName = apiName;
        this.fields = fields;
    }

    String tableName() {
        return tableName;
    }

    /** 網頁 JSON 用的名稱（寫入介面的 table）。 */
    String apiName() {
        return apiName;
    }

    List<Field> fields() {
        return fields;
    }

    List<String> headers() {
        return fields.stream().map(Field::header).toList();
    }

    List<String> keys() {
        return fields.stream().map(Field::key).toList();
    }

    int indexOf(String header) {
        return headers().indexOf(header);
    }

    /** 網頁 JSON 的鍵在第幾欄；不認得是 -1。 */
    int indexOfKey(String key) {
        return keys().indexOf(key);
    }

    static LedgerTable ofApiName(String name) {
        for (LedgerTable table : values()) {
            if (table.apiName.equals(name)) {
                return table;
            }
        }
        return null;
    }
}
