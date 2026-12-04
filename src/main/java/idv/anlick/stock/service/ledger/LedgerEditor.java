package idv.anlick.stock.service.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import idv.anlick.stock.model.ExtendedHoursQuote;
import idv.anlick.stock.service.ledger.LedgerCalculator.TransactionResult;
import idv.anlick.stock.service.ledger.LedgerCalculator.Type;
import idv.anlick.stock.service.ledger.LedgerTable.Field;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 帳本資料的寫入（規格 2b 第 2、3、8 節）：網頁記帳（新增、修改、刪除一列）與每日總資產自動記錄。
 * <ul>
 *   <li>一次寫入一個交易：BEGIN IMMEDIATE → 版本升級 → 比對 revision → 檢查 → 寫入 → revision 加 1（網頁記帳另外設
 *       web_edited_at）→ commit；任何一步失敗就 rollback，資料庫完全不變。每天第一次寫入前先備份（{@link LedgerBackup}）。</li>
 *   <li>只動目標資料表與 meta 的 revision、web_edited_at。寫入的資料表整個重寫，seq 重新編成 1、2、3…（列的順序不變）。</li>
 *   <li>數字一律由 {@link LedgerCalculator} 從全部資料重算，這裡只存輸入；手續費存收到的值，不自己算。</li>
 *   <li>log 每次成功寫入一行 INFO，只有資料表、動作、seq、revision；檢查失敗不記，不印金額、股數、價格、Ticker。</li>
 * </ul>
 */
@Component
public class LedgerEditor {

    private static final Logger log = LoggerFactory.getLogger(LedgerEditor.class);

    static final String CONFLICT = "資料已經被改過（可能是另一個分頁或自動記錄），請重新整理後再改";
    public static final String AUTO_NOTE = "自動記錄";
    private static final LocalTime REGULAR_OPEN = LocalTime.of(9, 30);
    private static final Set<String> TOP_KEYS = Set.of("revision", "table", "action", "seq", "row", "allowOversell");
    private static final Map<LedgerTable, Set<String>> COMPUTED = new EnumMap<>(Map.of(
            LedgerTable.TRANSACTIONS, Set.of("sharesChange", "sharesBefore", "averageBefore", "averageAfter",
                    "realized", "cashFlow", "sharesAfter", "check"),
            LedgerTable.STOCKS, Set.of("livePrice", "livePriceUpdatedAt", "effectivePrice"),
            LedgerTable.SETTINGS, Set.of(),
            LedgerTable.DAILY_ASSETS, Set.of("change", "changePercent"),
            LedgerTable.MONTHLY_ASSETS, Set.of()));
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("uuuu-MM")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern DATE_TEXT = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern MONTH_TEXT = Pattern.compile("\\d{4}-\\d{2}");
    private static final Set<Type> NEEDS_TICKER = EnumSet.of(Type.BUY, Type.SELL, Type.DIVIDEND);

    /** 交易明細的欄位位置（{@link LedgerTable#TRANSACTIONS}）。 */
    private static final int TX_DATE = 0;
    private static final int TX_TYPE = 2;
    private static final int TX_TICKER = 3;
    private static final int TX_SHARES = 5;
    private static final int TX_PRICE = 6;
    private static final int TX_AMOUNT = 7;

    public enum Action {
        ADD, UPDATE, DELETE;

        String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** 四個必要設定：計算用「標籤含有」找設定，所以其他設定的標籤不能含這些名稱。 */
    private enum Required {
        FEE_RATE(LedgerData.FEE_RATE), MANUAL_RATE(LedgerData.MANUAL_RATE), CURRENT_RATE(LedgerData.CURRENT_RATE),
        START_MONTH(LedgerData.START_MONTH);

        private final String label;

        Required(String label) {
            this.label = label;
        }

        static Required of(Object label) {
            if (label instanceof String text) {
                for (Required required : values()) {
                    if (text.contains(required.label)) {
                        return required;
                    }
                }
            }
            return null;
        }
    }

