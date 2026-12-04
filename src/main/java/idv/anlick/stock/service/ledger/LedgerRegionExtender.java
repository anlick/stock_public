package idv.anlick.stock.service.ledger;

import idv.anlick.stock.service.ledger.LedgerFormulaText.Area;
import idv.anlick.stock.service.ledger.LedgerFormulaText.Kind;
import idv.anlick.stock.service.ledger.LedgerFormulaText.Ref;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.util.CellAddress;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFChart;
import org.apache.poi.xssf.usermodel.XSSFClientAnchor;
import org.apache.poi.xssf.usermodel.XSSFDrawing;
import org.apache.poi.xssf.usermodel.XSSFHyperlink;
import org.apache.poi.xssf.usermodel.XSSFRelation;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFShape;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFTable;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.xmlbeans.XmlCursor;
import org.apache.xmlbeans.XmlObject;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTAutoFilter;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTCellFormula;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTCfRule;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTConditionalFormatting;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTDataValidation;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTDefinedName;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTRow;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTTable;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.CTWorksheet;
import org.openxmlformats.schemas.spreadsheetml.x2006.main.STCellFormulaType;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 匯出檔的「會長大的區域」（規格階段 3 4.3.1）：範圍延伸規則、找出引用某些列的東西、整段往下搬、複製新的列。
 * 只改傳進來的活頁簿（匯出檔），底稿不變。列號、欄號從 1 開始。
 * <p>
 * 要看的地方：每一張工作表的公式、條件格式（套用範圍與公式，含 Excel 2010 的延伸格式）、資料驗證（套用範圍與清單來源）、
 * 表格與自動篩選、圖表的資料範圍、名稱。樞紐分析表只找出來（提醒、擋住搬移），不改。
 */
final class LedgerRegionExtender {

    static final String FORMULA = "公式";
    static final String CONDITIONAL = "條件格式";
    static final String VALIDATION = "資料驗證";
    static final String TABLE = "表格";
    static final String AUTO_FILTER = "自動篩選";
    static final String CHART = "圖表";
    static final String NAME = "名稱";
    static final String PIVOT = "樞紐分析表";
    private static final String NS = "declare namespace x14='http://schemas.microsoft.com/office/spreadsheetml/2009/9/main' "
            + "declare namespace xm='http://schemas.microsoft.com/office/excel/2006/main' ";
    private static final String CHART_F = "declare namespace c='http://schemas.openxmlformats.org/drawingml/2006/chart' "
            + ".//c:f";

    private LedgerRegionExtender() {
    }

    // ---- 走過每一個會引用儲存格範圍的地方 ----

    /** 每一個地方的內容交給 visitor；visitor 回傳新的內容就寫回去，回傳 null 不改。 */
    interface Visitor {
        /**
         * @param own      沒寫工作表的參照指的工作表
         * @param posSheet 公式所在的工作表（條件格式、資料驗證是套用範圍的左上角）；圖表、名稱是 null
         * @param posRow   公式所在的列
         */
        String formula(String kind, String location, String text, String own, String posSheet, int posRow);

        /** 套用範圍（條件格式、資料驗證、表格、自動篩選），例如 A6:T505。 */
        String area(String kind, String location, String text, String sheet);
    }

