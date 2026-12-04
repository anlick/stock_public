package idv.anlick.stock.service.ledger;


import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FormulaError;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTCell;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTCellFormula;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellFormulaType;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellType;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 公式計算器：把網頁離線檢視的計算器（reports/portfolio-now.html 第 2、3 節）照同樣的規則移植成 Java，
 * 給匯出 xlsx 重算存檔結果用（規格階段 3 第 3 節）。不依賴 Spring。
 * <p>
 * 和網頁不同的地方：
 * <ul>
 *   <li>算不了的格子（不支援的函數或語法、名稱、外部參照、結構化參照、結果是陣列、循環參照）記下位址與原因，
 *       由呼叫端決定不匯出；不能像網頁一樣沿用存檔結果。</li>
 *   <li>共用公式在讀檔時就展開成每一格自己的公式文字。</li>
 *   <li>SUM、MIN、MAX、AVERAGE 的單格參照和範圍一樣只算數字（Calc 的算法；網頁會把參照到的文字轉成數字）。</li>
 *   <li>結果不是有限的數字（溢位）時是 #NUM!（Calc 的算法；網頁留著 NaN 或無限大）。</li>
 *   <li>VLOOKUP 的欄號小於 1 是 #VALUE!，有小數時捨去（Calc 的算法）。</li>
 *   <li>文字轉數字只認十進位（網頁的 JavaScript 也認 0x10 這種寫法，Calc 不認）。</li>
 *   <li>日期序號依活頁簿的 1900／1904 日期系統；TODAY() 是注入的 Clock 在台北時區的日期。</li>
 *   <li>記下每一格是否直接或間接用到 TODAY()。</li>
 * </ul>
 * 列號、欄號都從 1 開始（和 A1 寫法相同）。值是 null（空白）、Double、String、Boolean、{@link XlError} 或陣列。
 */
final class LedgerFormulaEngine {

    /** 錯誤值，例如 #N/A。 */
    record XlError(String code) {
    }

    static final XlError VALUE = new XlError("#VALUE!");
    static final XlError DIV0 = new XlError("#DIV/0!");
    static final XlError NA = new XlError("#N/A");
    static final XlError REF = new XlError("#REF!");
    static final XlError NUM = new XlError("#NUM!");

    /** 算不了的一格：位址（工作表!儲存格）與原因。 */
    record Problem(String address, String reason) {
    }

    /** 底稿自我核對（規格 4.2）：比對的格數與不一致的位址。 */
    record SelfCheck(int compared, List<String> mismatched) {
    }

    static final String CYCLE = "循環參照";
    private static final double SERIAL_1900 = 25569;
    private static final double SERIAL_1904 = 24107;
    private static final long DAY_MS = 86_400_000L;
    /** 重算用的執行緒堆疊：交易逐列的公式一層引用一層，3,000 筆交易的引用鏈很深。 */
    private static final long STACK_BYTES = 1L << 29;
    /** 一個範圍最多幾格（防止整欄這種超大範圍拖垮記憶體）。 */
    private static final long MAX_RANGE_CELLS = 5_000_000L;
    private static final double DATE_TOLERANCE = 1e-6;

    private final boolean date1904;
    private final double epochSerial;
    private final Clock clock;
    private final Map<String, Sheet> sheets = new LinkedHashMap<>();
    private final Map<String, Sheet> sheetsByKey = new HashMap<>();
    private final Map<String, Node> parsed = new HashMap<>();
    private final Map<RangeKey, CachedRange> ranges = new HashMap<>();
    private final Map<String, Problem> problems = new LinkedHashMap<>();
    private boolean todayHit;

    LedgerFormulaEngine(boolean date1904, Clock clock) {
        this.date1904 = date1904;
        this.epochSerial = date1904 ? SERIAL_1904 : SERIAL_1900;
        this.clock = clock;
    }

    // ---- 建立 ----

    /** 讀 POI 活頁簿的每一格：值、公式文字、是否陣列公式、存檔結果。共用公式展開成一般公式。 */
    static LedgerFormulaEngine read(XSSFWorkbook workbook, Clock clock) {
        LedgerFormulaEngine engine = new LedgerFormulaEngine(workbook.isDate1904(), clock);
        for (int s = 0; s < workbook.getNumberOfSheets(); s++) {
            XSSFSheet sheet = workbook.getSheetAt(s);
            String name = sheet.getSheetName();
            engine.sheet(name);
            Map<String, int[]> sharedAt = new HashMap<>();
            Map<String, String> sharedText = new HashMap<>();
            for (Row row : sheet) {
                for (org.apache.poi.ss.usermodel.Cell cell : row) {
                    CTCell ct = ((XSSFCell) cell).getCTCell();
                    int r = cell.getRowIndex() + 1;
                    int c = cell.getColumnIndex() + 1;
                    if (ct.isSetF()) {
                        engine.readFormula(name, r, c, ct, sharedAt, sharedText);
                    } else {
                        Object value = value(cell);
                        if (value != null) {
                            engine.value(name, r, c, value);
                        }
                    }
                }
            }
        }
        return engine;
    }

    private void readFormula(String sheet, int r, int c, CTCell ct, Map<String, int[]> sharedAt,
                             Map<String, String> sharedText) {
        CTCellFormula f = ct.getF();
        String text = f.getStringValue() == null ? "" : f.getStringValue();
        STCellFormulaType.Enum type = f.isSetT() ? f.getT() : STCellFormulaType.NORMAL;
        Object saved = saved(ct);
        boolean hasSaved = hasSaved(ct);
        String unsupported = null;
        if (type == STCellFormulaType.SHARED) {
            String si = String.valueOf(f.getSi());
            if (!text.isBlank()) {
                sharedAt.put(si, new int[]{r, c});
                sharedText.put(si, text);
            } else if (sharedText.containsKey(si)) {
                int[] at = sharedAt.get(si);
                text = LedgerFormulaText.shift(sharedText.get(si), r - at[0], c - at[1]);
            } else {
                unsupported = "共用公式找不到第一格";
            }
        } else if (type == STCellFormulaType.DATA_TABLE) {
            unsupported = "不支援的語法：運算列表";
        } else if (type == STCellFormulaType.ARRAY && f.isSetRef() && f.getRef().contains(":")
                && !single(f.getRef())) {
            unsupported = "不支援多格的陣列公式";
        }
        formula(sheet, r, c, text, type == STCellFormulaType.ARRAY, saved, hasSaved);
        if (unsupported != null) {
            Cell cell = find(sheet, r, c);
            cell.preset = unsupported;
        }
    }

    private static boolean single(String ref) {
        String[] parts = ref.split(":");
        return parts.length == 2 && parts[0].equalsIgnoreCase(parts[1]);
    }

    /** 值格的值。 */
    private static Object value(org.apache.poi.ss.usermodel.Cell cell) {
        return switch (cell.getCellType()) {
            case NUMERIC -> cell.getNumericCellValue();
            case STRING -> cell.getStringCellValue();
            case BOOLEAN -> cell.getBooleanCellValue();
            case ERROR -> new XlError(errorCode(((XSSFCell) cell).getCTCell()));
            default -> null;
        };
    }

