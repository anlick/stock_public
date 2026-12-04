package idv.anlick.stock.service.ledger;

import org.apache.poi.ss.util.CellReference;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 公式文字裡的儲存格參照：找出每一個參照的位置，改列號時只改數字，其他字元（{@code $}、工作表名稱的引號、空白、
 * 大小寫）都不變（規格階段 3 4.3.1）。字串常數、外部活頁簿參照、結構化參照裡的文字不當作參照。列號、欄號從 1 開始。
 */
final class LedgerFormulaText {

    enum Kind {
        /** 單格，例如 A1。 */
        CELL,
        /** 有兩個角的範圍，例如 A1:B9。 */
        AREA,
        /** 整欄，例如 A:A（列號不變）。 */
        COLUMNS,
        /** 整列，例如 3:5。 */
        ROWS
    }

    /** 參照的一個角；沒有欄（整列）或沒有列（整欄）時，對應的 start 是 -1。 */
    static final class Corner {
        final int col;
        final int row;
        final boolean absCol;
        final boolean absRow;
        final int colStart;
        final int colEnd;
        final int rowStart;
        final int rowEnd;

        Corner(int col, int row, boolean absCol, boolean absRow, int colStart, int colEnd, int rowStart, int rowEnd) {
            this.col = col;
            this.row = row;
            this.absCol = absCol;
            this.absRow = absRow;
            this.colStart = colStart;
            this.colEnd = colEnd;
            this.rowStart = rowStart;
            this.rowEnd = rowEnd;
        }
    }

    /**
     * 一個參照。
     *
     * @param sheet    工作表名稱（去掉引號）；沒有寫工作表時是 null（公式所在的工作表）
     * @param external 外部活頁簿參照（不改）
     * @param b        第二個角；單格時是 null
     */
    record Ref(int start, int end, String sheet, boolean external, Kind kind, Corner a, Corner b) {

        /** 範圍的結束角（列號較大的角）。 */
        Corner endCorner() {
            return b == null || b.row >= a.row ? (b == null ? a : b) : a;
        }

        Corner startCorner() {
            return endCorner() == a && b != null ? b : a;
        }

        int firstRow() {
            return b == null ? a.row : Math.min(a.row, b.row);
        }

        int lastRow() {
            return b == null ? a.row : Math.max(a.row, b.row);
        }

        /** 這個參照所在的工作表；沒有寫時是 own。 */
        String sheetOr(String own) {
            return sheet == null ? own : sheet;
        }
    }