    static void visit(XSSFWorkbook workbook, Visitor visitor, Set<String> skippedRows) {
        for (int s = 0; s < workbook.getNumberOfSheets(); s++) {
            XSSFSheet sheet = workbook.getSheetAt(s);
            String name = sheet.getSheetName();
            for (Row row : sheet) {
                if (skippedRows.contains(key(name, row.getRowNum() + 1))) {
                    continue;
                }
                for (Cell cell : row) {
                    CTCellFormula f = ((XSSFCell) cell).getCTCell().getF();
                    if (f == null || f.getStringValue() == null || f.getStringValue().isEmpty()) {
                        continue;
                    }
                    String location = LedgerFormulaEngine.address(name, cell.getRowIndex() + 1,
                            cell.getColumnIndex() + 1);
                    String changed = visitor.formula(FORMULA, location, f.getStringValue(), name, name,
                            cell.getRowIndex() + 1);
                    if (changed != null) {
                        f.setStringValue(changed);
                    }
                }
            }
            CTWorksheet ws = sheet.getCTWorksheet();
            for (CTConditionalFormatting cf : ws.getConditionalFormattingArray()) {
                List<String> sqref = sqref(cf.getSqref());
                int[] topLeft = topLeft(sqref);
                List<String> changed = areas(visitor, CONDITIONAL, name + " " + CONDITIONAL, sqref, name);
                if (changed != null) {
                    cf.setSqref(changed);
                }
                for (CTCfRule rule : cf.getCfRuleArray()) {
                    String[] formulas = rule.getFormulaArray();
                    for (int k = 0; k < formulas.length; k++) {
                        String text = visitor.formula(CONDITIONAL, name + " " + CONDITIONAL + " " + String.join(" ", sqref),
                                formulas[k], name, name, topLeft[0]);
                        if (text != null) {
                            rule.setFormulaArray(k, text);
                        }
                    }
                }
            }
            if (ws.isSetDataValidations()) {
                for (CTDataValidation dv : ws.getDataValidations().getDataValidationArray()) {
                    List<String> sqref = sqref(dv.getSqref());
                    int[] topLeft = topLeft(sqref);
                    String location = name + " " + VALIDATION + " " + String.join(" ", sqref);
                    List<String> changed = areas(visitor, VALIDATION, name + " " + VALIDATION, sqref, name);
                    if (changed != null) {
                        dv.setSqref(changed);
                    }
                    if (dv.getFormula1() != null) {
                        String text = visitor.formula(VALIDATION, location, dv.getFormula1(), name, name, topLeft[0]);
                        if (text != null) {
                            dv.setFormula1(text);
                        }
                    }
                    if (dv.getFormula2() != null) {
                        String text = visitor.formula(VALIDATION, location, dv.getFormula2(), name, name, topLeft[0]);
                        if (text != null) {
                            dv.setFormula2(text);
                        }
                    }
                }
            }
            if (ws.isSetExtLst()) {
                extensions(ws.getExtLst(), visitor, name);
            }
            for (XSSFTable table : sheet.getTables()) {
                CTTable ct = table.getCTTable();
                String location = name + " " + TABLE + " " + ct.getName();
                String changed = visitor.area(TABLE, location, ct.getRef(), name);
                if (changed != null) {
                    Area before = LedgerFormulaText.area(ct.getRef());
                    Area after = LedgerFormulaText.area(changed);
                    ct.setRef(changed);
                    if (ct.isSetAutoFilter() && before != null && after != null) {
                        Area filter = LedgerFormulaText.area(ct.getAutoFilter().getRef());
                        if (filter != null && filter.lastRow() == before.lastRow()) {
                            ct.getAutoFilter().setRef(filter.withLastRow(after.lastRow()).text());
                        }
                    }
                    table.updateReferences();
                }
            }
            if (ws.isSetAutoFilter()) {
                CTAutoFilter filter = ws.getAutoFilter();
                String changed = visitor.area(AUTO_FILTER, name + " " + AUTO_FILTER, filter.getRef(), name);
                if (changed != null) {
                    filter.setRef(changed);
                }
            }
            XSSFDrawing drawing = sheet.getDrawingPatriarch();
            if (drawing != null) {
                for (XSSFChart chart : drawing.getCharts()) {
                    for (XmlObject f : chart.getCTChartSpace().selectPath(CHART_F)) {
                        try (XmlCursor cursor = f.newCursor()) {
                            String text = cursor.getTextValue();
                            String changed = visitor.formula(CHART, CHART + "（" + name + "）", text, name, null, 0);
                            if (changed != null) {
                                cursor.setTextValue(changed);
                            }
                        }
                    }
                }
            }
        }
        if (workbook.getCTWorkbook().isSetDefinedNames()) {
            for (CTDefinedName name : workbook.getCTWorkbook().getDefinedNames().getDefinedNameArray()) {
                String own = name.isSetLocalSheetId() && name.getLocalSheetId() < workbook.getNumberOfSheets()
                        ? workbook.getSheetName((int) name.getLocalSheetId()) : null;
                String changed = visitor.formula(NAME, NAME + " " + name.getName(), name.getStringValue(), own, null,
                        0);
                if (changed != null) {
                    name.setStringValue(changed);
                }
            }
        }
    }