    private static String errorCode(CTCell ct) {
        String raw = ct.getV();
        return raw == null || raw.isEmpty() ? "#VALUE!" : raw;
    }

    /** 公式格的存檔結果（同網頁：空的 &lt;v&gt; 只有文字型別才算空字串）。 */
    private static Object saved(CTCell ct) {
        if (!ct.isSetV()) {
            return null;
        }
        String raw = ct.getV();
        STCellType.Enum type = ct.isSetT() ? ct.getT() : STCellType.N;
        if (type == STCellType.STR || type == STCellType.INLINE_STR) {
            return raw;
        }
        if (type == STCellType.B) {
            return "1".equals(raw.strip()) || "true".equalsIgnoreCase(raw.strip());
        }
        if (type == STCellType.E) {
            return new XlError(raw);
        }
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return Double.valueOf(raw);
        } catch (NumberFormatException e) {
            return raw;
        }
    }

    /** 和 {@link SavedCell} 相同：沒有 &lt;v&gt;，或不是文字型別卻是空的 &lt;v&gt;，就是沒有存檔結果。 */
    private static boolean hasSaved(CTCell ct) {
        if (!ct.isSetV()) {
            return false;
        }
        STCellType.Enum type = ct.isSetT() ? ct.getT() : STCellType.N;
        return !ct.getV().isEmpty() || type == STCellType.STR || type == STCellType.INLINE_STR;
    }

    void sheet(String name) {
        sheets.computeIfAbsent(name, key -> {
            Sheet sheet = new Sheet(name);
            sheetsByKey.put(name.toLowerCase(Locale.ROOT), sheet);
            return sheet;
        });
    }

    /** 值格；value 是 Double、String、Boolean、XlError，null 表示空白。 */
    void value(String sheet, int row, int col, Object value) {
        sheet(sheet);
        Cell cell = new Cell();
        cell.value = value;
        sheets.get(sheet).put(row, col, cell);
    }

    /**
     * 公式格。
     *
     * @param formula  不含開頭的 =
     * @param saved    存檔結果（自我核對用）
     * @param hasSaved 有沒有存檔結果
     */
    void formula(String sheet, int row, int col, String formula, boolean array, Object saved, boolean hasSaved) {
        sheet(sheet);
        Cell cell = new Cell();
        cell.formula = formula;
        cell.array = array;
        cell.saved = saved;
        cell.hasSaved = hasSaved;
        sheets.get(sheet).put(row, col, cell);
    }

    /**
     * 輸入格裡的公式（規格 4.3）：其他格引用這一格時一律用 value（資料庫的值）；
     * 這一格自己的公式仍會算，結果用 {@link #formulaResult} 取得。
     */
    void override(String sheet, int row, int col, Object value) {
        Cell cell = find(sheet, row, col);
        if (cell == null) {
            value(sheet, row, col, value);
            return;
        }
        cell.overridden = true;
        cell.override = value;
    }

    // ---- 計算 ----

    /** 重算全部公式（依工作表順序、由上而下）。在堆疊夠大的執行緒裡算。 */
    void recalc() {
        largeStack(() -> {
            for (Sheet sheet : sheets.values()) {
                sheet.forEach((r, c, cell) -> {
                    if (cell.formula != null) {
                        cellValue(sheet, r, c);
                        if (cell.overridden) {
                            ownResult(sheet, r, c, cell);
                        }
                    }
                });
            }
            return null;
        });
    }

    /** 一格的值（公式格會先算；被 {@link #override} 的格子是資料庫的值）。 */
    Object get(String sheet, int row, int col) {
        Sheet s = sheetsByKey.get(sheet.toLowerCase(Locale.ROOT));
        if (s == null) {
            return null;
        }
        return largeStack(() -> cellValue(s, row, col));
    }

    /** 被 {@link #override} 的輸入格，自己的公式算出來的結果。 */
    Object formulaResult(String sheet, int row, int col) {
        Sheet s = sheetsByKey.get(sheet.toLowerCase(Locale.ROOT));
        Cell cell = s == null ? null : s.get(row, col);
        if (cell == null || cell.formula == null) {
            return null;
        }
        return largeStack(() -> ownResult(s, row, col, cell));
    }

    /** 這一格是否直接或間接用到 TODAY()（要先算過）。 */
    boolean usesToday(String sheet, int row, int col) {
        Cell cell = find(sheet, row, col);
        return cell != null && (cell.today || cell.formula != null && mentionsToday(cell.formula));
    }

    boolean isFormula(String sheet, int row, int col) {
        Cell cell = find(sheet, row, col);
        return cell != null && cell.formula != null;
    }

    /** 算不了的格子（依發現的順序）。 */
    List<Problem> problems() {
        return List.copyOf(problems.values());
    }

    /**
     * 重算之後逐格和存檔結果比對（規格 4.2）。不比：沒有存檔結果、直接或間接用到 TODAY()、算不了的格子。
     * 數字差的絕對值 ≤ max(1e-6, |存檔值| × 1e-9)；文字完全相同；錯誤值代碼相同；空白（含空字串）對空白。
     */
    SelfCheck selfCheck() {
        recalc();
        List<String> mismatched = new ArrayList<>();
        int[] compared = {0};
        for (Sheet sheet : sheets.values()) {
            sheet.forEach((r, c, cell) -> {
                String address = address(sheet.name, r, c);
                if (cell.formula == null || !cell.hasSaved || cell.today || mentionsToday(cell.formula)
                        || problems.containsKey(address)) {
                    return;
                }
                compared[0]++;
                if (!same(cell.value, cell.saved)) {
                    mismatched.add(address);
                }
            });
        }
        return new SelfCheck(compared[0], mismatched);
    }

    static boolean same(Object computed, Object saved) {
        if (computed instanceof XlError a) {
            return saved instanceof XlError b && a.code().equalsIgnoreCase(b.code());
        }
        if (computed instanceof Double a && saved instanceof Double b) {
            return Math.abs(a - b) <= Math.max(1e-6, Math.abs(b) * 1e-9);
        }
        if (blank(computed) && blank(saved)) {
            return true;
        }
        return Objects.equals(computed, saved);
    }

    private static boolean blank(Object value) {
        return value == null || "".equals(value);
    }

    private static boolean mentionsToday(String formula) {
        String upper = formula.toUpperCase(Locale.ROOT);
        return upper.contains("TODAY(") || upper.contains("NOW(");
    }

    /** 公式格的工作表與位置，依工作表順序、由上而下。 */
    void forEachFormula(FormulaVisitor visitor) {
        for (Sheet sheet : sheets.values()) {
            sheet.forEach((r, c, cell) -> {
                if (cell.formula != null) {
                    visitor.visit(sheet.name, r, c, cell.overridden ? cell.override : cell.value);
                }
            });
        }
    }

    interface FormulaVisitor {
        void visit(String sheet, int row, int col, Object value);
    }

    private Cell find(String sheet, int row, int col) {
        Sheet s = sheetsByKey.get(sheet.toLowerCase(Locale.ROOT));
        return s == null ? null : s.get(row, col);
    }

    static String address(String sheet, int row, int col) {
        return sheet + "!" + CellReference.convertNumToColString(col - 1) + row;
    }

    private Object cellValue(Sheet sheet, int r, int c) {
        Cell cell = sheet.get(r, c);
        if (cell == null) {
            return null;
        }
        if (cell.overridden) {
            return cell.override;
        }
        if (cell.formula == null) {
            return cell.value;
        }
        if (cell.state != 2) {
            compute(sheet, r, c, cell);
        } else if (cell.today) {
            todayHit = true;
        }
        return cell.value;
    }

    private void compute(Sheet sheet, int r, int c, Cell cell) {
        if (cell.state == 1) {
            throw new Unsupported(CYCLE);
        }
        cell.state = 1;
        boolean outer = todayHit;
        todayHit = false;
        try {
            cell.value = evaluateCell(sheet, r, c, cell);
        } finally {
            cell.today = todayHit;
            todayHit = outer || cell.today;
            cell.state = 2;
        }
    }

    /** 公式本身的結果；算不了時記下問題，值是存檔結果。 */
    private Object evaluateCell(Sheet sheet, int r, int c, Cell cell) {
        try {
            if (cell.preset != null) {
                throw new Unsupported(cell.preset);
            }
            Object v = eval(parse(cell.formula), sheet);
            if (v instanceof Arr arr) {
                if (!cell.array) {
                    throw new Unsupported("結果是陣列");
                }
                v = arr.d[0];
            } else if (v == null) {
                v = 0.0;
            }
            if (v instanceof Double d && !Double.isFinite(d)) {
                return NUM;
            }
            return v;
        } catch (Thrown e) {
            return e.error;
        } catch (Unsupported e) {
            problems.putIfAbsent(address(sheet.name, r, c), new Problem(address(sheet.name, r, c), e.getMessage()));
            return cell.saved;
        }
    }

    private Object ownResult(Sheet sheet, int r, int c, Cell cell) {
        if (cell.ownState == 0) {
            cell.ownState = 1;
            cell.own = evaluateCell(sheet, r, c, cell);
        }
        return cell.own;
    }

    private static <T> T largeStack(java.util.concurrent.Callable<T> task) {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(null, () -> {
            try {
                result.set(task.call());
            } catch (Throwable e) {
                failure.set(e);
            }
        }, "ledger-formula", STACK_BYTES);
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("formula calculation interrupted", e);
        }
        Throwable e = failure.get();
        if (e instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (e instanceof Error error) {
            throw error;
        }
        if (e != null) {
            throw new IllegalStateException(e.getClass().getName());
        }
        return result.get();
    }

    // ---- 語法 ----

    private static final Pattern TOKEN = Pattern.compile("\\s*(?:(\"(?:[^\"]|\"\")*\")"
            + "|(#(?:N/A|DIV/0!|VALUE!|REF!|NAME\\?|NUM!|NULL!))"
            + "|((?:'(?:[^']|'')+'|[A-Za-z0-9_.\\x{80}-\\x{10FFFF}]+)!)"
            + "|([A-Za-z_][A-Za-z0-9_.]*)(?=\\()"
            + "|(\\$?[A-Za-z]{1,3}\\$?\\d+)(?![A-Za-z0-9_(])"
            + "|(TRUE|FALSE)\\b"
            + "|(\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?|\\.\\d+)"
            + "|(<=|>=|<>|[-+*/^&=<>%(),;{}:]))", Pattern.CASE_INSENSITIVE);
    private static final Pattern NAME = Pattern.compile("\\s*([A-Za-z_\\\\\\x{80}-\\x{10FFFF}][A-Za-z0-9_.\\x{80}-\\x{10FFFF}]*)");
    private static final Pattern REF_PARTS = Pattern.compile("(\\$?)([A-Za-z]+)(\\$?)(\\d+)");
    private static final Map<String, Integer> PREC = Map.ofEntries(Map.entry("=", 1), Map.entry("<>", 1),
            Map.entry("<", 1), Map.entry(">", 1), Map.entry("<=", 1), Map.entry(">=", 1), Map.entry("&", 2),
            Map.entry("+", 3), Map.entry("-", 3), Map.entry("*", 4), Map.entry("/", 4), Map.entry("^", 5));

    private enum T { STR, ERR, SHEET, FN, REF, BOOL, NUM, OP }

    private record Token(T t, Object v) {
    }

    private static List<Token> tokenize(String src) {
        List<Token> out = new ArrayList<>();
        Matcher m = TOKEN.matcher(src);
        int at = 0;
        while (at < src.length()) {
            if (src.substring(at).isBlank()) {
                break;
            }
            m.region(at, src.length());
            if (!m.lookingAt()) {
                throw new Unsupported(unknown(src, at));
            }
            if (m.group(1) != null) {
                String s = m.group(1);
                out.add(new Token(T.STR, s.substring(1, s.length() - 1).replace("\"\"", "\"")));
            } else if (m.group(2) != null) {
                out.add(new Token(T.ERR, m.group(2).toUpperCase(Locale.ROOT)));
            } else if (m.group(3) != null) {
                String s = m.group(3);
                s = s.substring(0, s.length() - 1);
                if (s.startsWith("'") && s.endsWith("'")) {
                    s = s.substring(1, s.length() - 1);
                }
                s = s.replace("''", "'");
                if (s.startsWith("[") || s.contains("]")) {
                    throw new Unsupported("不支援外部活頁簿參照：" + s);
                }
                out.add(new Token(T.SHEET, s));
            } else if (m.group(4) != null) {
                String name = m.group(4).toUpperCase(Locale.ROOT);
                out.add(new Token(T.FN, name.startsWith("_XLFN.") ? name.substring(6) : name));
            } else if (m.group(5) != null) {
                out.add(new Token(T.REF, m.group(5)));
            } else if (m.group(6) != null) {
                out.add(new Token(T.BOOL, m.group(6).equalsIgnoreCase("TRUE")));
            } else if (m.group(7) != null) {
                out.add(new Token(T.NUM, Double.valueOf(m.group(7))));
            } else {
                out.add(new Token(T.OP, m.group(8)));
            }
            at = m.end();
        }
        return out;
    }

    /** 看不懂的地方：寫出是名稱、外部參照或結構化參照，其他寫出開頭的文字。 */
    private static String unknown(String src, int at) {
        String rest = src.substring(at).strip();
        if (rest.startsWith("[")) {
            return "不支援外部活頁簿參照或結構化參照：" + clip(rest);
        }
        Matcher name = NAME.matcher(rest);
        if (name.lookingAt()) {
            String word = name.group(1);
            int end = name.end();
            if (end < rest.length() && rest.charAt(end) == '[') {
                return "不支援結構化參照：" + clip(rest);
            }
            return "不支援名稱：" + word;
        }
        return "看不懂的公式：" + clip(rest);
    }

    private static String clip(String text) {
        return text.length() > 20 ? text.substring(0, 20) : text;
    }

    private Node parse(String src) {
        Node ast = parsed.get(src);
        if (ast != null) {
            return ast;
        }
        ast = new Parser(tokenize(src)).parse();
        parsed.put(src, ast);
        return ast;
    }

    private abstract static class Node {
    }

    private static final class Lit extends Node {
        final Object v;

        Lit(Object v) {
            this.v = v;
        }
    }

    private static final class Ref extends Node {
        final String sheet;
        final int r;
        final int c;
        final boolean ar;
        final boolean ac;

        Ref(String sheet, int r, int c, boolean ar, boolean ac) {
            this.sheet = sheet;
            this.r = r;
            this.c = c;
            this.ar = ar;
            this.ac = ac;
        }
    }

    private static final class Range extends Node {
        final Ref a;
        final Ref b;

        Range(Ref a, Ref b) {
            this.a = a;
            this.b = b;
        }
    }

    private static final class Neg extends Node {
        final Node e;

        Neg(Node e) {
            this.e = e;
        }
    }

    private static final class Bin extends Node {
        final Op op;
        final Node l;
        final Node r;

        Bin(String op, Node l, Node r) {
            this.op = op(op);
            this.l = l;
            this.r = r;
        }
    }

    private static final class Fn extends Node {
        final String name;
        final Node[] args;

        Fn(String name, Node[] args) {
            this.name = name;
            this.args = args;
        }
    }

    private static final class Parser {
        private final List<Token> tk;
        private int i;

        Parser(List<Token> tk) {
            this.tk = tk;
        }

        Node parse() {
            Node ast = expr(1);
            if (i < tk.size()) {
                throw new Unsupported("公式後面有多餘的內容");
            }
            return ast;
        }

        private boolean is(String v) {
            return i < tk.size() && tk.get(i).t() == T.OP && tk.get(i).v().equals(v);
        }

        private void eat(String v) {
            if (!is(v)) {
                throw new Unsupported("公式缺少 " + v);
            }
            i++;
        }

        private Ref ref(String sheet) {
            Token t = i < tk.size() ? tk.get(i++) : null;
            if (t == null || t.t() != T.REF) {
                throw new Unsupported("不支援的儲存格範圍");
            }
            Matcher m = REF_PARTS.matcher((String) t.v());
            if (!m.matches()) {
                throw new Unsupported("不支援的儲存格範圍");
            }
            int col = CellReference.convertColStringToIndex(m.group(2).toUpperCase(Locale.ROOT)) + 1;
            int row = Integer.parseInt(m.group(4));
            return new Ref(sheet, row, col, !m.group(3).isEmpty(), !m.group(1).isEmpty());
        }

        private Node primary() {
            if (i >= tk.size()) {
                throw new Unsupported("公式不完整");
            }
            Token t = tk.get(i);
            switch (t.t()) {
                case NUM, STR, BOOL -> {
                    i++;
                    return new Lit(t.v());
                }
                case ERR -> {
                    i++;
                    return new Lit(new XlError((String) t.v()));
                }
                case SHEET, REF -> {
                    String sheet = null;
                    if (t.t() == T.SHEET) {
                        i++;
                        sheet = (String) t.v();
                    }
                    Ref a = ref(sheet);
                    if (!is(":")) {
                        return a;
                    }
                    i++;
                    return new Range(a, ref(a.sheet));
                }
                case FN -> {
                    i++;
                    eat("(");
                    List<Node> args = new ArrayList<>();
                    if (!is(")")) {
                        for (; ; ) {
                            args.add(is(",") || is(")") ? new Lit(null) : expr(1));
                            if (!is(",")) {
                                break;
                            }
                            i++;
                        }
                    }
                    eat(")");
                    return new Fn((String) t.v(), args.toArray(new Node[0]));
                }
                default -> {
                    // 運算子
                }
            }
            if (is("(")) {
                i++;
                Node e = expr(1);
                eat(")");
                return e;
            }
            if (is("{")) {
                i++;
                List<Object> d = new ArrayList<>();
                int rows = 1;
                for (; ; ) {
                    boolean neg = is("-");
                    if (neg) {
                        i++;
                    }
                    Token x = i < tk.size() ? tk.get(i++) : null;
                    if (x == null || x.t() == T.OP) {
                        throw new Unsupported("不支援的陣列常數");
                    }
                    Object v = x.t() == T.ERR ? new XlError((String) x.v()) : x.v();
                    if (neg) {
                        if (!(v instanceof Double number)) {
                            throw new Unsupported("不支援的陣列常數");
                        }
                        v = -number;
                    }
                    d.add(v);
                    if (is(";")) {
                        rows++;
                    } else if (!is(",")) {
                        break;
                    }
                    i++;
                }
                eat("}");
                if (d.size() % rows != 0) {
                    throw new Unsupported("不支援的陣列常數");
                }
                return new Lit(new Arr(rows, d.size() / rows, d.toArray()));
            }
            throw new Unsupported("不支援的語法 " + t.v());
        }

        private Node unary() {
            if (is("-")) {
                i++;
                return new Neg(unary());
            }
            if (is("+")) {
                i++;
                return unary();
            }
            Node e = primary();
            while (is("%")) {
                i++;
                e = new Bin("/", e, new Lit(100.0));
            }
            return e;
        }

        private Node expr(int min) {
            Node l = unary();
            while (i < tk.size() && tk.get(i).t() == T.OP && PREC.getOrDefault((String) tk.get(i).v(), 0) >= min
                    && PREC.containsKey((String) tk.get(i).v())) {
                String op = (String) tk.get(i++).v();
                l = new Bin(op, l, expr(PREC.get(op) + 1));
            }
            return l;
        }
    }

    // ---- 求值 ----

    private Object eval(Node n, Sheet ctx) {
        if (n instanceof Lit lit) {
            if (lit.v instanceof XlError error) {
                throw new Thrown(error);
            }
            return lit.v;
        }
        if (n instanceof Ref ref) {
            Object v = cellValue(sheetOf(ref, ctx), ref.r, ref.c);
            if (v instanceof XlError error) {
                throw new Thrown(error);
            }
            return v;
        }
        if (n instanceof Range range) {
            return range(range, ctx);
        }
        if (n instanceof Neg neg) {
            return broadcast((a, b) -> -num(a), eval(neg.e, ctx), null);
        }
        if (n instanceof Bin bin) {
            return broadcast(bin.op, evalSoft(bin.l, ctx), evalSoft(bin.r, ctx));
        }
        return call((Fn) n, ctx);
    }

    private Object evalSoft(Node n, Sheet ctx) {
        try {
            return eval(n, ctx);
        } catch (Thrown e) {
            return e.error;
        }
    }

    private Sheet sheetOf(Ref ref, Sheet ctx) {
        if (ref.sheet == null) {
            return ctx;
        }
        Sheet sheet = sheetsByKey.get(ref.sheet.toLowerCase(Locale.ROOT));
        if (sheet == null) {
            throw new Thrown(REF);
        }
        return sheet;
    }

    private Arr range(Range n, Sheet ctx) {
        Sheet s = sheetOf(n.a, ctx);
        int r1 = Math.min(n.a.r, n.b.r);
        int r2 = Math.max(n.a.r, n.b.r);
        int c1 = Math.min(n.a.c, n.b.c);
        int c2 = Math.max(n.a.c, n.b.c);
        if ((long) (r2 - r1 + 1) * (c2 - c1 + 1) > MAX_RANGE_CELLS) {
            throw new Unsupported("範圍太大");
        }
        // 兩個角都是絕對列號的範圍（例如 $D$6:$D$505）通常被很多格引用，算好之後快取
        boolean cache = n.a.ar && n.b.ar;
        RangeKey key = cache ? new RangeKey(s, r1, c1, r2, c2) : null;
        if (cache) {
            CachedRange hit = ranges.get(key);
            if (hit != null) {
                if (hit.today) {
                    todayHit = true;
                }
                return hit.arr;
            }
        }
        boolean outer = todayHit;
        todayHit = false;
        Object[] d = new Object[(r2 - r1 + 1) * (c2 - c1 + 1)];
        int k = 0;
        try {
            for (int r = r1; r <= r2; r++) {
                for (int c = c1; c <= c2; c++) {
                    d[k++] = cellValue(s, r, c);
                }
            }
        } finally {
            boolean today = todayHit;
            todayHit = outer || today;
            if (cache && k == d.length) {
                ranges.put(key, new CachedRange(new Arr(r2 - r1 + 1, c2 - c1 + 1, d), today));
            }
        }
        return cache ? ranges.get(key).arr : new Arr(r2 - r1 + 1, c2 - c1 + 1, d);
    }

    private record RangeKey(Sheet sheet, int r1, int c1, int r2, int c2) {
    }

    private record CachedRange(Arr arr, boolean today) {
    }

    private Object call(Fn n, Sheet ctx) {
        switch (n.name) {
            case "IF" -> {
                if (n.args.length < 2) {
                    throw new Unsupported("IF 的參數不夠");
                }
                Object cond = eval(n.args[0], ctx);
                if (cond instanceof Arr) {
                    throw new Unsupported("IF 的條件是陣列");
                }
                if (bool(cond)) {
                    return eval(n.args[1], ctx);
                }
                return n.args.length > 2 ? eval(n.args[2], ctx) : Boolean.FALSE;
            }
            case "IFERROR" -> {
                if (n.args.length < 2) {
                    throw new Unsupported("IFERROR 的參數不夠");
                }
                Object v = evalSoft(n.args[0], ctx);
                return v instanceof XlError ? eval(n.args[1], ctx) : v;
            }
            case "SUM", "MIN", "MAX", "AVERAGE" -> {
                // 單格參照和範圍一樣只算數字（Calc）
                Object[] a = new Object[n.args.length];
                for (int k = 0; k < a.length; k++) {
                    Node arg = n.args[k];
                    a[k] = arg instanceof Ref ref ? range(new Range(ref, ref), ctx) : eval(arg, ctx);
                }
                return aggregate(n.name, a);
            }
            default -> {
                if (!FUNCTIONS.contains(n.name)) {
                    throw new Unsupported("不支援的函數 " + n.name);
                }
                Object[] a = new Object[n.args.length];
                for (int k = 0; k < a.length; k++) {
                    a[k] = eval(n.args[k], ctx);
                }
                return function(n.name, a);
            }
        }
    }

    private static final java.util.Set<String> FUNCTIONS = java.util.Set.of("ABS", "ROUND", "NOT", "AND", "OR",
            "TODAY", "EDATE", "EOMONTH", "TEXT", "SUMIFS", "LOOKUP", "VLOOKUP");

    private static Object aggregate(String name, Object[] a) {
        List<Double> n = numbers(a);
        switch (name) {
            case "SUM" -> {
                double total = 0;
                for (double x : n) {
                    total += x;
                }
                return total;
            }
            case "MIN" -> {
                return n.isEmpty() ? 0.0 : n.stream().mapToDouble(Double::doubleValue).min().getAsDouble();
            }
            case "MAX" -> {
                return n.isEmpty() ? 0.0 : n.stream().mapToDouble(Double::doubleValue).max().getAsDouble();
            }
            default -> {
                if (n.isEmpty()) {
                    throw new Thrown(DIV0);
                }
                double total = 0;
                for (double x : n) {
                    total += x;
                }
                return total / n.size();
            }
        }
    }

    private Object function(String name, Object[] a) {
        switch (name) {
            case "ABS" -> {
                return Math.abs(num(arg(a, 0)));
            }
            case "ROUND" -> {
                double p = Math.pow(10, a.length > 1 && a[1] != null ? num(a[1]) : 0);
                double x = num(arg(a, 0));
                double y = Math.abs(x) * p + 1e-9;
                double rounded = Math.floor(y);
                if (y - rounded >= 0.5) {
                    rounded += 1;
                }
                return Math.signum(x) * rounded / p;
            }
            case "NOT" -> {
                return !bool(arg(a, 0));
            }
            case "AND", "OR" -> {
                boolean and = name.equals("AND");
                for (Object v : a) {
                    for (Object x : v instanceof Arr arr ? arr.d : new Object[]{v}) {
                        boolean b = bool(x);
                        if (b != and) {
                            return b;
                        }
                    }
                }
                return and;
            }
            case "TODAY" -> {
                todayHit = true;
                return today();
            }
            case "EDATE" -> {
                return shiftMonth(num(arg(a, 0)), num(arg(a, 1)), false);
            }
            case "EOMONTH" -> {
                return shiftMonth(num(arg(a, 0)), num(arg(a, 1)), true);
            }
            case "TEXT" -> {
                Object v = arg(a, 0);
                if (v instanceof Arr) {
                    throw new Unsupported("陣列用在單一數值的位置");
                }
                return formatValue(v == null ? 0.0 : v, str(arg(a, 1)));
            }
            case "SUMIFS" -> {
                return sumifs(a);
            }
            case "LOOKUP" -> {
                return lookup(a);
            }
            default -> {
                return vlookup(a);
            }
        }
    }

    private static Object arg(Object[] a, int k) {
        return k < a.length ? a[k] : null;
    }

    private static Object sumifs(Object[] a) {
        if (a.length < 3 || a.length % 2 == 0) {
            throw new Unsupported("SUMIFS 的參數數目不對");
        }
        Arr sum = asArr(a[0]);
        List<Arr> ranges = new ArrayList<>();
        List<Object> criteria = new ArrayList<>();
        int multi = -1;
        for (int k = 1; k < a.length; k += 2) {
            ranges.add(asArr(a[k]));
            criteria.add(a[k + 1]);
            if (multi < 0 && a[k + 1] instanceof Arr) {
                multi = criteria.size() - 1;
            }
        }
        if (multi < 0) {
            return sumifs(sum, ranges, criteria);
        }
        Arr list = (Arr) criteria.get(multi);
        Object[] d = new Object[list.d.length];
        for (int k = 0; k < d.length; k++) {
            List<Object> each = new ArrayList<>(criteria);
            each.set(multi, list.d[k]);
            d[k] = sumifs(sum, ranges, each);
        }
        return new Arr(list.rows, list.cols, d);
    }

    private static double sumifs(Arr sum, List<Arr> ranges, List<Object> criteria) {
        List<java.util.function.Predicate<Object>> tests = new ArrayList<>();
        for (Object c : criteria) {
            tests.add(criterion(c));
        }
        double total = 0;
        outer:
        for (int i = 0; i < sum.d.length; i++) {
            for (int k = 0; k < tests.size(); k++) {
                Arr range = ranges.get(k);
                if (i >= range.d.length || !tests.get(k).test(range.d[i])) {
                    continue outer;
                }
            }
            Object v = sum.d[i];
            if (v instanceof XlError error) {
                throw new Thrown(error);
            }
            if (v instanceof Double number) {
                total += number;
            }
        }
        return total;
    }

    private static final Pattern CRITERION = Pattern.compile("^(<=|>=|<>|=|<|>)?([\\s\\S]*)$");

    /** SUMIFS 的條件："BUY"、"&gt;=46204"、萬用字元 * ?、空字串。 */
    static java.util.function.Predicate<Object> criterion(Object c) {
        if (c instanceof XlError error) {
            throw new Thrown(error);
        }
        if (c == null) {
            c = 0.0;
        }
        if (!(c instanceof String text)) {
            Object target = c;
            return v -> v != null && v.getClass() == target.getClass() && compare(v, target) == 0;
        }
        Matcher m = CRITERION.matcher(text);
        m.matches();
        String op = m.group(1) == null ? "=" : m.group(1);
        String rest = m.group(2);
        // JavaScript 的 Number("  ") 是 0
        Double n = rest.isEmpty() ? null : rest.isBlank() ? Double.valueOf(0) : jsNumber(rest);
        if (n != null) {
            BiPredicate<Object, Object> test = comparison(op);
            return v -> v instanceof Double ? test.test(v, n) : op.equals("<>");
        }
        if (op.equals("=") || op.equals("<>")) {
            boolean equals = op.equals("=");
            if (rest.isEmpty()) {
                return v -> (v == null || "".equals(v)) == equals;
            }
            Pattern pattern = wildcard(rest);
            return v -> (v instanceof String s && pattern.matcher(s).matches()) == equals;
        }
        BiPredicate<Object, Object> test = comparison(op);
        return v -> v instanceof String && test.test(v, rest);
    }

    private static Pattern wildcard(String text) {
        StringBuilder regex = new StringBuilder();
        for (int k = 0; k < text.length(); ) {
            int cp = text.codePointAt(k);
            if (cp == '*') {
                regex.append(".*");
            } else if (cp == '?') {
                regex.append('.');
            } else {
                regex.append(Pattern.quote(new String(Character.toChars(cp))));
            }
            k += Character.charCount(cp);
        }
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL);
    }

    private static BiPredicate<Object, Object> comparison(String op) {
        return switch (op) {
            case "=" -> (a, b) -> compare(a, b) == 0;
            case "<>" -> (a, b) -> compare(a, b) != 0;
            case "<" -> (a, b) -> compare(a, b) < 0;
            case ">" -> (a, b) -> compare(a, b) > 0;
            case "<=" -> (a, b) -> compare(a, b) <= 0;
            default -> (a, b) -> compare(a, b) >= 0;
        };
    }

    private static Object lookup(Object[] a) {
        Object key = arg(a, 0);
        if (key instanceof Arr) {
            throw new Unsupported("陣列用在單一數值的位置");
        }
        Arr at = asArr(arg(a, 1));
        Arr from = a.length > 2 ? asArr(a[2]) : at;
        int hit = -1;
        for (int i = 0; i < at.d.length; i++) {
            Object v = at.d[i];
            if (v != null && typeOf(v).equals(typeOf(key)) && compare(v, key) <= 0) {
                hit = i;
            }
        }
        if (hit < 0) {
            throw new Thrown(NA);
        }
        return hit < from.d.length ? from.d[hit] : null;
    }

    private static Object vlookup(Object[] a) {
        Object key = arg(a, 0);
        if (key instanceof Arr) {
            throw new Unsupported("陣列用在單一數值的位置");
        }
        Arr t = asArr(arg(a, 1));
        double colNumber = num(arg(a, 2));
        boolean exact = a.length > 3 && !bool(a[3]);
        if (colNumber > t.cols) {
            throw new Thrown(REF);
        }
        if (colNumber < 1) {
            throw new Thrown(VALUE);
        }
        int col = (int) colNumber;
        int hit = -1;
        for (int r = 0; r < t.rows; r++) {
            Object v = t.d[r * t.cols];
            if (v == null || !typeOf(v).equals(typeOf(key))) {
                continue;
            }
            double k = compare(v, key);
            if (exact ? k == 0 : k <= 0) {
                hit = r;
                if (exact) {
                    break;
                }
            }
        }
        if (hit < 0) {
            throw new Thrown(NA);
        }
        return t.d[hit * t.cols + col - 1];
    }

    /** JavaScript 的 typeof（LOOKUP、VLOOKUP 只比同型別的值，和網頁相同）。 */
    private static String typeOf(Object v) {
        if (v instanceof Double) {
            return "number";
        }
        if (v instanceof String) {
            return "string";
        }
        if (v instanceof Boolean) {
            return "boolean";
        }
        return "object";
    }

    // ---- 型別轉換與運算 ----

    private static double num(Object v) {
        if (v instanceof XlError error) {
            throw new Thrown(error);
        }
        if (v == null) {
            return 0;
        }
        if (v instanceof Double d) {
            return d;
        }
        if (v instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (v instanceof Arr) {
            throw new Unsupported("陣列用在單一數值的位置");
        }
        Double n = jsNumber((String) v);
        if (n == null) {
            throw new Thrown(VALUE);
        }
        return n;
    }

    private static final Pattern DECIMAL = Pattern.compile("[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?");

    /** JavaScript 的 Number(文字)，只認十進位；空白或不是有限的數字回 null。 */
    static Double jsNumber(String text) {
        String s = text.strip();
        if (s.isEmpty() || !DECIMAL.matcher(s).matches()) {
            return null;
        }
        double d = Double.parseDouble(s);
        return Double.isFinite(d) ? d : null;
    }

    static String str(Object v) {
        if (v instanceof XlError error) {
            throw new Thrown(error);
        }
        if (v instanceof Arr) {
            throw new Unsupported("陣列用在單一文字的位置");
        }
        if (v == null) {
            return "";
        }
        if (v instanceof Double d) {
            return precision(d, 15);
        }
        if (v instanceof Boolean b) {
            return b ? "TRUE" : "FALSE";
        }
        return (String) v;
    }

    private static boolean bool(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        return num(v) != 0;
    }

    /** 和 Calc 一樣把浮點誤差當成相等，否則零股加總後會出現「還剩 0.0000000001 股」。 */
    private static boolean near(double a, double b) {
        return a == b || Math.abs(a - b) < Math.abs(a) * 0x1p-48;
    }

    private static double add(double a, double b) {
        return near(a, -b) ? 0 : a + b;
    }

    /** 比較：空白依另一邊的型別當作空字串、FALSE 或 0；數字 &lt; 文字 &lt; 邏輯值；文字不分大小寫。 */
    static double compare(Object a, Object b) {
        if (a instanceof XlError error) {
            throw new Thrown(error);
        }
        if (b instanceof XlError error) {
            throw new Thrown(error);
        }
        if (a == null) {
            a = blankLike(b);
        }
        if (b == null) {
            b = blankLike(a);
        }
        int ra = rank(a);
        int rb = rank(b);
        if (ra != rb) {
            return ra - rb;
        }
        if (a instanceof Double x && b instanceof Double y) {
            return near(x, y) ? 0 : x - y;
        }
        if (a instanceof String x && b instanceof String y) {
            return Integer.signum(x.toLowerCase(Locale.ROOT).compareTo(y.toLowerCase(Locale.ROOT)));
        }
        if (a instanceof Boolean x && b instanceof Boolean y) {
            return Boolean.compare(x, y);
        }
        throw new Unsupported("陣列用在單一數值的位置");
    }

    private static Object blankLike(Object other) {
        if (other instanceof String) {
            return "";
        }
        if (other instanceof Boolean) {
            return Boolean.FALSE;
        }
        return 0.0;
    }

    private static int rank(Object v) {
        return v instanceof Double ? 0 : v instanceof String ? 1 : 2;
    }

    private interface Op {
        Object apply(Object a, Object b);
    }

    private static Op op(String op) {
        return switch (op) {
            case "+" -> (a, b) -> add(num(a), num(b));
            case "-" -> (a, b) -> add(num(a), -num(b));
            case "*" -> (a, b) -> num(a) * num(b);
            case "/" -> (a, b) -> {
                double x = num(a);
                double y = num(b);
                if (y == 0) {
                    throw new Thrown(DIV0);
                }
                return x / y;
            };
            case "^" -> (a, b) -> Math.pow(num(a), num(b));
            case "&" -> (a, b) -> str(a) + str(b);
            case "=" -> (a, b) -> compare(a, b) == 0;
            case "<>" -> (a, b) -> compare(a, b) != 0;
            case "<" -> (a, b) -> compare(a, b) < 0;
            case ">" -> (a, b) -> compare(a, b) > 0;
            case "<=" -> (a, b) -> compare(a, b) <= 0;
            case ">=" -> (a, b) -> compare(a, b) >= 0;
            default -> throw new Unsupported("不支援的運算子 " + op);
        };
    }

    private static Object broadcast(Op op, Object a, Object b) {
        if (!(a instanceof Arr) && !(b instanceof Arr)) {
            return op.apply(a, b);
        }
        Arr x = a instanceof Arr arr ? arr : null;
        Arr y = b instanceof Arr arr ? arr : null;
        Arr shape = x != null ? x : y;
        if (x != null && y != null && (x.rows != y.rows || x.cols != y.cols)) {
            throw new Unsupported("陣列大小不同");
        }
        Object[] d = new Object[shape.d.length];
        for (int i = 0; i < d.length; i++) {
            try {
                d[i] = op.apply(x != null ? x.d[i] : a, y != null ? y.d[i] : b);
            } catch (Thrown e) {
                d[i] = e.error;
            }
        }
        return new Arr(shape.rows, shape.cols, d);
    }

    private static Arr asArr(Object v) {
        return v instanceof Arr arr ? arr : new Arr(1, 1, new Object[]{v});
    }

    /** 範圍裡只算數字；直接寫在參數裡的值才轉型。 */
    private static List<Double> numbers(Object[] args) {
        List<Double> out = new ArrayList<>();
        for (Object a : args) {
            if (!(a instanceof Arr arr)) {
                out.add(num(a));
                continue;
            }
            for (Object v : arr.d) {
                if (v instanceof XlError error) {
                    throw new Thrown(error);
                }
                if (v instanceof Double d) {
                    out.add(d);
                }
            }
        }
        return out;
    }

    // ---- 日期 ----

    private double today() {
        LocalDate date = LocalDate.ofInstant(clock.instant(), LedgerCheckReport.TAIPEI);
        return serial(date);
    }

    /** 日期 → 日期序號（依這本活頁簿的日期系統）。 */
    double serial(LocalDate date) {
        return date.toEpochDay() + epochSerial;
    }

    static double serial(LocalDate date, boolean date1904) {
        return date.toEpochDay() + (date1904 ? SERIAL_1904 : SERIAL_1900);
    }

    /** 日期序號 → 日期時間（UTC，同網頁的 toDate）。 */
    private LocalDateTime toDate(double serial) {
        long ms = Math.round((serial - epochSerial) * DAY_MS);
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneOffset.UTC);
    }

    /** 日期序號 → 年月；不是整數日期時為 null。 */
    YearMonth month(Object value) {
        if (!(value instanceof Double d) || Math.abs(d - Math.rint(d)) > DATE_TOLERANCE) {
            return null;
        }
        return YearMonth.from(LocalDate.ofEpochDay((long) (Math.rint(d) - epochSerial)));
    }

    private double shiftMonth(double serial, double months, boolean endOfMonth) {
        try {
            LocalDate d = toDate(Math.floor(serial)).toLocalDate();
            YearMonth month = YearMonth.from(d).plusMonths((long) months);
            int last = month.lengthOfMonth();
            return serial(month.atDay(endOfMonth ? last : Math.min(d.getDayOfMonth(), last)));
        } catch (java.time.DateTimeException | ArithmeticException e) {
            throw new Thrown(NUM);
        }
    }

    // ---- 數字與日期格式（網頁第 3 節）----

    String formatValue(Object v, String code) {
        if (v == null) {
            return "";
        }
        if (v instanceof XlError error) {
            return error.code();
        }
        if (v instanceof Boolean b) {
            return b ? "TRUE" : "FALSE";
        }
        if (v instanceof String s) {
            return s;
        }
        double x = (Double) v;
        if (code == null || code.isEmpty() || code.equals("General") || code.equals("@")) {
            return precision(x, 10);
        }
        String[] parts = code.split(";", -1);
        boolean zero = x == 0 && parts.length > 2;
        boolean neg = x < 0 && parts.length > 1;
        String sec = (zero ? parts[2] : neg ? parts[1] : parts[0])
                .replaceAll("\\[\\$([^\\]-]*)[^\\]]*\\]", "\"$1\"")
                .replaceAll("\\[[^\\]]*\\]", "").replaceAll("_.", "").replaceAll("\\*.", "");
        String bare = sec.replaceAll("\"[^\"]*\"|\\\\.", "");
        if (Pattern.compile("[ymdhs]", Pattern.CASE_INSENSITIVE).matcher(bare).find()) {
            return formatDate(x, sec);
        }
        Matcher m = Pattern.compile("[#0?][#0?,.]*").matcher(sec);
        if (!m.find()) {
            return unquote(sec);
        }
        boolean pct = bare.contains("%");
        String[] dot = m.group().split("\\.", -1);
        int decimals = dot.length > 1 ? dot[1].replaceAll("[^#0?]", "").length() : 0;
        double ax = Math.abs(x) * (pct ? 100 : 1);
        String body = grouped(ax, decimals, m.group().contains(","));
        String sign = x < 0 && !neg && new BigDecimal(body.replace(",", "")).signum() != 0 ? "-" : "";
        return sign + unquote(sec.substring(0, m.start())) + body + unquote(sec.substring(m.end()));
    }

    private static String unquote(String s) {
        Matcher m = Pattern.compile("\"([^\"]*)\"|\\\\(.)").matcher(s);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(out, Matcher.quoteReplacement(m.group(1) != null ? m.group(1) : m.group(2)));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** toLocaleString('en-US')：固定小數位數、四捨五入（以最短的十進位表示法為準）、可選千分位。 */
    private static String grouped(double x, int decimals, boolean grouping) {
        BigDecimal value = shortest(x).setScale(decimals, RoundingMode.HALF_UP);
        String plain = value.toPlainString();
        int dot = plain.indexOf('.');
        String integer = dot < 0 ? plain : plain.substring(0, dot);
        String fraction = dot < 0 ? "" : plain.substring(dot);
        if (grouping) {
            StringBuilder g = new StringBuilder();
            for (int k = 0; k < integer.length(); k++) {
                if (k > 0 && (integer.length() - k) % 3 == 0) {
                    g.append(',');
                }
                g.append(integer.charAt(k));
            }
            integer = g.toString();
        }
        return integer + fraction;
    }

    /** 能還原成同一個 double 的最短十進位表示。 */
    private static BigDecimal shortest(double x) {
        if (x == 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal exact = new BigDecimal(x);
        for (int p = 1; p <= 17; p++) {
            BigDecimal candidate = exact.round(new MathContext(p, RoundingMode.HALF_EVEN));
            if (candidate.doubleValue() == x) {
                return candidate;
            }
        }
        return exact;
    }

    private String formatDate(double v, String sec) {
        LocalDateTime d;
        try {
            d = toDate(v);
        } catch (java.time.DateTimeException | ArithmeticException e) {
            throw new Thrown(VALUE);
        }
        Matcher m = Pattern.compile("\"([^\"]*)\"|\\\\(.)|y+|m+|d+|h+|s+", Pattern.CASE_INSENSITIVE).matcher(sec);
        StringBuilder out = new StringBuilder();
        boolean prevHour = false;
        while (m.find()) {
            String replacement;
            if (m.group(1) != null) {
                replacement = m.group(1);
            } else if (m.group(2) != null) {
                replacement = m.group(2);
            } else {
                String t = m.group();
                char k = Character.toLowerCase(t.charAt(0));
                boolean isLong = t.length() > 1;
                int n = switch (k) {
                    case 'y' -> d.getYear();
                    case 'd' -> d.getDayOfMonth();
                    case 'h' -> d.getHour();
                    case 's' -> d.getSecond();
                    default -> prevHour ? d.getMinute() : d.getMonthValue();
                };
                prevHour = k == 'h';
                if (k == 'y') {
                    replacement = t.length() > 2 ? String.valueOf(n) : pad2(Math.floorMod(n, 100));
                } else {
                    replacement = isLong ? pad2(n) : String.valueOf(n);
                }
            }
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String pad2(int n) {
        return n < 10 && n >= 0 ? "0" + n : String.valueOf(n);
    }

    /** JavaScript 的 String(+x.toPrecision(p))。 */
    static String precision(double x, int p) {
        if (Double.isNaN(x)) {
            return "NaN";
        }
        if (Double.isInfinite(x)) {
            return x > 0 ? "Infinity" : "-Infinity";
        }
        if (x == 0) {
            return "0";
        }
        BigDecimal rounded = new BigDecimal(Math.abs(x)).round(new MathContext(p, RoundingMode.HALF_UP))
                .stripTrailingZeros();
        String digits = rounded.unscaledValue().toString();
        int k = digits.length();
        int n = k - rounded.scale();
        String sign = x < 0 ? "-" : "";
        if (k <= n && n <= 21) {
            return sign + digits + "0".repeat(n - k);
        }
        if (0 < n && n <= 21) {
            return sign + digits.substring(0, n) + "." + digits.substring(n);
        }
        if (-6 < n && n <= 0) {
            return sign + "0." + "0".repeat(-n) + digits;
        }
        int e = n - 1;
        String mantissa = k == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
        return sign + mantissa + "e" + (e >= 0 ? "+" : "-") + Math.abs(e);
    }

    // ---- 內部資料 ----

    /** 陣列（範圍或陣列常數），依列展開。 */
    static final class Arr {
        final int rows;
        final int cols;
        final Object[] d;

        Arr(int rows, int cols, Object[] d) {
            this.rows = rows;
            this.cols = cols;
            this.d = d;
        }
    }

    /** 不支援：這一格不能算（不產生堆疊）。 */
    static final class Unsupported extends RuntimeException {
        Unsupported(String why) {
            super(why, null, false, false);
        }
    }

    /** 錯誤值往外傳（同網頁的 throw XlError）；不產生堆疊。 */
    private static final class Thrown extends RuntimeException {
        final XlError error;

        Thrown(XlError error) {
            super(null, null, false, false);
            this.error = error;
        }
    }

    private static final class Cell {
        Object value;
        String formula;
        boolean array;
        Object saved;
        boolean hasSaved;
        /** 0 未算、1 計算中、2 算好。 */
        byte state;
        boolean today;
        /** 讀檔時就知道不支援（例如多格的陣列公式）。 */
        String preset;
        boolean overridden;
        Object override;
        byte ownState;
        Object own;
    }

    private interface CellVisitor {
        void visit(int r, int c, Cell cell);
    }

    private static final class Sheet {
        final String name;
        private final List<Cell[]> rows = new ArrayList<>();

        Sheet(String name) {
            this.name = name;
        }

        Cell get(int r, int c) {
            if (r < 1 || r >= rows.size() || c < 1) {
                return null;
            }
            Cell[] row = rows.get(r);
            return row == null || c >= row.length ? null : row[c];
        }

        void put(int r, int c, Cell cell) {
            while (rows.size() <= r) {
                rows.add(null);
            }
            Cell[] row = rows.get(r);
            if (row == null || row.length <= c) {
                Cell[] bigger = new Cell[Math.max(c + 1, row == null ? 8 : row.length * 2)];
                if (row != null) {
                    System.arraycopy(row, 0, bigger, 0, row.length);
                }
                row = bigger;
                rows.set(r, row);
            }
            row[c] = cell;
        }

        void forEach(CellVisitor visitor) {
            for (int r = 1; r < rows.size(); r++) {
                Cell[] row = rows.get(r);
                if (row == null) {
                    continue;
                }
                for (int c = 1; c < row.length; c++) {
                    if (row[c] != null) {
                        visitor.visit(r, c, row[c]);
                    }
                }
            }
        }
    }

    boolean date1904() {
        return date1904;
    }
}
