package idv.anlick.stock.service;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * 把報表資料累積寫進 .xlsx：每個工作表第一欄是「日期」，同一天重跑時先刪掉當天的列再寫入，
 * 其他日期的列保留，所以檔案會一天天累積成可篩選、可做樞紐分析的歷史資料。
 *
 * 也可以用 {@link #update} 直接附加或修改資料列（例如訊號紀錄事後補上報酬）。
 *
 * <p>先寫到暫存檔再取代原檔；原檔被 Excel 鎖住而無法取代時，改存成「檔名-日期.xlsx」，資料不會遺失。
 * 同一天之後再寫入時會從那個檔案接著寫，寫回原檔成功後刪掉它。
 */
@Component
public class ExcelReportWriter {

    private static final Logger log = LoggerFactory.getLogger(ExcelReportWriter.class);

    public enum Type {
        TEXT(null),
        DATE("yyyy-mm-dd"),
        DATETIME("yyyy-mm-dd hh:mm"),
        INTEGER("0"),
        DECIMAL("0.00"),
        DECIMAL1("0.0"),
        DECIMAL4("0.0000"),
        PERCENT("0.00%"),
        WHOLE_PERCENT("0%"),
        AMOUNT("#,##0"),
        MONEY("#,##0.00");

        private final String format;

        Type(String format) {
            this.format = format;
        }
    }

    public record Column(String header, Type type, int width) {

        public Column(String header, Type type) {
            this(header, type, type == Type.TEXT ? 12 : 13);
        }
    }

    /**
     * 標示某些資料列：第 column 欄有值（非空白）的列，表格範圍內的儲存格整列塗上 rgb 底色。
     * 依資料判斷而不是記住格式，所以每次重建工作表時，過去日期的列也會保留底色。
     *
     * @param rgb 六位十六進位色碼，例如 "92D050"
     */
    public record Highlight(int column, String rgb) {

        boolean marks(List<Object> values) {
            Object value = column < values.size() ? values.get(column) : null;
            return value != null && !value.toString().isBlank();
        }
    }

    /**
     * @param rows      每列的值依欄位順序：String、LocalDate、LocalDateTime、Number 或 null；第一欄必須是當天日期
     * @param highlight 要塗底色的列；不需要時為 null
     */
    public record SheetData(String name, List<Column> columns, List<List<Object>> rows, Highlight highlight) {

        public SheetData(String name, List<Column> columns, List<List<Object>> rows) {
            this(name, columns, rows, null);
        }
    }

    /**
     * 對一個工作表的整批資料做轉換：transform 拿到目前所有資料列（不含標題，可修改），回傳要寫回的資料列。
     * 讀回的值：日期為 LocalDate、日期時間為 LocalDateTime、數字為 Double、文字為 String。
     */
    public record SheetUpdate(String name, List<Column> columns,
                              UnaryOperator<List<List<Object>>> transform, Highlight highlight) {

        public SheetUpdate(String name, List<Column> columns, UnaryOperator<List<List<Object>>> transform) {
            this(name, columns, transform, null);
        }
    }

    /** 以 key（日期）取代每個工作表中同一天的列，回傳實際寫入的檔案。 */
    public Path write(Path file, LocalDate key, List<SheetData> sheets) throws IOException {
        List<SheetUpdate> updates = new ArrayList<>();
        for (SheetData data : sheets) {
            updates.add(new SheetUpdate(data.name(), data.columns(), existing -> {
                List<List<Object>> rows = new ArrayList<>(existing.stream()
                        .filter(row -> !key.equals(row.get(0)))
                        .toList());
                rows.addAll(data.rows());
                return rows;
            }, data.highlight()));
        }
        return update(file, key, updates);
    }

    /**
     * 讀出每個工作表的既有資料、套用轉換後寫回。
     *
     * @param fallbackKey 原檔無法取代時，改存檔名中的日期
     */
    public synchronized Path update(Path file, LocalDate fallbackKey, List<SheetUpdate> updates)
            throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        // 同一天稍早原檔被鎖住而改存的檔案比較新時，從它接著寫，避免那幾筆資料遺失
        Path fallback = fallbackPath(file, fallbackKey);
        Path source = Files.exists(fallback) && (!Files.exists(file)
                || Files.getLastModifiedTime(fallback).compareTo(Files.getLastModifiedTime(file)) > 0)
                ? fallback : file;
        Path written;
        try (Workbook workbook = Files.exists(source)
                ? new XSSFWorkbook(new ByteArrayInputStream(Files.readAllBytes(source)))
                : new XSSFWorkbook()) {
            Map<Type, CellStyle> styles = styles(workbook);
            for (SheetUpdate update : updates) {
                List<List<Object>> rows = update.transform()
                        .apply(readRows(workbook.getSheet(update.name()), update.columns()));
                rebuild(workbook, new SheetData(update.name(), update.columns(), rows, update.highlight()), styles);
            }
            written = save(workbook, file, fallback);
        }
        if (written.equals(file) && source.equals(fallback)) {
            Files.deleteIfExists(fallback);
            log.info("Merged {} back into {}", fallback.getFileName(), file.getFileName());
        }
        return written;
    }

    /**
     * 讀出檔案中指定工作表的資料列（不含標題；第一欄空白的列略過），依標題對應欄位，讀回的型別同 {@link SheetUpdate}。
     * 工作表不存在時為空清單。
     *
     * @param sheets 工作表名稱 → 欄位
     * @return 工作表名稱 → 資料列
     */
    public static Map<String, List<List<Object>>> read(Path file, Map<String, List<Column>> sheets)
            throws IOException {
        try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(Files.readAllBytes(file)))) {
            Map<String, List<List<Object>>> result = new HashMap<>();
            sheets.forEach((name, columns) -> result.put(name, readRows(workbook.getSheet(name), columns)));
            return result;
        }
    }

    private static Path fallbackPath(Path file, LocalDate key) {
        String name = file.getFileName().toString().replaceFirst("\\.xlsx$", "");
        return file.resolveSibling(name + "-" + key + ".xlsx");
    }

    /**
     * 讀出既有工作表的所有資料列（第一欄空白的列略過）。依標題對應欄位，
     * 所以欄位可以插入或調整順序：舊檔沒有的新欄位讀成 null（改標題名稱等同新欄位）。
     */
    private static List<List<Object>> readRows(Sheet sheet, List<Column> columns) {
        List<List<Object>> rows = new ArrayList<>();
        if (sheet == null) {
            return rows;
        }
        int[] source = sourceColumns(sheet.getRow(0), columns);
        for (int r = 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            List<Object> values = new ArrayList<>();
            for (int c = 0; c < columns.size(); c++) {
                values.add(source[c] < 0 ? null : read(row.getCell(source[c]), columns.get(c).type()));
            }
            if (values.get(0) == null) {
                continue;
            }
            rows.add(values);
        }
        return rows;
    }

    /** 每個欄位在既有工作表中的欄號（找不到為 −1）；沒有標題列時照欄位順序。 */
    private static int[] sourceColumns(Row header, List<Column> columns) {
        int[] source = new int[columns.size()];
        Map<String, Integer> byHeader = new HashMap<>();
        if (header != null) {
            for (Cell cell : header) {
                if (cell.getCellType() == CellType.STRING) {
                    byHeader.putIfAbsent(cell.getStringCellValue(), cell.getColumnIndex());
                }
            }
        }
        for (int c = 0; c < columns.size(); c++) {
            source[c] = byHeader.isEmpty() ? c : byHeader.getOrDefault(columns.get(c).header(), -1);
        }
        return source;
    }

    private static Object read(Cell cell, Type type) {
        if (cell == null || cell.getCellType() == CellType.BLANK) {
            return null;
        }
        if (cell.getCellType() == CellType.NUMERIC) {
            if (type == Type.DATE || type == Type.DATETIME || DateUtil.isCellDateFormatted(cell)) {
                LocalDateTime value = cell.getLocalDateTimeCellValue();
                return type == Type.DATETIME ? value : value.toLocalDate();
            }
            return cell.getNumericCellValue();
        }
        if (cell.getCellType() == CellType.BOOLEAN) {
            return String.valueOf(cell.getBooleanCellValue());
        }
        String text = cell.getCellType() == CellType.STRING ? cell.getStringCellValue() : cell.toString();
        if (type == Type.DATE && !text.isBlank()) {
            try {
                return LocalDate.parse(text.strip());
            } catch (RuntimeException e) {
                return text;
            }
        }
        return text;
    }

    private static void rebuild(Workbook workbook, SheetData data, Map<Type, CellStyle> styles) {
        List<List<Object>> rows = data.rows();
        int index = workbook.getSheetIndex(data.name());
        if (index >= 0) {
            workbook.removeSheetAt(index);
        }
        Sheet sheet = workbook.createSheet(data.name());
        if (index >= 0) {
            workbook.setSheetOrder(data.name(), index);
        }

        Row header = sheet.createRow(0);
        List<Column> columns = data.columns();
        for (int c = 0; c < columns.size(); c++) {
            Cell cell = header.createCell(c);
            cell.setCellValue(columns.get(c).header());
            cell.setCellStyle(styles.get(null));
            sheet.setColumnWidth(c, columns.get(c).width() * 256);
        }
        Highlight highlight = data.highlight();
        Map<Type, CellStyle> filled = new EnumMap<>(Type.class);
        for (int r = 0; r < rows.size(); r++) {
            Row row = sheet.createRow(r + 1);
            List<Object> values = rows.get(r);
            boolean marked = highlight != null && highlight.marks(values);
            for (int c = 0; c < columns.size(); c++) {
                Type type = columns.get(c).type();
                Cell cell = write(row, c, c < values.size() ? values.get(c) : null, type, styles);
                if (marked) {
                    // 空白的儲存格也塗，整列看起來才連貫
                    (cell == null ? row.createCell(c) : cell).setCellStyle(filled.computeIfAbsent(type,
                            t -> fillStyle(workbook, styles.get(t), highlight.rgb())));
                }
            }
        }
        sheet.createFreezePane(1, 1);
        sheet.setAutoFilter(new CellRangeAddress(0, Math.max(rows.size(), 1), 0, columns.size() - 1));
    }

    /** @return 寫入的儲存格；value 為 null 時不建立儲存格，回傳 null */
    private static Cell write(Row row, int column, Object value, Type type, Map<Type, CellStyle> styles) {
        if (value == null) {
            return null;
        }
        Cell cell = row.createCell(column);
        if (value instanceof LocalDateTime dateTime) {
            cell.setCellValue(dateTime);
        } else if (value instanceof LocalDate date) {
            cell.setCellValue(date);
        } else if (value instanceof BigDecimal decimal) {
            cell.setCellValue(decimal.doubleValue());
        } else if (value instanceof Number number) {
            cell.setCellValue(number.doubleValue());
        } else {
            cell.setCellValue(value.toString());
            return cell;
        }
        CellStyle style = styles.get(type);
        if (style != null) {
            cell.setCellStyle(style);
        }
        return cell;
    }

    /** 與 base（可為 null）相同的數字格式，加上實心底色。 */
    private static CellStyle fillStyle(Workbook workbook, CellStyle base, String rgb) {
        XSSFCellStyle style = (XSSFCellStyle) workbook.createCellStyle();
        if (base != null) {
            style.cloneStyleFrom(base);
        }
        style.setFillForegroundColor(new XSSFColor(HexFormat.of().parseHex(rgb), null));
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        return style;
    }

    /** key 為 null 的樣式是標題列。 */
    private static Map<Type, CellStyle> styles(Workbook workbook) {
        Map<Type, CellStyle> styles = new HashMap<>();
        for (Type type : Type.values()) {
            if (type.format == null) {
                continue;
            }
            CellStyle style = workbook.createCellStyle();
            style.setDataFormat(workbook.createDataFormat().getFormat(type.format));
            styles.put(type, style);
        }
        CellStyle header = workbook.createCellStyle();
        Font bold = workbook.createFont();
        bold.setBold(true);
        header.setFont(bold);
        styles.put(null, header);
        return styles;
    }

    private static Path save(Workbook workbook, Path file, Path fallback) throws IOException {
        Path temp = Files.createTempFile(file.toAbsolutePath().getParent(), ".report-", ".xlsx.tmp");
        try {
            try (OutputStream output = Files.newOutputStream(temp)) {
                workbook.write(output);
            }
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                return file;
            } catch (IOException e) {
                Files.move(temp, fallback, StandardCopyOption.REPLACE_EXISTING);
                log.warn("Cannot replace {} (is it open in Excel?); saved to {} instead: {}",
                        file, fallback, e.getMessage());
                return fallback;
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