    /** Excel 2010 的條件格式與資料驗證（工作表的 extLst）。走勢圖不處理（規格 4.3.1）。 */
    private static void extensions(XmlObject extLst, Visitor visitor, String sheet) {
        for (String kind : List.of(CONDITIONAL, VALIDATION)) {
            String element = kind.equals(CONDITIONAL) ? "x14:conditionalFormatting" : "x14:dataValidation";
            for (XmlObject item : extLst.selectPath(NS + ".//" + element)) {
                List<String> sqref = new ArrayList<>();
                XmlObject[] sqrefs = item.selectPath(NS + ".//xm:sqref");
                for (XmlObject each : sqrefs) {
                    try (XmlCursor cursor = each.newCursor()) {
                        sqref.addAll(List.of(cursor.getTextValue().strip().split("\\s+")));
                    }
                }
                int[] topLeft = topLeft(sqref);
                String location = sheet + " " + kind + " " + String.join(" ", sqref);
                for (XmlObject each : sqrefs) {
                    try (XmlCursor cursor = each.newCursor()) {
                        List<String> parts = List.of(cursor.getTextValue().strip().split("\\s+"));
                        List<String> changed = areas(visitor, kind, sheet + " " + kind, parts, sheet);
                        if (changed != null) {
                            cursor.setTextValue(String.join(" ", changed));
                        }
                    }
                }
                for (XmlObject f : item.selectPath(NS + ".//xm:f")) {
                    try (XmlCursor cursor = f.newCursor()) {
                        String changed = visitor.formula(kind, location, cursor.getTextValue(), sheet, sheet,
                                topLeft[0]);
                        if (changed != null) {
                            cursor.setTextValue(changed);
                        }
                    }
                }
            }
        }
    }

    @SuppressWarnings("rawtypes")
    private static List<String> sqref(List list) {
        List<String> out = new ArrayList<>();
        if (list != null) {
            for (Object item : list) {
                for (String part : String.valueOf(item).strip().split("\\s+")) {
                    if (!part.isEmpty()) {
                        out.add(part);
                    }
                }
            }
        }
        return out;
    }

    private static List<String> areas(Visitor visitor, String kind, String location, List<String> sqref,
                                      String sheet) {
        List<String> out = new ArrayList<>();
        boolean changed = false;
        for (String text : sqref) {
            String result = visitor.area(kind, location + " " + text, text, sheet);
            changed |= result != null;
            out.add(result == null ? text : result);
        }
        return changed ? out : null;
    }

    /** 套用範圍的左上角（列、欄）；看不懂時是第 1 列。 */
    private static int[] topLeft(List<String> sqref) {
        int row = Integer.MAX_VALUE;
        int col = Integer.MAX_VALUE;
        for (String text : sqref) {
            Area area = LedgerFormulaText.area(text);
            if (area != null) {
                row = Math.min(row, area.firstRow());
                col = Math.min(col, area.firstCol());
            }
        }
        return row == Integer.MAX_VALUE ? new int[]{1, 1} : new int[]{row, col};
    }

    static String key(String sheet, int row) {
        return sheet.toLowerCase(Locale.ROOT) + "!" + row;
    }

    // ---- 範圍延伸規則 ----

