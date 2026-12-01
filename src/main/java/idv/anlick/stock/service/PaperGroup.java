package idv.anlick.stock.service;

/** 模擬交易的兩組帳戶：各自有現金、持倉與交易紀錄，只差在停利停損的設定。 */
public enum PaperGroup {
    FIRST("第一組"),
    SECOND("第二組");

    private final String label;

    PaperGroup(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /** 「第一組」→ FIRST；不認得時為 null。 */
    public static PaperGroup ofLabel(String label) {
        for (PaperGroup group : values()) {
            if (group.label.equals(label == null ? null : label.strip())) {
                return group;
            }
        }
        return null;
    }
}
