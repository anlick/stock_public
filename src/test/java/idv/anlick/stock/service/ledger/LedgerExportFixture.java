package idv.anlick.stock.service.ledger;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFChart;
import org.apache.poi.xssf.usermodel.XSSFDrawing;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFTable;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.xmlbeans.XmlCursor;
import org.apache.xmlbeans.XmlObject;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTCfRule;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTConditionalFormatting;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTDataValidation;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTDefinedName;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 匯出 xlsx 的測試資料（規格階段 3「共同測試資料」）：範例帳本（{@link LedgerTestDatabases#sample}）、範本複製成的底稿、
 * 報表與備份資料夾都在測試的暫存資料夾。增加的資料全部是虛構的。
 */
public final class LedgerExportFixture {

    public static final Instant NOW = Instant.parse("2026-12-04T01:00:30Z");
    public static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    public static final Path TEMPLATE = Path.of("portfolio-now-template.xlsx");
    public static final String FILE_NAME = "portfolio-now-export-20261204-090030.xlsx";
    static final ObjectMapper JSON = new ObjectMapper();

    final Path dir;
    final Path db;
    final Path base;
    final Path reports;
    final Path backups;

    /** 範例帳本複製到 dir/data，範本複製成 dir/base/portfolio-now.xlsx。 */
    public LedgerExportFixture(Path dir, Path sample) throws Exception {
        this.dir = dir;
        this.db = LedgerTestDatabases.copy(sample, dir.resolve("data/portfolio-ledger.db"));
        Files.createDirectories(dir.resolve("base"));
        this.base = Files.copy(TEMPLATE, dir.resolve("base/portfolio-now.xlsx"));
        this.reports = dir.resolve("reports");
        this.backups = dir.resolve("backups");
    }

    public Path db() {
        return db;
    }

    public Path base() {
        return base;
    }

    public Path reports() {
        return reports;
    }

    // ---- 匯出 ----

    LedgerApi api() {
        return new LedgerApi(new LedgerDatabase(db.toString()), dir.resolve("no-workbook.xlsx").toString(), CLOCK);
    }

    LedgerExporter exporter(Path base) {
        return new LedgerExporter(api(), base.toString(), reports.toString(), CLOCK);
    }

    LedgerExporter.Result export() throws Exception {
        return export(base);
    }

    LedgerExporter.Result export(Path base) throws Exception {
        return exporter(base).export();
    }

    /** 匯出失敗（409、503），不產生任何檔案，資料庫與底稿都不變。 */
    LedgerExportException fails(int status) throws Exception {
        return fails(status, base);
    }

    LedgerExportException fails(int status, Path base) throws Exception {
        State before = state(base);
        List<String> files = files(reports);
        LedgerExportException e = assertThrows(LedgerExportException.class, () -> export(base));
        assertEquals(status, e.status(), e.getMessage());
        assertEquals(files, files(reports), "報表資料夾不能多出檔案（含暫存檔）");
        before.assertUnchanged(state(base));
        return e;
    }

    LedgerEditor editor() {
        LedgerDatabase database = new LedgerDatabase(db.toString());
        return new LedgerEditor(database, new LedgerBackup(database, backups.toString(), 30, CLOCK), CLOCK);
    }

    /** 經 LedgerEditor 寫入（2b 的寫入介面）；row 是 JSON 物件的原文。 */
    LedgerEditor.Result edit(String table, String action, Integer seq, String row) throws Exception {
        long revision = LedgerStore.read(db).meta().revision();
        StringBuilder body = new StringBuilder("{\"revision\":" + revision + ",\"table\":\"" + table
                + "\",\"action\":\"" + action + "\"");
        if (seq != null) {
            body.append(",\"seq\":").append(seq);
        }
        if (row != null) {
            body.append(",\"row\":").append(row);
        }
        return editor().edit(JSON.readTree(body.append('}').toString()));
    }

    // ---- 直接寫資料庫（大量的虛構資料）----

    void sql(String... statements) throws Exception {
        LedgerTestDatabases.execute(db, statements);
    }

    int maxSeq(String table) throws Exception {
        Object max = LedgerTestDatabases.query(db, "SELECT COALESCE(MAX(seq), 0) FROM " + table);
        return ((Number) max).intValue();
    }

    /** count 筆 type 交易：日期、其他金額，手續費 0，其他輸入欄空白。 */
    void addTransactions(int count, String date, String type, double amount) throws Exception {
        int seq = maxSeq("transactions");
        List<String> values = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            values.add("(" + (seq + i) + ", '" + date + "', '" + type + "', " + amount + ", 0)");
        }
        insert("INSERT INTO transactions (seq, trade_date, type, amount, fee) VALUES ", values);
    }

    /** 股票清單只填 Ticker；price 不是 null 時 prices 也加一列。 */
    void addStocks(Double price, String... tickers) throws Exception {
        int seq = maxSeq("stocks");
        List<String> values = new ArrayList<>();
        for (int i = 0; i < tickers.length; i++) {
            values.add("(" + (seq + i + 1) + ", '" + tickers[i] + "')");
        }
        insert("INSERT INTO stocks (seq, ticker) VALUES ", values);
        if (price != null) {
            for (String ticker : tickers) {
                addPrice(ticker, price, LedgerTestDatabases.PRICE_TIME);
            }
        }
    }

    /** Z01、Z02…（虛構代號）。 */
    static String[] tickers(String prefix, int count) {
        String[] tickers = new String[count];
        for (int i = 0; i < count; i++) {
            tickers[i] = prefix + String.format("%02d", i + 1);
        }
        return tickers;
    }

    void addPrice(String ticker, double price, String time) throws Exception {
        sql("INSERT INTO prices VALUES ('" + ticker + "', " + price + ", " + (time == null ? "NULL" : "'" + time + "'")
                + ")");
    }

    /** 每日總資產 count 筆，日期從 first 開始逐日，總資產 9,600。 */
    void addDaily(int count, LocalDate first) throws Exception {
        int seq = maxSeq("daily_assets");
        List<String> values = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            values.add("(" + (seq + i + 1) + ", '" + first.plusDays(i) + "', 9600, NULL, NULL)");
        }
        insert("INSERT INTO daily_assets (seq, asset_date, total_usd, total_twd, note) VALUES ", values);
    }

    void addMonthly(String month, double total) throws Exception {
        sql("INSERT INTO monthly_assets (seq, month, total_usd) VALUES (" + (maxSeq("monthly_assets") + 1) + ", '"
                + month + "', " + total + ")");
    }

    private void insert(String prefix, List<String> values) throws Exception {
        for (int from = 0; from < values.size(); from += 500) {
            sql(prefix + String.join(", ", values.subList(from, Math.min(values.size(), from + 500))));
        }
    }

    // ---- 底稿 ----

    interface WorkbookChange {
        void apply(XSSFWorkbook workbook) throws Exception;
    }

    /** 在底稿副本上用 POI 改。 */
    void changeBase(WorkbookChange change) throws Exception {
        changeBase(base, change);
    }

    static void changeBase(Path file, WorkbookChange change) throws Exception {
        XSSFWorkbook workbook;
        try (InputStream in = Files.newInputStream(file)) {
            workbook = new XSSFWorkbook(in);
        }
        try (workbook) {
            change.apply(workbook);
            try (OutputStream out = Files.newOutputStream(file)) {
                workbook.write(out);
            }
        }
    }

    static XSSFWorkbook open(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return new XSSFWorkbook(in);
        }
    }

    // ---- 不變的東西（AC-15）----

    record State(Map<String, List<List<Object>>> tables, List<String> backups, byte[] base, FileTime modified) {
        void assertUnchanged(State after) {
            assertEquals(tables, after.tables, "資料庫要不變");
            assertEquals(backups, after.backups, "備份資料夾不能有新檔");
            assertArrayEquals(base, after.base, "底稿的位元組要不變");
            assertEquals(modified, after.modified, "底稿的修改時間要不變");
        }
    }

    State state(Path base) throws Exception {
        return new State(LedgerTestDatabases.dump(db), files(backups), Files.readAllBytes(base),
                Files.getLastModifiedTime(base));
    }

    static List<String> files(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(folder)) {
            return files.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    // ---- 儲存格 ----

    static XSSFCell cell(XSSFWorkbook workbook, String sheet, String address) {
        CellReference ref = new CellReference(address);
        Row row = workbook.getSheet(sheet).getRow(ref.getRow());
        return row == null ? null : (XSSFCell) row.getCell(ref.getCol());
    }

    /** 值（公式格是存檔結果）：數字、文字、邏輯值、錯誤代碼（"#N/A"）；空白是 null。 */
    static Object value(XSSFWorkbook workbook, String sheet, String address) {
        return value(cell(workbook, sheet, address));
    }

    static Object value(Cell cell) {
        if (cell == null) {
            return null;
        }
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        return switch (type) {
            case NUMERIC -> cell.getNumericCellValue();
            case STRING -> cell.getStringCellValue();
            case BOOLEAN -> cell.getBooleanCellValue();
            case ERROR -> ((XSSFCell) cell).getErrorCellString();
            default -> null;
        };
    }

    static double number(XSSFWorkbook workbook, String sheet, String address) {
        Object value = value(workbook, sheet, address);
        assertTrue(value instanceof Double, sheet + "!" + address + " 要是數字：" + value);
        return (Double) value;
    }

    static LocalDate date(XSSFWorkbook workbook, String sheet, String address) {
        return DateUtil.getLocalDateTime(number(workbook, sheet, address)).toLocalDate();
    }

    static String formula(XSSFWorkbook workbook, String sheet, String address) {
        XSSFCell cell = cell(workbook, sheet, address);
        return cell == null || !cell.getCTCell().isSetF() ? null : cell.getCTCell().getF().getStringValue();
    }

    static String format(Cell cell) {
        return cell == null ? "General" : cell.getCellStyle().getDataFormatString();
    }

    /** 一格的內容：型別、值、公式、數字格式。 */
    record CellInfo(String type, Object value, String formula, String format) {
    }

    /** 每一張工作表每一格（有值、公式或格式的格子）。 */
    static Map<String, CellInfo> cells(XSSFWorkbook workbook, Predicate<String> skipSheet) {
        Map<String, CellInfo> cells = new TreeMap<>();
        for (int s = 0; s < workbook.getNumberOfSheets(); s++) {
            XSSFSheet sheet = workbook.getSheetAt(s);
            if (skipSheet.test(sheet.getSheetName())) {
                continue;
            }
            for (Row row : sheet) {
                for (Cell cell : row) {
                    XSSFCell x = (XSSFCell) cell;
                    String type = cell.getCellType() == CellType.FORMULA
                            ? "F:" + cell.getCachedFormulaResultType() : cell.getCellType().name();
                    String formula = x.getCTCell().isSetF() ? x.getCTCell().getF().getStringValue() : null;
                    CellInfo info = new CellInfo(type, value(cell), formula, format(cell));
                    if (info.value() == null && formula == null && "General".equals(info.format())) {
                        continue;
                    }
                    cells.put(sheet.getSheetName() + "!" + x.getReference(), info);
                }
            }
        }
        return cells;
    }

    /** 兩份活頁簿每一格完全相同（型別、值用 ==、公式文字、數字格式）。 */
    static void assertSameCells(XSSFWorkbook expected, XSSFWorkbook actual) {
        Map<String, CellInfo> a = cells(expected, name -> false);
        Map<String, CellInfo> b = cells(actual, name -> false);
        List<String> different = new ArrayList<>();
        for (String key : union(a, b)) {
            if (!Objects.equals(a.get(key), b.get(key))) {
                different.add(key + " " + a.get(key) + " → " + b.get(key));
            }
        }
        assertEquals(List.of(), different.subList(0, Math.min(20, different.size())), "不同的格數 " + different.size());
    }

    static List<String> union(Map<String, ?> a, Map<String, ?> b) {
        List<String> keys = new ArrayList<>(a.keySet());
        b.keySet().stream().filter(key -> !a.containsKey(key)).forEach(keys::add);
        return keys;
    }

    // ---- 結構（AC-4）----

    /** 每張工作表的合併儲存格、條件格式、資料驗證、表格、圖表的數列範圍、欄寬；名稱。 */
    static Map<String, Object> structure(XSSFWorkbook workbook) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> names = new ArrayList<>();
        for (int s = 0; s < workbook.getNumberOfSheets(); s++) {
            XSSFSheet sheet = workbook.getSheetAt(s);
            String name = sheet.getSheetName();
            names.add(name);
            out.put(name + " merged", sheet.getMergedRegions().stream().map(CellRangeAddress::formatAsString)
                    .sorted().toList());
            List<String> cf = new ArrayList<>();
            for (CTConditionalFormatting each : sheet.getCTWorksheet().getConditionalFormattingArray()) {
                StringBuilder text = new StringBuilder(String.valueOf(each.getSqref()));
                for (CTCfRule rule : each.getCfRuleArray()) {
                    text.append(' ').append(Arrays.toString(rule.getFormulaArray()));
                }
                cf.add(text.toString());
            }
            out.put(name + " conditional", cf);
            List<String> dv = new ArrayList<>();
            if (sheet.getCTWorksheet().isSetDataValidations()) {
                for (CTDataValidation each : sheet.getCTWorksheet().getDataValidations().getDataValidationArray()) {
                    dv.add(each.getSqref() + " " + each.getFormula1());
                }
            }
            out.put(name + " validation", dv);
            List<String> tables = new ArrayList<>();
            for (XSSFTable table : sheet.getTables()) {
                tables.add(table.getName() + " " + table.getCTTable().getRef()
                        + (table.getCTTable().isSetAutoFilter() ? " " + table.getCTTable().getAutoFilter().getRef() : ""));
            }
            out.put(name + " tables", tables);
            out.put(name + " charts", chartRanges(sheet));
            List<Integer> widths = new ArrayList<>();
            for (int c = 0; c < 30; c++) {
                widths.add(sheet.getColumnWidth(c));
            }
            out.put(name + " widths", widths);
            out.put(name + " autofilter", sheet.getCTWorksheet().isSetAutoFilter()
                    ? sheet.getCTWorksheet().getAutoFilter().getRef() : "");
        }
        out.put("sheets", names);
        List<String> defined = new ArrayList<>();
        if (workbook.getCTWorkbook().isSetDefinedNames()) {
            for (CTDefinedName name : workbook.getCTWorkbook().getDefinedNames().getDefinedNameArray()) {
                defined.add(name.getName() + " " + name.getStringValue());
            }
        }
        out.put("names", defined);
        return out;
    }

    /** 每個圖表的資料範圍（c:f）。 */
    static List<List<String>> chartRanges(XSSFSheet sheet) {
        List<List<String>> charts = new ArrayList<>();
        XSSFDrawing drawing = sheet.getDrawingPatriarch();
        if (drawing == null) {
            return charts;
        }
        for (XSSFChart chart : drawing.getCharts()) {
            List<String> ranges = new ArrayList<>();
            for (XmlObject f : chart.getCTChartSpace().selectPath(
                    "declare namespace c='http://schemas.openxmlformats.org/drawingml/2006/chart' .//c:f")) {
                try (XmlCursor cursor = f.newCursor()) {
                    ranges.add(cursor.getTextValue());
                }
            }
            charts.add(ranges);
        }
        return charts;
    }

    // ---- 找範圍（AC-13「找不到某種範圍」）----

    private static final Pattern AREA = Pattern.compile(
            "(?:('(?:[^']|'')+'|[A-Za-z_\\p{L}][\\w.\\p{L}]*)!)?(\\$?)([A-Z]{1,3})(\\$?)(\\d+):(\\$?)([A-Z]{1,3})(\\$?)(\\d+)");

    /** 公式文字裡的兩角範圍（不含字串常數）。 */
    record Area(String sheet, int firstRow, int lastRow, boolean endRelative, String text) {
    }

    static List<Area> areas(String formula, String own) {
        List<Area> out = new ArrayList<>();
        StringBuilder code = new StringBuilder();
        boolean quoted = false;
        for (char c : formula.toCharArray()) {
            if (c == '"') {
                quoted = !quoted;
            }
            code.append(quoted || c == '"' ? ' ' : c);
        }
        Matcher m = AREA.matcher(code);
        while (m.find()) {
            String sheet = m.group(1) == null ? own : m.group(1).replaceAll("^'|'$", "").replace("''", "'");
            out.add(new Area(sheet, Integer.parseInt(m.group(5)), Integer.parseInt(m.group(9)),
                    m.group(8).isEmpty(), m.group()));
        }
        return out;
    }

    /**
     * 引用 sheet、起始列 ≤ maxStart、結束列 end 的範圍（逐列的範圍除外：公式在 sheet 的 first～last 列、結束列是相對列號）：
     * 每一張工作表的公式、條件格式、資料驗證、表格、自動篩選、圖表、名稱。
     */
    static List<String> rangesEnding(XSSFWorkbook workbook, String sheet, int maxStart, int end, int first, int last) {
        List<String> found = new ArrayList<>();
        Predicate<Area> matches = area -> sheet.equalsIgnoreCase(area.sheet()) && area.firstRow() <= maxStart
                && area.lastRow() == end;
        for (int s = 0; s < workbook.getNumberOfSheets(); s++) {
            XSSFSheet each = workbook.getSheetAt(s);
            String name = each.getSheetName();
            for (Row row : each) {
                for (Cell cell : row) {
                    String formula = ((XSSFCell) cell).getCTCell().isSetF()
                            ? ((XSSFCell) cell).getCTCell().getF().getStringValue() : null;
                    if (formula == null) {
                        continue;
                    }
                    int r = cell.getRowIndex() + 1;
                    for (Area area : areas(formula, name)) {
                        boolean perRow = area.endRelative() && name.equalsIgnoreCase(sheet) && r >= first && r <= last;
                        if (matches.test(area) && !perRow) {
                            found.add(name + "!" + ((XSSFCell) cell).getReference() + " " + area.text());
                        }
                    }
                }
            }
            List<String> texts = new ArrayList<>();
            for (CTConditionalFormatting cf : each.getCTWorksheet().getConditionalFormattingArray()) {
                for (Object sqref : cf.getSqref()) {
                    texts.add(String.valueOf(sqref));
                }
                for (CTCfRule rule : cf.getCfRuleArray()) {
                    texts.addAll(List.of(rule.getFormulaArray()));
                }
            }
            if (each.getCTWorksheet().isSetDataValidations()) {
                for (CTDataValidation dv : each.getCTWorksheet().getDataValidations().getDataValidationArray()) {
                    for (Object sqref : dv.getSqref()) {
                        texts.add(String.valueOf(sqref));
                    }
                    if (dv.getFormula1() != null) {
                        texts.add(dv.getFormula1());
                    }
                }
            }
            for (XSSFTable table : each.getTables()) {
                texts.add(table.getCTTable().getRef());
                if (table.getCTTable().isSetAutoFilter()) {
                    texts.add(table.getCTTable().getAutoFilter().getRef());
                }
            }
            if (each.getCTWorksheet().isSetAutoFilter()) {
                texts.add(each.getCTWorksheet().getAutoFilter().getRef());
            }
            chartRanges(each).forEach(texts::addAll);
            for (String text : texts) {
                for (String part : text.split("\\s+")) {
                    for (Area area : areas(part, name)) {
                        if (matches.test(area)) {
                            found.add(name + " " + area.text());
                        }
                    }
                }
            }
        }
        if (workbook.getCTWorkbook().isSetDefinedNames()) {
            for (CTDefinedName name : workbook.getCTWorkbook().getDefinedNames().getDefinedNameArray()) {
                for (Area area : areas(name.getStringValue(), null)) {
                    if (matches.test(area)) {
                        found.add(name.getName() + " " + area.text());
                    }
                }
            }
        }
        return found;
    }
}