    private static final String WORD = "A-Za-z0-9_.\\x{80}-\\x{10FFFF}";
    private static final Pattern UNQUOTED_SHEET = Pattern.compile("[" + WORD + "]+!");
    private static final Pattern ERROR = Pattern.compile("#(?:NULL!|DIV/0!|VALUE!|REF!|NAME\\?|NUM!|N/A|GETTING_DATA)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern AREA = Pattern.compile(
            "(\\$?)([A-Za-z]{1,3})(\\$?)(\\d{1,7}):(\\$?)([A-Za-z]{1,3})(\\$?)(\\d{1,7})(?![A-Za-z0-9_(])");
    private static final Pattern CELL = Pattern.compile("(\\$?)([A-Za-z]{1,3})(\\$?)(\\d{1,7})(?![A-Za-z0-9_(])");
    private static final Pattern COLUMNS = Pattern.compile("(\\$?)([A-Za-z]{1,3}):(\\$?)([A-Za-z]{1,3})(?![A-Za-z0-9_(])");
    private static final Pattern ROWS = Pattern.compile("(\\$?)(\\d{1,7}):(\\$?)(\\d{1,7})(?![0-9.A-Za-z_(])");
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d*)?(?:[eE][+-]?\\d+)?|\\.\\d+");
    private static final Pattern IDENT = Pattern.compile("[A-Za-z_\\\\\\x{80}-\\x{10FFFF}][" + WORD + "]*");
    private static final int MAX_ROW = 1_048_576;
    private static final int MAX_COL = 16_384;

    private LedgerFormulaText() {
    }

    /** 公式文字裡的全部參照，依出現的順序。 */
    static List<Ref> refs(String formula) {
        List<Ref> out = new ArrayList<>();
        int i = 0;
        int n = formula.length();
        boolean afterBracket = false;
        while (i < n) {
            char ch = formula.charAt(i);
            if (ch == '"') {
                i = skipString(formula, i);
                afterBracket = false;
                continue;
            }
            if (ch == '[') {
                i = skipBracket(formula, i);
                afterBracket = true;
                continue;
            }
            if (ch == '#') {
                Matcher m = ERROR.matcher(formula).region(i, n);
                i = m.lookingAt() ? m.end() : i + 1;
                afterBracket = false;
                continue;
            }
            int start = i;
            String sheet = null;
            boolean external = afterBracket;
            afterBracket = false;
            if (ch == '\'') {
                int j = i + 1;
                StringBuilder name = new StringBuilder();
                while (j < n) {
                    if (formula.charAt(j) == '\'') {
                        if (j + 1 < n && formula.charAt(j + 1) == '\'') {
                            name.append('\'');
                            j += 2;
                            continue;
                        }
                        break;
                    }
                    name.append(formula.charAt(j++));
                }
                if (j + 1 < n && formula.charAt(j + 1) == '!') {
                    sheet = name.toString();
                    i = j + 2;
                } else {
                    i = j + 1;
                    continue;
                }
            } else {
                Matcher m = UNQUOTED_SHEET.matcher(formula).region(i, n);
                if (m.lookingAt()) {
                    sheet = formula.substring(i, m.end() - 1);
                    i = m.end();
                }
            }
            if (sheet != null && (sheet.startsWith("[") || sheet.contains("]"))) {
                external = true;
            }
            Ref ref = reference(formula, start, i, sheet, external);
            if (ref != null) {
                out.add(ref);
                i = ref.end();
                continue;
            }
            if (sheet != null) {
                continue;
            }
            Matcher m = NUMBER.matcher(formula).region(i, n);
            if (Character.isDigit(ch) || ch == '.') {
                i = m.lookingAt() ? m.end() : i + 1;
                continue;
            }
            m = IDENT.matcher(formula).region(i, n);
            i = m.lookingAt() ? m.end() : i + 1;
        }
        return out;
    }

    private static Ref reference(String f, int start, int at, String sheet, boolean external) {
        int n = f.length();
        Matcher m = AREA.matcher(f).region(at, n);
        if (m.lookingAt()) {
            Corner a = corner(m, 1, at);
            Corner b = corner(m, 5, at);
            if (a != null && b != null) {
                return new Ref(start, m.end(), sheet, external, Kind.AREA, a, b);
            }
        }
        m = CELL.matcher(f).region(at, n);
        if (m.lookingAt()) {
            Corner a = corner(m, 1, at);
            if (a != null) {
                return new Ref(start, m.end(), sheet, external, Kind.CELL, a, null);
            }
        }
        m = COLUMNS.matcher(f).region(at, n);
        if (m.lookingAt()) {
            Corner a = new Corner(column(m.group(2)), -1, !m.group(1).isEmpty(), false, m.start(2), m.end(2), -1, -1);
            Corner b = new Corner(column(m.group(4)), -1, !m.group(3).isEmpty(), false, m.start(4), m.end(4), -1, -1);
            return new Ref(start, m.end(), sheet, external, Kind.COLUMNS, a, b);
        }
        m = ROWS.matcher(f).region(at, n);
        if (m.lookingAt() && (at == 0 || !Character.isLetterOrDigit(f.charAt(at - 1)) || sheet != null)) {
            Corner a = new Corner(-1, Integer.parseInt(m.group(2)), false, !m.group(1).isEmpty(), -1, -1, m.start(2),
                    m.end(2));
            Corner b = new Corner(-1, Integer.parseInt(m.group(4)), false, !m.group(3).isEmpty(), -1, -1, m.start(4),
                    m.end(4));
            return new Ref(start, m.end(), sheet, external, Kind.ROWS, a, b);
        }
        return null;
    }

    /** groups：$、欄、$、列。超出工作表範圍時是 null（例如名稱 ABCD1）。 */
    private static Corner corner(Matcher m, int group, int offset) {
        int col = column(m.group(group + 1));
        long row = Long.parseLong(m.group(group + 3));
        if (col > MAX_COL || row < 1 || row > MAX_ROW) {
            return null;
        }
        return new Corner(col, (int) row, !m.group(group).isEmpty(), !m.group(group + 2).isEmpty(),
                m.start(group + 1), m.end(group + 1), m.start(group + 3), m.end(group + 3));
    }

    private static int column(String letters) {
        return CellReference.convertColStringToIndex(letters.toUpperCase(Locale.ROOT)) + 1;
    }

    private static int skipString(String f, int i) {
        int j = i + 1;
        while (j < f.length()) {
            if (f.charAt(j) == '"') {
                if (j + 1 < f.length() && f.charAt(j + 1) == '"') {
                    j += 2;
                    continue;
                }
                return j + 1;
            }
            j++;
        }
        return j;
    }

    private static int skipBracket(String f, int i) {
        int depth = 0;
        for (int j = i; j < f.length(); j++) {
            char ch = f.charAt(j);
            if (ch == '[') {
                depth++;
            } else if (ch == ']' && --depth == 0) {
                return j + 1;
            }
        }
        return f.length();
    }

    // ---- 改寫 ----

    /** 一個角要改成的列號與欄號；不改是原本的值。 */
    record Change(int newRow, int newCol) {
    }

    /**
     * 照 change 改每個參照的角。change 回傳 null 表示這個參照不改；整個參照變成 #REF! 時回傳 {@link #INVALID}。
     */
    static String rewrite(String formula, Function<Ref, Change[]> change) {
        List<Ref> refs = refs(formula);
        if (refs.isEmpty()) {
            return formula;
        }
        StringBuilder out = new StringBuilder(formula.length() + 8);
        int at = 0;
        for (Ref ref : refs) {
            Change[] changes = change.apply(ref);
            if (changes == null) {
                continue;
            }
            if (changes == INVALID) {
                out.append(formula, at, ref.start()).append("#REF!");
                at = ref.end();
                continue;
            }
            Corner[] corners = ref.b() == null ? new Corner[]{ref.a()} : new Corner[]{ref.a(), ref.b()};
            for (int k = 0; k < corners.length; k++) {
                Corner corner = corners[k];
                Change c = changes[k];
                if (c == null) {
                    continue;
                }
                if (corner.colStart >= 0 && c.newCol() != corner.col) {
                    out.append(formula, at, corner.colStart);
                    String letters = CellReference.convertNumToColString(c.newCol() - 1);
                    out.append(Character.isLowerCase(formula.charAt(corner.colStart))
                            ? letters.toLowerCase(Locale.ROOT) : letters);
                    at = corner.colEnd;
                }
                if (corner.rowStart >= 0 && c.newRow() != corner.row) {
                    out.append(formula, at, corner.rowStart).append(c.newRow());
                    at = corner.rowEnd;
                }
            }
        }
        out.append(formula, at, formula.length());
        return out.toString();
    }

    static final Change[] INVALID = new Change[0];

    /** 往下（往右）移：相對列號加 rows、相對欄號加 cols，絕對的不變（和 Calc 複製貼上相同）。 */
    static String shift(String formula, int rows, int cols) {
        return rewrite(formula, ref -> {
            if (ref.external()) {
                return null;
            }
            Change[] changes = new Change[ref.b() == null ? 1 : 2];
            Corner[] corners = ref.b() == null ? new Corner[]{ref.a()} : new Corner[]{ref.a(), ref.b()};
            for (int k = 0; k < corners.length; k++) {
                Corner c = corners[k];
                int row = c.row < 0 || c.absRow ? c.row : c.row + rows;
                int col = c.col < 0 || c.absCol ? c.col : c.col + cols;
                if (c.row >= 0 && (row < 1 || row > MAX_ROW) || c.col >= 0 && (col < 1 || col > MAX_COL)) {
                    return INVALID;
                }
                changes[k] = new Change(row, col);
            }
            return changes;
        });
    }

    /**
     * Holdings 新的列（規格 4.3.1「Holdings 的來源列」）：引用 settingsSheet 的相對列號加 settingsRows，
     * 其他相對列號加 rows；絕對列號與欄號不變。
     */
    static String shiftHoldings(String formula, String settingsSheet, int settingsRows, int rows) {
        return rewrite(formula, ref -> {
            if (ref.external()) {
                return null;
            }
            int by = ref.sheet() != null && ref.sheet().equalsIgnoreCase(settingsSheet) ? settingsRows : rows;
            Change[] changes = new Change[ref.b() == null ? 1 : 2];
            Corner[] corners = ref.b() == null ? new Corner[]{ref.a()} : new Corner[]{ref.a(), ref.b()};
            for (int k = 0; k < corners.length; k++) {
                Corner c = corners[k];
                int row = c.row < 0 || c.absRow ? c.row : c.row + by;
                if (c.row >= 0 && (row < 1 || row > MAX_ROW)) {
                    return INVALID;
                }
                changes[k] = new Change(row, c.col);
            }
            return changes;
        });
    }

    /** 把範圍的結束列改成 newEnd（只改那個數字）。 */
    static Change[] endRow(Ref ref, int newEnd) {
        Corner end = ref.endCorner();
        return ref.a() == end ? new Change[]{new Change(newEnd, end.col), null}
                : new Change[]{null, new Change(newEnd, end.col)};
    }

    // ---- 套用範圍（條件格式、資料驗證、表格）----

    /** 套用範圍裡的一段，例如 A6:T505 或 U6；列號、欄號從 1 開始。 */
    record Area(int firstCol, int firstRow, int lastCol, int lastRow) {

        boolean single() {
            return firstCol == lastCol && firstRow == lastRow;
        }

        String text() {
            String first = CellReference.convertNumToColString(firstCol - 1) + firstRow;
            return single() ? first : first + ":" + CellReference.convertNumToColString(lastCol - 1) + lastRow;
        }

        Area withLastRow(int row) {
            return new Area(firstCol, firstRow, lastCol, row);
        }

        boolean overlapsRows(int from, int to) {
            return firstRow <= to && lastRow >= from;
        }
    }

    /** 「A6:T505」「U6」；看不懂（例如整欄）時是 null。 */
    static Area area(String text) {
        String t = text.strip().replace("$", "");
        Matcher m = AREA.matcher(t);
        if (m.matches()) {
            Corner a = corner(m, 1, 0);
            Corner b = corner(m, 5, 0);
            if (a != null && b != null) {
                return new Area(Math.min(a.col, b.col), Math.min(a.row, b.row), Math.max(a.col, b.col),
                        Math.max(a.row, b.row));
            }
        }
        m = CELL.matcher(t);
        if (m.matches()) {
            Corner a = corner(m, 1, 0);
            if (a != null) {
                return new Area(a.col, a.row, a.col, a.row);
            }
        }
        return null;
    }
}