    /**
     * 一個延伸的區域。
     *
     * @param firstRow 第一個資料列
     * @param startRow 起點列：第一個資料列、區域的欄裡最早有公式的列，兩者取較後面的
     * @param last     L：延伸前的最後一列
     * @param newLast  L′：延伸後的最後一列
     */
    record Region(String area, String sheet, int firstRow, int startRow, int last, int newLast) {
    }

    /** 規格 4.3.1 的範圍延伸規則（含 4.4 LivePrices 的規則）；記下每個區域跟著延伸的處數與「沒有延伸」的位置。 */
    static final class Rules implements Visitor {

        private final Map<String, Region> regions = new HashMap<>();
        private final String liveSheet;
        private final int liveLast;
        final Map<String, Integer> references = new LinkedHashMap<>();
        /** LivePrices：原本的結束列（有幾個不同時取最大的）。 */
        int liveFrom;
        final List<String> notExtended = new ArrayList<>();

        /**
         * @param liveSheet LivePrices 工作表；沒有時是 null
         * @param liveLast  價格的最後一列；沒有價格是 0
         */
        Rules(List<Region> regions, String liveSheet, int liveLast) {
            regions.forEach(region -> this.regions.put(region.sheet().toLowerCase(Locale.ROOT), region));
            regions.forEach(region -> references.put(region.area(), 0));
            this.liveSheet = liveSheet;
            this.liveLast = liveLast;
        }

        int count(String area) {
            return references.getOrDefault(area, 0);
        }

        /** 新的結束列；不改是 null。 */
        Integer decide(String sheet, int first, int last, boolean endRelative, String posSheet, int posRow,
                       String location, String text) {
            if (sheet == null) {
                return null;
            }
            if (liveSheet != null && sheet.equalsIgnoreCase(liveSheet)) {
                if (liveLast > 0 && first <= 2 && last < liveLast) {
                    liveFrom = Math.max(liveFrom, last);
                    references.merge(LedgerExporter.LIVE_PRICES, 1, Integer::sum);
                    return liveLast;
                }
                return null;
            }
            Region region = regions.get(sheet.toLowerCase(Locale.ROOT));
            if (region == null || last < region.last() || last >= region.newLast()) {
                return null;
            }
            boolean perRow = endRelative && posSheet != null && posSheet.equalsIgnoreCase(region.sheet())
                    && posRow >= region.firstRow() && posRow <= region.last();
            if (perRow) {
                return null;
            }
            if (first <= region.startRow()) {
                references.merge(region.area(), 1, Integer::sum);
                return region.newLast();
            }
            notExtended.add(location + "（" + text + "）");
            return null;
        }

        @Override
        public String formula(String kind, String location, String text, String own, String posSheet, int posRow) {
            String changed = LedgerFormulaText.rewrite(text, ref -> {
                if (ref.kind() != Kind.AREA || ref.external()) {
                    return null;
                }
                Integer end = decide(ref.sheetOr(own), ref.firstRow(), ref.lastRow(), !ref.endCorner().absRow,
                        posSheet, posRow, location, text.substring(ref.start(), ref.end()));
                return end == null ? null : LedgerFormulaText.endRow(ref, end);
            });
            return changed.equals(text) ? null : changed;
        }

        @Override
        public String area(String kind, String location, String text, String sheet) {
            Area area = LedgerFormulaText.area(text);
            if (area == null || area.single()) {
                return null;
            }
            Integer end = decide(sheet, area.firstRow(), area.lastRow(), false, null, 0, location, text);
            return end == null ? null : area.withLastRow(end).text();
        }
    }

    // ---- 引用（判斷能不能往下搬）----

    /**
     * 引用到某些列的一個地方。
     *
     * @param applied 套用範圍（條件格式、資料驗證、表格、自動篩選）：「在這些列上」；否則是「引用這些列」
     */
    record Use(String kind, String location, String sheet, int firstRow, int lastRow, boolean applied) {
    }