    /**
     * 解析過的請求。
     *
     * @param row 請求的 row 有放的欄（欄位位置 → 已經換成資料庫型別的值，null 是清空）
     */
    record Request(long revision, LedgerTable table, Action action, Integer seq, Map<Integer, Object> row,
                   boolean allowOversell) {

        /** 錯誤訊息的開頭：修改、刪除時寫出是哪一列。 */
        String prefix() {
            return seq == null ? "" : "seq " + seq + "：";
        }
    }

    /**
     * @param seq 新增或修改後那一列現在的 seq；刪除時是 null
     */
    public record Result(long revision, Integer seq, List<String> warnings) {
    }

    /** 每日總資產自動記錄這一輪的結果。 */
    public enum DailyOutcome {
        /** 新增了一列。 */
        RECORDED,
        /** 沒有網頁記帳旗標：Calc 仍是帳本的主檔。 */
        NO_WEB_EDITS,
        /** 這一天已經有紀錄（手動輸入的優先）。 */
        ALREADY_RECORDED,
        /** 總資產算不出來（有持股沒有現價）。 */
        NO_TOTAL,
        /** 有持股的現價不是這一天美東 09:30 之後更新的。 */
        STALE_PRICES
    }

    /** @param stale 現價太舊的持股檔數（只有 STALE_PRICES 時大於 0） */
    public record DailyRecord(DailyOutcome outcome, int stale) {
    }

    private record Daily(DailyOutcome outcome, int stale, Double totalUsd, Double totalTwd) {
    }

    private final LedgerDatabase database;
    private final LedgerBackup backup;
    private final Clock clock;

    public LedgerEditor(LedgerDatabase database, LedgerBackup backup, Clock clock) {
        this.database = database;
        this.backup = backup;
        this.clock = clock;
    }

    /** 測試用的替身可以換掉計算（規格 2b AC-4）。 */
    protected LedgerCalculator.Result calculate(LedgerData data, Map<String, Double> livePrices) {
        return LedgerCalculator.calculate(data, livePrices);
    }

    // ---- 網頁記帳 ----

    /**
     * 新增、修改或刪除一列。
     *
     * @param body 請求的 JSON 物件
     * @throws LedgerEditException     400（格式或內容不對）、409（revision 不對、超賣沒有確認、還有持股的股票移出清單）
     * @throws LedgerDatabaseException 資料庫不存在、版本不認得、不是 SQLite 檔、等鎖超過 5 秒、備份失敗
     */
    public Result edit(JsonNode body) throws LedgerEditException, LedgerDatabaseException {
        Request request = parse(body);
        backup.backupIfNeeded();
        Result result = database.write(connection -> apply(connection, request));
        log.info("Ledger edit saved: table={} action={} seq={} revision={}", request.table().apiName(),
                request.action().key(), request.action() == Action.DELETE ? request.seq() : result.seq(),
                result.revision());
        return result;
    }

