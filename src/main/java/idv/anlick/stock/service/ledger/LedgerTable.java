package idv.anlick.stock.service.ledger;

import java.util.List;

/**
 * SQLite 帳本的資料表與欄位，同時是活頁簿輸入欄的表頭對照。只有輸入資料，沒有任何算出來的欄位。
 * 每一列的值依 {@link #fields()} 的順序放在 List 裡，空白是 null。
 */
enum LedgerTable {

    TRANSACTIONS("transactions", List.of(
            new Field("日期", "trade_date", Kind.DATE),
            new Field("帳戶", "account", Kind.ANY),
            new Field("類型", "type", Kind.TEXT),
            new Field("Ticker", "ticker", Kind.TEXT),
            new Field("Exchange", "exchange", Kind.ANY),
            new Field("股數", "shares", Kind.NUMBER),
            new Field("成交價 (USD)", "price", Kind.NUMBER),
            new Field("其他金額/股息 (USD)", "amount", Kind.NUMBER),
            new Field("手續費 (USD)", "fee", Kind.NUMBER),
            new Field("稅額 (USD)", "tax", Kind.NUMBER),
            new Field("成交匯率 TWD/USD", "fx_rate", Kind.NUMBER),
            new Field("備註", "note", Kind.ANY),
            new Field("Order ID", "order_id", Kind.ANY))),

    STOCKS("stocks", List.of(
            new Field("Ticker", "ticker", Kind.TEXT),
            new Field("Exchange", "exchange", Kind.ANY),
            new Field("名稱/分類", "name", Kind.ANY),
            new Field("策略", "strategy", Kind.ANY),
            new Field("目標配置", "target_allocation", Kind.NUMBER),
            new Field("手動價格", "manual_price", Kind.NUMBER),
            new Field("備註", "note", Kind.ANY))),

    SETTINGS("settings", List.of(
            new Field("設定項目", "label", Kind.TEXT),
            new Field("值", "value", Kind.ANY))),

    DAILY_ASSETS("daily_assets", List.of(
            new Field("日期", "asset_date", Kind.DATE),
            new Field("收盤總資產 (USD)", "total_usd", Kind.NUMBER),
            new Field("收盤總資產 (TWD)", "total_twd", Kind.NUMBER),
            new Field("備註", "note", Kind.ANY))),

    MONTHLY_ASSETS("monthly_assets", List.of(
            new Field("月份", "month", Kind.MONTH),
            new Field("期末總資產 (USD)", "total_usd", Kind.NUMBER)));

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
     */
    record Field(String header, String column, Kind kind) {
    }

    private final String tableName;
    private final List<Field> fields;

    LedgerTable(String tableName, List<Field> fields) {
        this.tableName = tableName;
        this.fields = fields;
    }

    String tableName() {
        return tableName;
    }

    List<Field> fields() {
        return fields;
    }

    List<String> headers() {
        return fields.stream().map(Field::header).toList();
    }

    int indexOf(String header) {
        return headers().indexOf(header);
    }
}