    /** 全部的引用（整欄的參照除外）。 */
    static List<Use> uses(XSSFWorkbook workbook) {
        List<Use> uses = new ArrayList<>();
        visit(workbook, new Visitor() {
            @Override
            public String formula(String kind, String location, String text, String own, String posSheet,
                                  int posRow) {
                for (Ref ref : LedgerFormulaText.refs(text)) {
                    if (ref.kind() == Kind.COLUMNS || ref.external() || ref.sheetOr(own) == null) {
                        continue;
                    }
                    uses.add(new Use(kind, location, ref.sheetOr(own), ref.firstRow(), ref.lastRow(), false));
                }
                return null;
            }

            @Override
            public String area(String kind, String location, String text, String sheet) {
                Area area = LedgerFormulaText.area(text);
                if (area != null) {
                    uses.add(new Use(kind, location, sheet, area.firstRow(), area.lastRow(), true));
                }
                return null;
            }
        }, Set.of());
        uses.addAll(pivotSources(workbook));
        return uses;
    }

    private static final Pattern WORKSHEET_SOURCE = Pattern.compile("<(?:\\w+:)?worksheetSource\\b([^>]*)/?>");
    private static final Pattern ATTRIBUTE = Pattern.compile("(\\w+)=\"([^\"]*)\"");