    static Request parse(JsonNode body) throws LedgerEditException {
        if (body == null || !body.isObject()) {
            throw LedgerEditException.invalid("內容要是 JSON 物件");
        }
        for (Iterator<String> names = body.fieldNames(); names.hasNext(); ) {
            String name = names.next();
            if (!TOP_KEYS.contains(name)) {
                throw LedgerEditException.invalid("不認得的欄位：" + name);
            }
        }
        JsonNode revisionNode = body.get("revision");
        if (revisionNode == null || revisionNode.isNull()) {
            throw LedgerEditException.invalid("缺 revision（請重新整理後再改）");
        }
        if (!revisionNode.isIntegralNumber() || !revisionNode.canConvertToLong() || revisionNode.longValue() < 0) {
            throw LedgerEditException.invalid("revision 要是 0 以上的整數");
        }
        JsonNode tableNode = body.get("table");
        LedgerTable table = tableNode != null && tableNode.isTextual() ? LedgerTable.ofApiName(tableNode.asText()) : null;
        if (table == null) {
            throw LedgerEditException.invalid("table 只能是 " + Arrays.stream(LedgerTable.values())
                    .map(LedgerTable::apiName).collect(Collectors.joining("、")));
        }
        Action action = action(body.get("action"));
        JsonNode seqNode = body.get("seq");
        Integer seq = null;
        if (action == Action.ADD) {
            if (seqNode != null) {
                throw LedgerEditException.invalid("新增時不能有 seq");
            }
        } else {
            if (seqNode == null || !seqNode.isIntegralNumber() || !seqNode.canConvertToInt() || seqNode.intValue() < 1) {
                throw LedgerEditException.invalid((action == Action.UPDATE ? "修改" : "刪除") + "時要用 seq 指定哪一列（1 以上的整數）");
            }
            seq = seqNode.intValue();
        }
        String prefix = seq == null ? "" : "seq " + seq + "：";
        JsonNode allowNode = body.get("allowOversell");
        if (allowNode != null && !allowNode.isBoolean()) {
            throw LedgerEditException.invalid("allowOversell 要是 true 或 false");
        }
        JsonNode rowNode = body.get("row");
        Map<Integer, Object> row = new LinkedHashMap<>();
        if (action == Action.DELETE) {
            if (rowNode != null) {
                throw LedgerEditException.invalid(prefix + "刪除時不用 row");
            }
        } else {
            if (rowNode == null || !rowNode.isObject()) {
                throw LedgerEditException.invalid(prefix + "row 要是 JSON 物件");
            }
            for (Iterator<Map.Entry<String, JsonNode>> fields = rowNode.fields(); fields.hasNext(); ) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                if ("seq".equals(key)) {
                    throw LedgerEditException.invalid(prefix + "row 裡不能有 seq（用最外層的 seq 指定哪一列）");
                }
                if (COMPUTED.get(table).contains(key)) {
                    throw LedgerEditException.invalid(prefix + key + " 是算出來的欄位，不能修改");
                }
                int index = table.indexOfKey(key);
                if (index < 0) {
                    throw LedgerEditException.invalid(prefix + table.apiName() + " 沒有 " + key + " 這個欄位");
                }
                row.put(index, value(table.fields().get(index), entry.getValue(), prefix));
            }
            if (action == Action.UPDATE && row.isEmpty()) {
                throw LedgerEditException.invalid(prefix + "row 裡沒有要改的欄位");
            }
        }
        return new Request(revisionNode.longValue(), table, action, seq, row,
                allowNode != null && allowNode.booleanValue());
    }

    private static Action action(JsonNode node) throws LedgerEditException {
        if (node != null && node.isTextual()) {
            for (Action action : Action.values()) {
                if (action.key().equals(node.asText())) {
                    return action;
                }
            }
        }
        throw LedgerEditException.invalid("action 只能是 add、update、delete");
    }

    /** JSON 的值換成資料庫的型別；空字串或只有空白的字串當作 null。 */
    private static Object value(Field field, JsonNode node, String prefix) throws LedgerEditException {
        if (node == null || node.isNull()) {
            return null;
        }
        String label = prefix + field.label();
        if (node.isTextual() && node.asText().isBlank()) {
            if (field.kind() == LedgerTable.Kind.NUMBER) {
                throw LedgerEditException.invalid(label + " 要是數字或空白（null）");
            }
            return null;
        }
        return switch (field.kind()) {
            case NUMBER -> {
                if (!node.isNumber()) {
                    throw LedgerEditException.invalid(label + " 要是數字或空白（null）");
                }
                yield finite(node, label);
            }
            case TEXT -> {
                if (!node.isTextual()) {
                    throw LedgerEditException.invalid(label + " 要是文字或空白");
                }
                yield node.asText();
            }
            case ANY -> {
                if (node.isNumber()) {
                    yield finite(node, label);
                }
                if (!node.isTextual()) {
                    throw LedgerEditException.invalid(label + " 要是數字、文字或空白");
                }
                yield node.asText();
            }
            case DATE -> {
                LocalDate date = node.isTextual() ? date(node.asText()) : null;
                if (date == null) {
                    throw LedgerEditException.invalid(label + " 要是存在的日期，格式 yyyy-MM-dd");
                }
                yield date;
            }
            case MONTH -> {
                YearMonth month = node.isTextual() ? month(node.asText()) : null;
                if (month == null) {
                    throw LedgerEditException.invalid(label + " 要是月份，格式 yyyy-MM");
                }
                yield month;
            }
        };
    }

