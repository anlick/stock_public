package idv.anlick.stock.model;

/**
 * 美股交易時段。PRE / POST 即盤前、盤後。
 */
public enum MarketSession {
    PRE("盤前", "🌅"),
    REGULAR("盤中", "📈"),
    POST("盤後", "🌙"),
    CLOSED("休市", "💤");

    private final String label;
    private final String icon;

    MarketSession(String label, String icon) {
        this.label = label;
        this.icon = icon;
    }

    public String label() {
        return label;
    }

    public String icon() {
        return icon;
    }

    public boolean isExtendedHours() {
        return this == PRE || this == POST;
    }
}
