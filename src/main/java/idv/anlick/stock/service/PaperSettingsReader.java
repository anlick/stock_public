package idv.anlick.stock.service;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 讀 paper-trading-settings.xlsx（模擬交易的規則，程式只讀不寫）。
 *
 * <p>讀工作表「設定」，沒有就讀第一個工作表。標題列是「項目｜第一組｜第二組｜說明」，
 * 依標題名稱找欄、依「項目」欄的名稱找列，所以列的順序可以調整；找不到的項目當作空白。
 *
 * <p>百分比可以是百分比格式的數值（0.035）或文字「3.5%」；數值 &gt; 1 視為輸入錯誤（填 7 不會被當成 7%）。
 * 任何一條驗證不成立，那一組的設定就是無效的（{@link Parsed#error()} 說明原因），另一組不受影響。
 */
public final class PaperSettingsReader {

    public static final String SHEET = "設定";
    static final String ITEM_HEADER = "項目";
    static final String NOTE_HEADER = "說明";

    public static final String TAKE_PROFIT_PERCENT = "停利 %";
    public static final String TAKE_PROFIT_ATR = "停利 ×ATR";
    public static final String STOP_PERCENT = "停損 %";
    public static final String STOP_ATR = "停損 ×ATR";
    public static final String POSITION_SIZE = "每筆占淨值";
    public static final String MAX_POSITION = "單檔上限";
    public static final String MAX_HOLDINGS = "最多檔數";
    public static final String MIN_STRENGTH = "最低強度";
    public static final String SOURCES = "訊號來源";
    public static final String COOLDOWN = "賣出後不買（交易日）";
    public static final String EARNINGS = "財報前不買（天）";
    public static final String TIME_STOP = "時間停損（天）";
    public static final String FEE_RATE = "手續費率";

    /** 設定檔的項目，依預設檔的順序。 */
    public static final List<String> ITEMS = List.of(TAKE_PROFIT_PERCENT, TAKE_PROFIT_ATR, STOP_PERCENT, STOP_ATR,
            POSITION_SIZE, MAX_POSITION, MAX_HOLDINGS, MIN_STRENGTH, SOURCES, COOLDOWN, EARNINGS, TIME_STOP,
            FEE_RATE);

    private PaperSettingsReader() {
    }

    /**
     * 一組的解析結果：有效時 settings 不是 null；無效時 error 說明原因，例如「停利 % 與停利 ×ATR 都有填」。
     */
    public record Parsed(PaperSettings settings, String error) {

        public boolean valid() {
            return settings != null;
        }
    }

    /**
     * @param warnings 不影響有效性的提醒：不認得的訊號來源、多出的欄位
     */
    public record Result(Map<PaperGroup, Parsed> groups, List<String> warnings) {
    }

    /** @throws IOException 讀不到檔案（不存在、Calc 正在存檔）時 */
    public static Result read(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            return parse(workbook);
        }
    }

    static Result parse(Workbook workbook) {
        List<String> warnings = new ArrayList<>();
        Sheet sheet = workbook.getSheet(SHEET);
        if (sheet == null && workbook.getNumberOfSheets() > 0) {
            sheet = workbook.getSheetAt(0);
        }
        Row header = sheet == null ? null : headerRow(sheet);
        if (header == null) {
            return allInvalid("找不到標題列「項目｜第一組｜第二組｜說明」", warnings);
        }

        int itemColumn = -1;
        Map<PaperGroup, Integer> groupColumns = new EnumMap<>(PaperGroup.class);
        for (Cell cell : header) {
            Object value = value(cell);
            if (value == null) {
                continue;
            }
            String text = value.toString().strip();
            PaperGroup group = PaperGroup.ofLabel(text);
            if (ITEM_HEADER.equals(text)) {
                itemColumn = cell.getColumnIndex();
            } else if (group != null) {
                groupColumns.putIfAbsent(group, cell.getColumnIndex());
            } else if (!NOTE_HEADER.equals(text)) {
                warnings.add("設定檔多出的欄位「" + text + "」會被忽略（只有第一組、第二組）");
            }
        }

        Map<String, Row> rows = new HashMap<>();
        for (int r = header.getRowNum() + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            Object item = row == null ? null : value(row.getCell(itemColumn));
            if (item != null) {
                rows.putIfAbsent(normalizeItem(item.toString()), row);
            }
        }

        Map<PaperGroup, Parsed> groups = new EnumMap<>(PaperGroup.class);
        for (PaperGroup group : PaperGroup.values()) {
            Integer column = groupColumns.get(group);
            if (column == null) {
                groups.put(group, new Parsed(null, "找不到「" + group.label() + "」欄"));
                continue;
            }
            Map<String, Object> values = new HashMap<>();
            for (String item : ITEMS) {
                Row row = rows.get(normalizeItem(item));
                Object value = row == null ? null : value(row.getCell(column));
                if (value != null) {
                    values.put(item, value);
                }
            }
            groups.put(group, parseGroup(group, values, warnings));
        }
        return new Result(groups, List.copyOf(warnings));
    }

    /** 一組的值（項目 → 數值 BigDecimal 或文字 String；空白的項目不在 map 裡）。 */
    static Parsed parseGroup(PaperGroup group, Map<String, Object> values, List<String> warnings) {
        List<String> errors = new ArrayList<>();
        BigDecimal takeProfitPercent = percent(values.get(TAKE_PROFIT_PERCENT), TAKE_PROFIT_PERCENT, errors);
        BigDecimal takeProfitAtr = number(values.get(TAKE_PROFIT_ATR), TAKE_PROFIT_ATR, errors);
        BigDecimal stopPercent = percent(values.get(STOP_PERCENT), STOP_PERCENT, errors);
        BigDecimal stopAtr = number(values.get(STOP_ATR), STOP_ATR, errors);
        BigDecimal positionSize = percent(values.get(POSITION_SIZE), POSITION_SIZE, errors);
        BigDecimal maxPosition = percent(values.get(MAX_POSITION), MAX_POSITION, errors);
        Integer maxHoldings = integer(values.get(MAX_HOLDINGS), MAX_HOLDINGS, errors);
        Integer minStrength = integer(values.get(MIN_STRENGTH), MIN_STRENGTH, errors);
        Integer cooldown = integer(values.get(COOLDOWN), COOLDOWN, errors);
        Integer earnings = integer(values.get(EARNINGS), EARNINGS, errors);
        Integer timeStop = integer(values.get(TIME_STOP), TIME_STOP, errors);
        BigDecimal feeRate = percent(values.get(FEE_RATE), FEE_RATE, errors);
        List<String> sources = sources(values.get(SOURCES), group, warnings);
        if (!errors.isEmpty()) {
            return new Parsed(null, String.join("；", errors));
        }

        pair("停利", takeProfitPercent, takeProfitAtr, errors);
        pair("停損", stopPercent, stopAtr, errors);
        if (stopPercent != null && stopPercent.compareTo(BigDecimal.ONE) >= 0) {
            errors.add("停損 % 要小於 100%");
        }
        if (positionSize == null || maxPosition == null) {
            errors.add("每筆占淨值、單檔上限都要填");
        } else if (positionSize.signum() <= 0 || positionSize.compareTo(maxPosition) > 0
                || maxPosition.compareTo(BigDecimal.ONE) > 0) {
            errors.add("要符合 0 < 每筆占淨值 ≤ 單檔上限 ≤ 100%");
        }
        if (maxHoldings == null || maxHoldings < 1) {
            errors.add("最多檔數要是 ≥ 1 的整數");
        }
        if (minStrength == null || minStrength < 1 || minStrength > 3) {
            errors.add("最低強度要是 1～3 的整數");
        }
        if (cooldown == null || cooldown < 0) {
            errors.add(COOLDOWN + "要是 ≥ 0 的整數");
        }
        if (earnings == null || earnings < 0) {
            errors.add(EARNINGS + "要是 ≥ 0 的整數");
        }
        if (timeStop == null || timeStop < 1) {
            errors.add(TIME_STOP + "要是 ≥ 1 的整數");
        }
        if (feeRate == null || feeRate.signum() < 0) {
            errors.add("手續費率要 ≥ 0");
        }
        if (sources.isEmpty()) {
            errors.add("訊號來源沒有認得的名稱（可填：" + String.join("、", PaperSettings.KNOWN_SOURCES) + "）");
        }
        if (!errors.isEmpty()) {
            return new Parsed(null, String.join("；", errors));
        }
        return new Parsed(new PaperSettings(takeProfitPercent, takeProfitAtr, stopPercent, stopAtr,
                positionSize, maxPosition, maxHoldings, minStrength, sources,
                cooldown, earnings, timeStop, feeRate), null);
    }

    private static void pair(String name, BigDecimal percent, BigDecimal atr, List<String> errors) {
        if (percent != null && atr != null) {
            errors.add(name + " % 與" + name + " ×ATR 都有填");
        } else if (percent == null && atr == null) {
            errors.add(name + " % 與" + name + " ×ATR 都沒填");
        } else if ((percent != null ? percent : atr).signum() <= 0) {
            errors.add(name + (percent != null ? " %" : " ×ATR") + " 要大於 0");
        }
    }

    private static Row headerRow(Sheet sheet) {
        for (Row row : sheet) {
            for (Cell cell : row) {
                Object value = value(cell);
                if (value != null && ITEM_HEADER.equals(value.toString().strip())) {
                    return row;
                }
            }
        }
        return null;
    }

    private static Result allInvalid(String error, List<String> warnings) {
        Map<PaperGroup, Parsed> groups = new EnumMap<>(PaperGroup.class);
        for (PaperGroup group : PaperGroup.values()) {
            groups.put(group, new Parsed(null, error));
        }
        return new Result(groups, List.copyOf(warnings));
    }

    /** 比對項目名稱時忽略空白、全形 / 半形括號與 x / × 的差別。 */
    static String normalizeItem(String item) {
        return item.replaceAll("[\\s\\u3000]+", "")
                .replace('(', '（').replace(')', '）')
                .replaceAll("(?i)[x*＊]ATR", "×ATR")
                .replace('％', '%');
    }

    /** 數值（含公式的快取值）→ BigDecimal；文字 → 去掉頭尾空白的 String；空白 → null。 */
    private static Object value(Cell cell) {
        if (cell == null) {
            return null;
        }
        CellType type = cell.getCellType() == CellType.FORMULA
                ? cell.getCachedFormulaResultType() : cell.getCellType();
        return switch (type) {
            case NUMERIC -> BigDecimal.valueOf(cell.getNumericCellValue());
            case STRING -> {
                String text = cell.getStringCellValue().strip();
                yield text.isEmpty() ? null : text;
            }
            case BOOLEAN -> String.valueOf(cell.getBooleanCellValue());
            default -> null;
        };
    }

    /** 百分比：數值 0.035 或文字「3.5%」都是 0.035；超過 1（100%）視為輸入錯誤。 */
    static BigDecimal percent(Object raw, String item, List<String> errors) {
        if (raw == null) {
            return null;
        }
        BigDecimal value;
        String shown;
        if (raw instanceof BigDecimal number) {
            value = number;
            shown = PaperSettings.plain(number);
        } else {
            String text = raw.toString().replace('％', '%').strip();
            shown = text;
            boolean percentSign = text.endsWith("%");
            try {
                value = new BigDecimal(percentSign ? text.substring(0, text.length() - 1).strip() : text);
            } catch (NumberFormatException e) {
                errors.add(item + " 不是數字（" + text + "）");
                return null;
            }
            if (percentSign) {
                value = value.movePointLeft(2);
            }
        }
        if (value.compareTo(BigDecimal.ONE) > 0) {
            errors.add(item + " 填了 " + shown + "，超過 100%（7% 要填 7% 或 0.07）");
            return null;
        }
        return value;
    }

    private static BigDecimal number(Object raw, String item, List<String> errors) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof BigDecimal number) {
            return number;
        }
        try {
            return new BigDecimal(raw.toString().strip());
        } catch (NumberFormatException e) {
            errors.add(item + " 不是數字（" + raw + "）");
            return null;
        }
    }

    private static Integer integer(Object raw, String item, List<String> errors) {
        BigDecimal number = number(raw, item, errors);
        if (number == null) {
            return null;
        }
        try {
            return number.intValueExact();
        } catch (ArithmeticException e) {
            errors.add(item + " 要是整數（" + PaperSettings.plain(number) + "）");
            return null;
        }
    }

    /** 用「、」或「,」分隔；不認得的名稱略過並加一則警告。 */
    static List<String> sources(Object raw, PaperGroup group, List<String> warnings) {
        if (raw == null) {
            return List.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String token : raw.toString().split("[、,，]")) {
            String name = token.strip();
            if (name.isEmpty()) {
                continue;
            }
            String known = PaperSettings.KNOWN_SOURCES.stream()
                    .filter(source -> compact(source).equals(compact(name)))
                    .findFirst()
                    .orElse(null);
            if (known == null) {
                warnings.add(group.label() + "的訊號來源「" + name + "」不認得，已略過");
            } else {
                result.add(known);
            }
        }
        return List.copyOf(result);
    }

    private static String compact(String text) {
        return text.replaceAll("[\\s\\u3000]+", "").toLowerCase(Locale.ROOT);
    }
}