    private static double finite(JsonNode node, String label) throws LedgerEditException {
        double value = node.doubleValue();
        if (!Double.isFinite(value)) {
            throw LedgerEditException.invalid(label + " 超出範圍");
        }
        return value;
    }

    private static LocalDate date(String text) {
        if (!DATE_TEXT.matcher(text).matches()) {
            return null;
        }
        try {
            return LocalDate.parse(text, DATE);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static YearMonth month(String text) {
        if (!MONTH_TEXT.matcher(text).matches()) {
            return null;
        }
        try {
            return YearMonth.parse(text, MONTH);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** 在寫入交易裡：比對 revision → 檢查 → 決定位置 → 超賣檢查 → 整個資料表重寫 → revision 加 1、設 web_edited_at。 */
    private Result apply(Connection connection, Request request)
            throws SQLException, LedgerDatabaseException, LedgerEditException {
        LedgerDatabase.Snapshot snapshot = snapshot(connection);
        LedgerStore.Contents contents = snapshot.contents();
        long revision = contents.meta().revision();
        if (request.revision() != revision) {
            throw LedgerEditException.conflict(CONFLICT);
        }
        LedgerTable table = request.table();
        List<List<Object>> rows = new ArrayList<>();
        contents.rows().get(table).forEach(row -> rows.add(new ArrayList<>(row)));
        int index = -1;
        if (request.action() != Action.ADD) {
            index = contents.seqs().get(table).indexOf(request.seq());
            if (index < 0) {
                throw LedgerEditException.invalid(request.prefix() + "找不到這一列（可能已經被刪除或改過，請重新整理）");
            }
        }
        List<Object> before = index >= 0 ? rows.get(index) : null;
        List<Object> after = null;
        if (request.action() != Action.DELETE) {
            after = before == null ? new ArrayList<>(Collections.nCopies(table.fields().size(), null))
                    : new ArrayList<>(before);
            for (Map.Entry<Integer, Object> entry : request.row().entrySet()) {
                after.set(entry.getKey(), normalize(table, entry.getKey(), entry.getValue()));
            }
        }

        List<String> warnings = new ArrayList<>();
        switch (table) {
            case TRANSACTIONS -> checkTransaction(contents, after, request, warnings);
            case STOCKS -> checkStock(contents, rows, index, before, after, request, warnings);
            case SETTINGS -> checkSetting(rows, index, before, after, request);
            case DAILY_ASSETS -> checkUnique(rows, index, after, 0, request, "已經有這一天的紀錄");
            case MONTHLY_ASSETS -> {
                checkUnique(rows, index, after, 0, request, "已經有這個月的期末總資產");
                if (after != null && after.get(1) == null) {
                    throw LedgerEditException.invalid(request.prefix() + table.fields().get(1).label()
                            + " 不能空白（要清空某個月請刪除那一列）");
                }
            }
        }

        List<List<Object>> updated = new ArrayList<>(rows);
        if (index >= 0) {
            updated.remove(index);
        }
        Integer seq = null;
        if (after != null) {
            int position = position(table, updated, index, before, after);
            updated.add(position, after);
            seq = position + 1;
        }
        Map<LedgerTable, List<List<Object>>> changed = new EnumMap<>(contents.rows());
        changed.put(table, updated);
        if (table == LedgerTable.TRANSACTIONS) {
            checkOversold(contents.rows(), changed, before, after, request.allowOversell(), warnings);
        }

        LedgerStore.replace(connection, table, updated);
        long next = revision + 1;
        LedgerStore.setMeta(connection, LedgerStore.REVISION, Long.toString(next));
        LedgerStore.setMeta(connection, LedgerStore.WEB_EDITED_AT, clock.instant().toString());
        return new Result(next, seq, warnings);
    }

    /** 寫入交易裡讀到的內容；讀不懂（例如日期格式不對）時和讀取介面一樣回 503。 */
    private LedgerDatabase.Snapshot snapshot(Connection connection) throws SQLException, LedgerDatabaseException {
        try {
            return LedgerDatabase.snapshot(connection, LedgerStore.VERSION);
        } catch (RuntimeException e) {
            throw database.unreadable(e);
        }
    }

    /** Ticker 存成去頭尾空白、大寫；交易類型存大寫。只動請求裡有放的值。 */
    private static Object normalize(LedgerTable table, int index, Object value) {
        if (!(value instanceof String text)) {
            return value;
        }
        boolean ticker = (table == LedgerTable.TRANSACTIONS && (index == TX_TICKER || index == TX_TYPE))
                || (table == LedgerTable.STOCKS && index == 0);
        return ticker ? text.strip().toUpperCase(Locale.ROOT) : text;
    }

    /**
     * 交易明細與每日總資產依日期放：「日期 ≤ 這一列的日期」的最後一列之後，沒有就放在最前面；修改沒有改日期就留在原位。
     * 其他資料表：新增放在最後，修改留在原位。
     *
     * @param others 拿掉這一列之後的其他列
     */
    private static int position(LedgerTable table, List<List<Object>> others, int index, List<Object> before,
                                List<Object> after) {
        boolean dated = table == LedgerTable.TRANSACTIONS || table == LedgerTable.DAILY_ASSETS;
        if (before != null && (!dated || Objects.equals(before.get(0), after.get(0)))) {
            return index;
        }
        if (!dated) {
            return others.size();
        }
        LocalDate date = (LocalDate) after.get(0);
        int position = 0;
        for (int i = 0; i < others.size(); i++) {
            if (others.get(i).get(0) instanceof LocalDate other && !other.isAfter(date)) {
                position = i + 1;
            }
        }
        return position;
    }

    // ---- 各資料表的規則 ----

    private static void checkTransaction(LedgerStore.Contents contents, List<Object> row, Request request,
                                         List<String> warnings) throws LedgerEditException {
        if (row == null) {
            return;
        }
        List<Field> fields = LedgerTable.TRANSACTIONS.fields();
        String prefix = request.prefix();
        if (row.get(TX_DATE) == null) {
            throw LedgerEditException.invalid(prefix + fields.get(TX_DATE).label() + " 不能空白");
        }
        if (row.get(TX_TYPE) == null) {
            throw LedgerEditException.invalid(prefix + fields.get(TX_TYPE).label() + " 不能空白");
        }
        Type type = Type.find((String) row.get(TX_TYPE));
        if (type == null) {
            throw LedgerEditException.invalid(prefix + fields.get(TX_TYPE).label() + " 只能是 "
                    + Arrays.stream(Type.values()).map(Type::name).collect(Collectors.joining("、"))
                    + "：" + row.get(TX_TYPE));
        }
        String ticker = LedgerData.tickerKey((String) row.get(TX_TICKER));
        if (NEEDS_TICKER.contains(type) && ticker == null) {
            throw LedgerEditException.invalid(prefix + type + " 要填 " + fields.get(TX_TICKER).label());
        }
        if (type == Type.BUY || type == Type.SELL) {
            if (!(row.get(TX_SHARES) instanceof Double shares) || !(shares > 0)) {
                throw LedgerEditException.invalid(prefix + type + " 的" + fields.get(TX_SHARES).label() + " 要大於 0");
            }
            if (!(row.get(TX_PRICE) instanceof Double price)) {
                throw LedgerEditException.invalid(prefix + type + " 要填 " + fields.get(TX_PRICE).label());
            }
            if (price < 0) {
                throw LedgerEditException.invalid(prefix + fields.get(TX_PRICE).label() + " 不能是負數");
            }
        } else if (row.get(TX_AMOUNT) == null) {
            throw LedgerEditException.invalid(prefix + type + " 要填 " + fields.get(TX_AMOUNT).label());
        }
        if (NEEDS_TICKER.contains(type) && contents.rows().get(LedgerTable.STOCKS).stream()
                .noneMatch(stock -> ticker.equals(LedgerData.tickerKey((String) stock.get(0))))) {
            warnings.add(ticker + " 不在股票清單：不會出現在持股，也不計入 Dashboard 的已實現損益");
        }
    }

    /**
     * 超賣（Q25）：受影響的 Ticker 是修改前後那一列的 Ticker；任何一檔「⚠ 超賣」的列數變多，而且沒有確認，就不存。
     * 確認過（allowOversell）就照存，warnings 列出超賣的列。
     */
    private void checkOversold(Map<LedgerTable, List<List<Object>>> was, Map<LedgerTable, List<List<Object>>> now,
                               List<Object> before, List<Object> after, boolean allow, List<String> warnings)
            throws LedgerEditException {
        Set<String> tickers = new LinkedHashSet<>();
        for (List<Object> row : Arrays.asList(before, after)) {
            String ticker = row == null ? null : LedgerData.tickerKey((String) row.get(TX_TICKER));
            if (ticker != null) {
                tickers.add(ticker);
            }
        }
        if (tickers.isEmpty()) {
            return;
        }
        List<TransactionResult> previous = calculate(LedgerData.of(was), Map.of()).transactions();
        List<TransactionResult> next = calculate(LedgerData.of(now), Map.of()).transactions();
        List<List<Object>> nowRows = now.get(LedgerTable.TRANSACTIONS);
        Set<String> increased = new LinkedHashSet<>();
        for (String ticker : tickers) {
            if (oversold(next, nowRows, ticker) > oversold(previous, was.get(LedgerTable.TRANSACTIONS), ticker)) {
                increased.add(ticker);
            }
        }
        if (increased.isEmpty()) {
            return;
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < nowRows.size(); i++) {
            String ticker = LedgerData.tickerKey((String) nowRows.get(i).get(TX_TICKER));
            if (LedgerCalculator.OVERSOLD.equals(next.get(i).check()) && increased.contains(ticker)) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("seq", i + 1);
                row.put("date", String.valueOf(nowRows.get(i).get(TX_DATE)));
                row.put("ticker", ticker);
                rows.add(row);
            }
        }
        String list = rows.stream().map(row -> row.get("date") + " " + row.get("ticker"))
                .collect(Collectors.joining("、"));
        if (!allow) {
            throw LedgerEditException.oversold("這次修改會造成超賣：" + list + "；確定要存請再確認一次", rows);
        }
        warnings.add("已存，但這些列超賣（「檢查」欄是「" + LedgerCalculator.OVERSOLD + "」）：" + list);
    }

    private static long oversold(List<TransactionResult> results, List<List<Object>> rows, String ticker) {
        long count = 0;
        for (int i = 0; i < rows.size(); i++) {
            if (LedgerCalculator.OVERSOLD.equals(results.get(i).check())
                    && ticker.equals(LedgerData.tickerKey((String) rows.get(i).get(TX_TICKER)))) {
                count++;
            }
        }
        return count;
    }

    private void checkStock(LedgerStore.Contents contents, List<List<Object>> rows, int index, List<Object> before,
                            List<Object> after, Request request, List<String> warnings) throws LedgerEditException {
        List<Field> fields = LedgerTable.STOCKS.fields();
        String prefix = request.prefix();
        String key = null;
        if (after != null) {
            key = LedgerData.tickerKey((String) after.get(0));
            if (key == null) {
                throw LedgerEditException.invalid(prefix + fields.get(0).label() + " 不能空白");
            }
            for (int i = 0; i < rows.size(); i++) {
                if (i != index && key.equals(LedgerData.tickerKey((String) rows.get(i).get(0)))) {
                    throw LedgerEditException.invalid(prefix + fields.get(0).label() + " 和清單裡的 "
                            + rows.get(i).get(0) + " 重複");
                }
            }
            if (after.get(5) instanceof Double manual && manual < 0) {
                throw LedgerEditException.invalid(prefix + fields.get(5).label() + " 不能是負數");
            }
        }
        if (before == null) {
            return;
        }
        String old = LedgerData.tickerKey((String) before.get(0));
        if (after != null && Objects.equals(old, key)) {
            return;
        }
        // 刪除或改代號（Q29）：還有持股就不行；0 股可以，但已實現損益與股息不再計入 Dashboard
        double shares = calculate(LedgerData.of(contents.rows()), Map.of()).holdings().get(index).shares();
        String name = old == null ? String.valueOf(before.get(0)) : old;
        if (Math.abs(shares) >= LedgerCalculator.SHARE_EPSILON) {
            throw LedgerEditException.refused(prefix + name + " 還有持股，不能從清單刪除或改代號；先記賣出");
        }
        if (old != null && contents.rows().get(LedgerTable.TRANSACTIONS).stream()
                .anyMatch(row -> old.equals(LedgerData.tickerKey((String) row.get(TX_TICKER))))) {
            warnings.add(old + " 移出清單後，它的已實現損益與股息不再計入 Dashboard");
        }
    }

    private static void checkSetting(List<List<Object>> rows, int index, List<Object> before, List<Object> after,
                                     Request request) throws LedgerEditException {
        List<Field> fields = LedgerTable.SETTINGS.fields();
        String prefix = request.prefix();
        Required required = before == null ? null : Required.of(before.get(0));
        if (required != null) {
            if (after == null) {
                throw LedgerEditException.invalid(prefix + "「" + before.get(0) + "」是必要設定，不能刪除");
            }
            if (request.row().containsKey(0) && !strip(after.get(0)).equals(strip(before.get(0)))) {
                throw LedgerEditException.invalid(prefix + "「" + before.get(0) + "」是必要設定，不能改"
                        + fields.get(0).label());
            }
            after.set(0, before.get(0));
            after.set(1, requiredValue(required, after.get(1), prefix + "「" + before.get(0) + "」的"
                    + fields.get(1).label()));
            return;
        }
        if (after == null) {
            return;
        }
        if (after.get(0) == null) {
            throw LedgerEditException.invalid(prefix + fields.get(0).label() + " 不能空白");
        }
        String label = (String) after.get(0);
        for (Required each : Required.values()) {
            if (label.contains(each.label)) {
                throw LedgerEditException.invalid(prefix + fields.get(0).label() + " 不能含「" + each.label
                        + "」（這個名稱留給必要設定）");
            }
        }
        for (int i = 0; i < rows.size(); i++) {
            if (i != index && strip(rows.get(i).get(0)).equals(label.strip())) {
                throw LedgerEditException.invalid(prefix + fields.get(0).label() + " 和其他設定重複：" + label.strip());
            }
        }
    }

    private static Object requiredValue(Required required, Object value, String label) throws LedgerEditException {
        if (value == null) {
            return null;
        }
        switch (required) {
            case FEE_RATE -> {
                if (value instanceof Double rate && rate >= 0 && rate < 1) {
                    return value;
                }
                throw LedgerEditException.invalid(label + " 要是 0 以上、小於 1 的數字（例如 0.001），或空白");
            }
            case MANUAL_RATE, CURRENT_RATE -> {
                if (value instanceof Double rate && rate > 0) {
                    return value;
                }
                throw LedgerEditException.invalid(label + " 要是大於 0 的數字，或空白");
            }
            default -> {
                if (value instanceof LocalDate) {
                    return value;
                }
                YearMonth month = value instanceof String text ? month(text) : null;
                if (month == null) {
                    throw LedgerEditException.invalid(label + " 要是月份，格式 yyyy-MM，或空白");
                }
                return month.atDay(1);
            }
        }
    }

    /** 第 column 欄必填，而且不能和其他列相同（每日總資產的日期、期末總資產的月份）。 */
    private static void checkUnique(List<List<Object>> rows, int index, List<Object> after, int column,
                                    Request request, String duplicate) throws LedgerEditException {
        if (after == null) {
            return;
        }
        Field field = request.table().fields().get(column);
        if (after.get(column) == null) {
            throw LedgerEditException.invalid(request.prefix() + field.label() + " 不能空白");
        }
        for (int i = 0; i < rows.size(); i++) {
            if (i != index && after.get(column).equals(rows.get(i).get(column))) {
                throw LedgerEditException.invalid(request.prefix() + field.label() + " " + duplicate + "："
                        + after.get(column));
            }
        }
    }

    private static String strip(Object value) {
        return value == null ? "" : value.toString().strip();
    }

    // ---- 每日總資產自動記錄 ----

    /**
     * 每日總資產自動記錄（規格 2b 第 8 節）：有網頁記帳旗標、這一天還沒有紀錄、總資產算得出來、持有中而且沒有手動價格的
     * 股票現價都是這一天美東 09:30 之後更新的，才新增一列（日期、總資產 USD、TWD、備註「自動記錄」）。
     * 前面先備份；revision 加 1，不改 web_edited_at。不建立資料庫，不修改任何既有的列。
     *
     * @param date 美東交易日
     */
    public DailyRecord recordDailyAssets(LocalDate date) throws LedgerDatabaseException {
        Daily check = daily(database.read(), date);
        if (check.outcome() != DailyOutcome.RECORDED) {
            return new DailyRecord(check.outcome(), check.stale());
        }
        backup.backupIfNeeded();
        Daily done = database.<Daily, RuntimeException>write(connection -> {
            LedgerDatabase.Snapshot snapshot = snapshot(connection);
            Daily again = daily(snapshot, date);
            if (again.outcome() != DailyOutcome.RECORDED) {
                return again;
            }
            List<List<Object>> rows = new ArrayList<>(snapshot.contents().rows().get(LedgerTable.DAILY_ASSETS));
            List<Object> row = new ArrayList<>(Arrays.asList(date, again.totalUsd(), again.totalTwd(), AUTO_NOTE));
            rows.add(position(LedgerTable.DAILY_ASSETS, rows, -1, null, row), row);
            LedgerStore.replace(connection, LedgerTable.DAILY_ASSETS, rows);
            LedgerStore.setMeta(connection, LedgerStore.REVISION,
                    Long.toString(snapshot.contents().meta().revision() + 1));
            return again;
        });
        return new DailyRecord(done.outcome(), done.stale());
    }

    private Daily daily(LedgerDatabase.Snapshot snapshot, LocalDate date) {
        LedgerStore.Contents contents = snapshot.contents();
        if (!contents.meta().webEdited()) {
            return new Daily(DailyOutcome.NO_WEB_EDITS, 0, null, null);
        }
        if (contents.rows().get(LedgerTable.DAILY_ASSETS).stream().anyMatch(row -> date.equals(row.get(0)))) {
            return new Daily(DailyOutcome.ALREADY_RECORDED, 0, null, null);
        }
        LedgerData data = LedgerData.of(contents.rows());
        LedgerCalculator.Result result = calculate(data, snapshot.live());
        if (result.dashboard().totalUsd() == null) {
            return new Daily(DailyOutcome.NO_TOTAL, 0, null, null);
        }
        Instant open = date.atTime(REGULAR_OPEN).atZone(ExtendedHoursQuote.NEW_YORK).toInstant();
        Map<String, LedgerDatabase.PriceRow> prices = snapshot.priceRows();
        int stale = 0;
        for (int i = 0; i < data.stocks().size(); i++) {
            LedgerData.Stock stock = data.stocks().get(i);
            if (result.holdings().get(i).shares() == 0 || stock.manualPrice() != null) {
                continue;
            }
            LedgerDatabase.PriceRow price = prices.get(LedgerData.tickerKey(stock.ticker()));
            Instant updated = price == null ? null : instant(price.updatedAt());
            if (updated == null || updated.isBefore(open)) {
                stale++;
            }
        }
        if (stale > 0) {
            return new Daily(DailyOutcome.STALE_PRICES, stale, null, null);
        }
        return new Daily(DailyOutcome.RECORDED, 0, result.dashboard().totalUsd(), result.dashboard().totalTwd());
    }

    private static Instant instant(String text) {
        try {
            return text == null ? null : Instant.parse(text.strip());
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