    /** 樞紐分析表的資料來源。 */
    private static List<Use> pivotSources(XSSFWorkbook workbook) {
        List<Use> uses = new ArrayList<>();
        try {
            for (PackagePart part : workbook.getPackage()
                    .getPartsByContentType(XSSFRelation.PIVOT_CACHE_DEFINITION.getContentType())) {
                String xml;
                try (InputStream in = part.getInputStream()) {
                    xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                Matcher m = WORKSHEET_SOURCE.matcher(xml);
                while (m.find()) {
                    Map<String, String> attributes = new HashMap<>();
                    Matcher a = ATTRIBUTE.matcher(m.group(1));
                    while (a.find()) {
                        attributes.put(a.group(1), a.group(2));
                    }
                    Area area = attributes.containsKey("ref") ? LedgerFormulaText.area(attributes.get("ref")) : null;
                    String sheet = attributes.get("sheet");
                    if (area != null && sheet != null) {
                        uses.add(new Use(PIVOT, PIVOT + "（" + sheet + "!" + attributes.get("ref") + "）",
                                unescape(sheet), area.firstRow(), area.lastRow(), false));
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException(e.getClass().getName());
        }
        return uses;
    }

    private static String unescape(String xml) {
        return xml.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    static boolean hasPivotTables(XSSFWorkbook workbook) {
        return !workbook.getPackage().getPartsByContentType(XSSFRelation.PIVOT_TABLE.getContentType()).isEmpty();
    }

    // ---- 整段往下搬（Q4-5）----

    /** 不能搬的一個原因與位置。 */
    record Obstacle(String reason, String location) {
    }

    /**
     * 第 from 列到工作表最後一列能不能往下搬（規格 4.3.1 的三個條件，看底稿原本的內容）。
     *
     * @param last 區域的最後一列 L（from = L + 1）
     * @return 不符合的原因與位置；空的表示可以搬
     */
    static List<Obstacle> obstacles(XSSFSheet sheet, int from, List<Use> uses) {
        String name = sheet.getSheetName();
        List<Obstacle> out = new ArrayList<>();
        for (Row row : sheet) {
            if (row.getRowNum() + 1 < from) {
                continue;
            }
            for (Cell cell : row) {
                if (((XSSFCell) cell).getCTCell().isSetF()) {
                    out.add(new Obstacle("有公式", LedgerFormulaEngine.address(name, cell.getRowIndex() + 1,
                            cell.getColumnIndex() + 1)));
                }
            }
        }
        for (Use use : uses) {
            // 引用到最後一列下面的列也算：搬完之後那些列會有內容
            if (!use.sheet().equalsIgnoreCase(name) || use.lastRow() < from) {
                continue;
            }
            if (use.applied()) {
                out.add(new Obstacle("有" + use.kind(), use.location()));
            } else {
                out.add(new Obstacle("被 " + use.location() + " 引用", use.location()));
            }
        }
        for (CellRangeAddress merged : sheet.getMergedRegions()) {
            if (merged.getFirstRow() + 1 < from && merged.getLastRow() + 1 >= from) {
                out.add(new Obstacle("有合併儲存格跨過第 " + (from - 1) + " 列", name + "!" + merged.formatAsString()));
            }
        }
        for (XSSFHyperlink link : sheet.getHyperlinkList()) {
            if (link.getLastRow() + 1 >= from) {
                out.add(new Obstacle("有超連結", name + "!" + link.getCellRef()));
            }
        }
        for (CellAddress address : sheet.getCellComments().keySet()) {
            if (address.getRow() + 1 >= from) {
                out.add(new Obstacle("有註解", name + "!" + address.formatAsString()));
            }
        }
        XSSFDrawing drawing = sheet.getDrawingPatriarch();
        if (drawing != null) {
            for (XSSFShape shape : drawing.getShapes()) {
                if (shape.getAnchor() instanceof XSSFClientAnchor anchor
                        && Math.max(anchor.getRow1(), anchor.getRow2()) + 1 >= from) {
                    out.add(new Obstacle("有圖片、圖表或圖形", name + " 第 " + (anchor.getRow1() + 1) + " 列的"
                            + (shape.getShapeName() == null ? "圖形" : shape.getShapeName())));
                }
            }
        }
        return out;
    }

    /** 搬的內容在第幾列到第幾列（有值或合併儲存格的列）；沒有內容時是 null。 */
    static int[] contentRows(XSSFSheet sheet, int from) {
        int first = Integer.MAX_VALUE;
        int last = -1;
        for (Row row : sheet) {
            int r = row.getRowNum() + 1;
            if (r < from) {
                continue;
            }
            for (Cell cell : row) {
                if (cell.getCellType() != org.apache.poi.ss.usermodel.CellType.BLANK) {
                    first = Math.min(first, r);
                    last = Math.max(last, r);
                }
            }
        }
        for (CellRangeAddress merged : sheet.getMergedRegions()) {
            if (merged.getFirstRow() + 1 >= from) {
                first = Math.min(first, merged.getFirstRow() + 1);
                last = Math.max(last, merged.getLastRow() + 1);
            }
        }
        return last < 0 ? null : new int[]{first, last};
    }

    /** 第 from 列到最後一列往下移 n 列：值、儲存格格式、合併儲存格、列高照原樣，原來的位置清空。 */
    static void moveDown(XSSFSheet sheet, int from, int n) {
        List<CellRangeAddress> merged = new ArrayList<>();
        List<Integer> remove = new ArrayList<>();
        List<CellRangeAddress> regions = sheet.getMergedRegions();
        for (int i = 0; i < regions.size(); i++) {
            CellRangeAddress region = regions.get(i);
            if (region.getFirstRow() + 1 >= from) {
                merged.add(region);
                remove.add(i);
            }
        }
        if (!remove.isEmpty()) {
            sheet.removeMergedRegions(remove);
        }
        List<XSSFRow> rows = new ArrayList<>();
        for (Row row : sheet) {
            if (row.getRowNum() + 1 >= from) {
                rows.add((XSSFRow) row);
            }
        }
        for (int i = rows.size() - 1; i >= 0; i--) {
            XSSFRow source = rows.get(i);
            XSSFRow target = sheet.createRow(source.getRowNum() + n);
            copyRowFormat(source, target);
            for (Cell cell : source) {
                XSSFCell copy = target.createCell(cell.getColumnIndex());
                String ref = copy.getCTCell().getR();
                copy.getCTCell().set(((XSSFCell) cell).getCTCell().copy());
                copy.getCTCell().setR(ref);
            }
            sheet.removeRow(source);
        }
        for (CellRangeAddress region : merged) {
            sheet.addMergedRegionUnsafe(new CellRangeAddress(region.getFirstRow() + n, region.getLastRow() + n,
                    region.getFirstColumn(), region.getLastColumn()));
        }
    }

    /** 列高與列的格式照 source。 */
    static void copyRowFormat(XSSFRow source, XSSFRow target) {
        CTRow from = source.getCTRow();
        CTRow to = target.getCTRow();
        if (from.isSetHt()) {
            to.setHt(from.getHt());
        } else if (to.isSetHt()) {
            to.unsetHt();
        }
        if (from.isSetCustomHeight()) {
            to.setCustomHeight(from.getCustomHeight());
        } else if (to.isSetCustomHeight()) {
            to.unsetCustomHeight();
        }
        if (from.isSetS()) {
            to.setS(from.getS());
        } else if (to.isSetS()) {
            to.unsetS();
        }
        if (from.isSetCustomFormat()) {
            to.setCustomFormat(from.getCustomFormat());
        } else if (to.isSetCustomFormat()) {
            to.unsetCustomFormat();
        }
        if (from.isSetHidden()) {
            to.setHidden(from.getHidden());
        } else if (to.isSetHidden()) {
            to.unsetHidden();
        }
        if (from.isSetOutlineLevel()) {
            to.setOutlineLevel(from.getOutlineLevel());
        } else if (to.isSetOutlineLevel()) {
            to.unsetOutlineLevel();
        }
        if (from.isSetCollapsed()) {
            to.setCollapsed(from.getCollapsed());
        } else if (to.isSetCollapsed()) {
            to.unsetCollapsed();
        }
    }

    // ---- 新的列 ----

    /** 共用公式展開成一般公式（規格 4.3.1）。 */
    static void expandSharedFormulas(XSSFWorkbook workbook) {
        for (int s = 0; s < workbook.getNumberOfSheets(); s++) {
            Map<Long, String[]> masters = new HashMap<>();
            for (Row row : workbook.getSheetAt(s)) {
                for (Cell cell : row) {
                    CTCellFormula f = ((XSSFCell) cell).getCTCell().getF();
                    if (f == null || f.getT() != STCellFormulaType.SHARED) {
                        continue;
                    }
                    long si = f.getSi();
                    String text = f.getStringValue();
                    if (text != null && !text.isBlank()) {
                        masters.put(si, new String[]{text, String.valueOf(cell.getRowIndex()),
                                String.valueOf(cell.getColumnIndex())});
                    } else {
                        String[] master = masters.get(si);
                        if (master == null) {
                            continue;
                        }
                        text = LedgerFormulaText.shift(master[0], cell.getRowIndex() - Integer.parseInt(master[1]),
                                cell.getColumnIndex() - Integer.parseInt(master[2]));
                    }
                    f.unsetT();
                    if (f.isSetSi()) {
                        f.unsetSi();
                    }
                    if (f.isSetRef()) {
                        f.unsetRef();
                    }
                    f.setStringValue(text);
                }
            }
        }
    }

    /**
     * 第 target 列照 source 列：區域的欄（first～last）的儲存格格式、列高；source 有公式的欄寫入 formula 算出的公式文字。
     *
     * @param formula 來源的公式文字 → 新的公式文字；回傳 null 表示這一欄不放公式
     */
    static void copyRow(XSSFSheet sheet, int source, int target, int firstCol, int lastCol,
                        java.util.function.BiFunction<Integer, String, String> formula) {
        XSSFRow from = sheet.getRow(source - 1);
        XSSFRow to = sheet.getRow(target - 1);
        if (to == null) {
            to = sheet.createRow(target - 1);
        }
        if (from != null) {
            copyRowFormat(from, to);
        }
        for (int c = firstCol; c <= lastCol; c++) {
            XSSFCell origin = from == null ? null : from.getCell(c - 1);
            XSSFCell cell = to.getCell(c - 1);
            if (origin == null) {
                if (cell != null) {
                    cell.setCellStyle(null);
                }
                continue;
            }
            if (cell == null) {
                cell = to.createCell(c - 1);
            }
            cell.setCellStyle(origin.getCellStyle());
            CTCellFormula f = origin.getCTCell().getF();
            String text = f == null || f.getStringValue() == null ? null : formula.apply(c, f.getStringValue());
            if (text != null) {
                setFormula(cell, text, f.isSetT() && f.getT() == STCellFormulaType.ARRAY);
            }
        }
    }

    /** 寫公式文字（不經過 POI 的公式解析，原樣保留）；存檔結果之後再寫。 */
    static void setFormula(XSSFCell cell, String text, boolean array) {
        CTCellFormula f = cell.getCTCell().isSetF() ? cell.getCTCell().getF() : cell.getCTCell().addNewF();
        f.setStringValue(text);
        if (array) {
            f.setT(STCellFormulaType.ARRAY);
            f.setRef(new CellReference(cell).formatAsString(false));
        }
    }

    /** 公式文字（沒有公式時是 null）。 */
    static String formulaText(XSSFSheet sheet, int row, int col) {
        XSSFRow r = sheet.getRow(row - 1);
        XSSFCell cell = r == null ? null : r.getCell(col - 1);
        if (cell == null || !cell.getCTCell().isSetF()) {
            return null;
        }
        return cell.getCTCell().getF().getStringValue();
    }

    /** 一列在 firstCol～lastCol 有沒有值或公式（空字串不算）。 */
    static boolean hasContent(XSSFSheet sheet, int row, int firstCol, int lastCol) {
        XSSFRow r = sheet.getRow(row - 1);
        if (r == null) {
            return false;
        }
        for (int c = firstCol; c <= lastCol; c++) {
            XSSFCell cell = r.getCell(c - 1);
            if (cell == null) {
                continue;
            }
            if (cell.getCTCell().isSetF()) {
                return true;
            }
            switch (cell.getCellType()) {
                case BLANK -> {
                    // 只有格式
                }
                case STRING -> {
                    if (!cell.getStringCellValue().isEmpty()) {
                        return true;
                    }
                }
                default -> {
                    return true;
                }
            }
        }
        return false;
    }

    /** 這一列在 firstCol～lastCol 有沒有合併儲存格。 */
    static boolean merged(XSSFSheet sheet, int row, int firstCol, int lastCol) {
        for (CellRangeAddress region : sheet.getMergedRegions()) {
            if (region.getFirstRow() + 1 <= row && region.getLastRow() + 1 >= row
                    && region.getFirstColumn() + 1 <= lastCol && region.getLastColumn() + 1 >= firstCol) {
                return true;
            }
        }
        return false;
    }

    /** 這一列在 firstCol～lastCol 是否屬於 own 以外的表格。 */
    static boolean otherTable(XSSFSheet sheet, int row, int firstCol, int lastCol, XSSFTable own) {
        for (XSSFTable table : sheet.getTables()) {
            if (table == own) {
                continue;
            }
            Area area = LedgerFormulaText.area(table.getCTTable().getRef());
            if (area != null && area.firstRow() <= row && area.lastRow() >= row && area.firstCol() <= lastCol
                    && area.lastCol() >= firstCol) {
                return true;
            }
        }
        return false;
    }

    /** 從 headerRow（1 開始）開始的表格；沒有時是 null。 */
    static XSSFTable tableAt(XSSFSheet sheet, int headerRow) {
        for (XSSFTable table : sheet.getTables()) {
            Area area = LedgerFormulaText.area(table.getCTTable().getRef());
            if (area != null && area.firstRow() == headerRow) {
                return table;
            }
        }
        return null;
    }

    static Set<String> set(String... values) {
        return new HashSet<>(List.of(values));
    }
}
