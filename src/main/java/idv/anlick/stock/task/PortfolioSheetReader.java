package idv.anlick.stock.task;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFTable;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 讀取 portfolio-now.xlsx：
 * <ul>
 *   <li>Holdings：Ticker、持有股數、平均成本 (USD)（皆依標題列欄名定位；公式讀 Calc 存檔時的計算結果）</li>
 *   <li>Settings：股票清單的 Ticker</li>
 *   <li>Dashboard：美元總資產（模擬交易開戶用，見 {@link #readTotalAssetsUsd}）；現金餘額 (USD)
 *       （並行期和網頁帳本比對用，見 {@link #readForComparison}）</li>
 * </ul>
 * 先整份讀進記憶體再解析，縮短佔用檔案的時間，避免干擾 Calc 存檔。
 */
final class PortfolioSheetReader {

    private static final String HOLDINGS_SHEET = "Holdings";
    private static final String DASHBOARD_SHEET = "Dashboard";
    static final String TOTAL_ASSETS_USD = "總資產 (USD)";
    static final String CASH_USD = "現金餘額 (USD)";
    private static final String SETTINGS_SHEET = "Settings";
    private static final String TICKER_HEADER = "Ticker";
    private static final String SHARES_HEADER = "持有股數";
    private static final String AVERAGE_COST_PREFIX = "平均成本";
    private static final int MAX_ROWS = 60;
    private static final Pattern TICKER_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9.\\-]{0,9}");

    private PortfolioSheetReader() {
    }

    static PortfolioSheet read(Path portfolioFile) throws IOException {
        byte[] bytes = Files.readAllBytes(portfolioFile);
        DataFormatter formatter = new DataFormatter();
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            return new PortfolioSheet(
                    readHoldings(workbook.getSheet(HOLDINGS_SHEET), formatter),
                    readSettingsTickers(workbook.getSheet(SETTINGS_SHEET), formatter));
        }
    }

    /**
     * Dashboard 的美元總資產：找文字完全等於「總資產 (USD)」的標籤儲存格，取它正下方那一格的數值
     * （公式讀 Calc 存檔時的快取值）。不用部分比對，所以不會抓到「總資產 (TWD)」。
     *
     * @throws IOException 檔案讀不到、找不到標籤、標籤下方不是數值，或數值 ≤ 0；訊息說明原因
     */
    static BigDecimal readTotalAssetsUsd(Path portfolioFile) throws IOException {
        byte[] bytes = Files.readAllBytes(portfolioFile);
        DataFormatter formatter = new DataFormatter();
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            XSSFSheet sheet = workbook.getSheet(DASHBOARD_SHEET);
            if (sheet == null) {
                throw new IOException("Sheet not found: " + DASHBOARD_SHEET);
            }
            for (Row row : sheet) {
                for (Cell cell : row) {
                    if (!TOTAL_ASSETS_USD.equals(text(cell, formatter))) {
                        continue;
                    }
                    Row below = sheet.getRow(row.getRowNum() + 1);
                    Cell value = below == null ? null : below.getCell(cell.getColumnIndex());
                    BigDecimal total = numericValue(value);
                    if (total == null) {
                        throw new IOException("The cell below '" + TOTAL_ASSETS_USD + "' is not a number");
                    }
                    if (total.signum() <= 0) {
                        throw new IOException("'" + TOTAL_ASSETS_USD + "' is not positive: " + total);
                    }
                    return total;
                }
            }
            throw new IOException("Cannot find label '" + TOTAL_ASSETS_USD + "' in sheet " + DASHBOARD_SHEET);
        }
    }

    /**
     * 並行期的比對用（規格階段 4 第 3.1 節）：Holdings、Settings 股票清單（同 {@link #read}）與 Dashboard 的
     * 「現金餘額 (USD)」（找法同 {@link #readTotalAssetsUsd}，可以是 0 或負數）。整份讀進記憶體一次再解析。
     *
     * @throws NotWorkbookException 檔案不是 xlsx 活頁簿或已經損壞
     * @throws LayoutException      缺工作表、表頭，找不到「現金餘額 (USD)」或下方不是數字（訊息不含金額）
     * @throws IOException          檔案讀不到（不存在、被鎖住）
     */
    static Comparison readForComparison(Path portfolioFile) throws IOException {
        byte[] bytes = Files.readAllBytes(portfolioFile);
        XSSFWorkbook workbook;
        try {
            workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes));
        } catch (IOException | RuntimeException e) {
            throw new NotWorkbookException(e.getClass().getSimpleName());
        }
        DataFormatter formatter = new DataFormatter();
        try (workbook) {
            PortfolioSheet sheet;
            try {
                sheet = new PortfolioSheet(
                        readHoldings(workbook.getSheet(HOLDINGS_SHEET), formatter),
                        readSettingsTickers(workbook.getSheet(SETTINGS_SHEET), formatter));
            } catch (IOException e) {
                throw new LayoutException(e.getMessage());
            }
            return new Comparison(sheet, readCashUsd(workbook, formatter));
        }
    }

    private static BigDecimal readCashUsd(XSSFWorkbook workbook, DataFormatter formatter) throws LayoutException {
        XSSFSheet sheet = workbook.getSheet(DASHBOARD_SHEET);
        if (sheet == null) {
            throw new LayoutException("Sheet not found: " + DASHBOARD_SHEET);
        }
        for (Row row : sheet) {
            for (Cell cell : row) {
                if (!CASH_USD.equals(text(cell, formatter))) {
                    continue;
                }
                Row below = sheet.getRow(row.getRowNum() + 1);
                BigDecimal cash = numericValue(below == null ? null : below.getCell(cell.getColumnIndex()));
                if (cash == null) {
                    throw new LayoutException(DASHBOARD_SHEET + " 的「" + CASH_USD + "」下方不是數字");
                }
                return cash;
            }
        }
        throw new LayoutException(DASHBOARD_SHEET + " 找不到「" + CASH_USD + "」");
    }

    /** 檔案不是 xlsx 活頁簿或已經損壞；訊息只有例外的類別。 */
    static final class NotWorkbookException extends IOException {
        NotWorkbookException(String message) {
            super(message);
        }
    }

    /** 缺工作表、表頭或標籤；訊息不含儲存格內容。 */
    static final class LayoutException extends IOException {
        LayoutException(String message) {
            super(message);
        }
    }

    /** 數值或公式快取的數值；文字、空白都回 null。 */
    private static BigDecimal numericValue(Cell cell) {
        if (cell == null) {
            return null;
        }
        CellType type = cell.getCellType() == CellType.FORMULA
                ? cell.getCachedFormulaResultType() : cell.getCellType();
        return type == CellType.NUMERIC ? BigDecimal.valueOf(cell.getNumericCellValue()) : null;
    }

    private static List<Holding> readHoldings(XSSFSheet sheet, DataFormatter formatter)
            throws IOException {
        if (sheet == null) {
            throw new IOException("Sheet not found: " + HOLDINGS_SHEET);
        }
        for (int rowIndex = sheet.getFirstRowNum(); rowIndex <= sheet.getLastRowNum(); rowIndex++) {
            Row header = sheet.getRow(rowIndex);
            if (header == null) {
                continue;
            }
            Integer tickerColumn = null;
            Integer sharesColumn = null;
            Integer costColumn = null;
            for (Cell cell : header) {
                String text = formatter.formatCellValue(cell).strip();
                if (TICKER_HEADER.equalsIgnoreCase(text)) {
                    tickerColumn = cell.getColumnIndex();
                } else if (SHARES_HEADER.equals(text)) {
                    sharesColumn = cell.getColumnIndex();
                } else if (text.startsWith(AVERAGE_COST_PREFIX)) {
                    costColumn = cell.getColumnIndex();
                }
            }
            if (tickerColumn == null || sharesColumn == null || costColumn == null) {
                continue;
            }

            List<Holding> holdings = new ArrayList<>();
            int last = lastDataRow(sheet, rowIndex);
            for (int dataRow = rowIndex + 1; dataRow <= last; dataRow++) {
                Row row = sheet.getRow(dataRow);
                if (row == null) {
                    continue;
                }
                String ticker = text(row.getCell(tickerColumn), formatter);
                if (!isTicker(ticker)) {
                    continue;
                }
                BigDecimal shares = number(row.getCell(sharesColumn));
                BigDecimal cost = number(row.getCell(costColumn));
                holdings.add(new Holding(ticker.toUpperCase(Locale.ROOT),
                        shares == null ? BigDecimal.ZERO : shares,
                        cost == null ? BigDecimal.ZERO : cost));
            }
            return List.copyOf(holdings);
        }
        throw new IOException("Cannot find headers '" + TICKER_HEADER + "', '" + SHARES_HEADER
                + "', '" + AVERAGE_COST_PREFIX + "…' in sheet " + HOLDINGS_SHEET);
    }

    private static List<String> readSettingsTickers(XSSFSheet sheet, DataFormatter formatter)
            throws IOException {
        if (sheet == null) {
            throw new IOException("Sheet not found: " + SETTINGS_SHEET);
        }
        for (int rowIndex = sheet.getFirstRowNum(); rowIndex <= sheet.getLastRowNum(); rowIndex++) {
            Row header = sheet.getRow(rowIndex);
            if (header == null) {
                continue;
            }
            Integer tickerColumn = null;
            for (Cell cell : header) {
                if (TICKER_HEADER.equalsIgnoreCase(formatter.formatCellValue(cell).strip())) {
                    tickerColumn = cell.getColumnIndex();
                }
            }
            if (tickerColumn == null) {
                continue;
            }
            Set<String> tickers = new LinkedHashSet<>();
            int last = lastDataRow(sheet, rowIndex);
            for (int dataRow = rowIndex + 1; dataRow <= last; dataRow++) {
                Row row = sheet.getRow(dataRow);
                String ticker = row == null ? "" : text(row.getCell(tickerColumn), formatter);
                if (isTicker(ticker)) {
                    tickers.add(ticker.toUpperCase(Locale.ROOT));
                }
            }
            return List.copyOf(tickers);
        }
        throw new IOException("Cannot find header '" + TICKER_HEADER + "' in sheet " + SETTINGS_SHEET);
    }

    /**
     * 資料表（Calc 的表格範圍）從標題列開始時，以表格最後一列為界，避免讀到表格下方的說明文字；
     * 沒有表格時最多往下讀 MAX_ROWS 列。
     */
    private static int lastDataRow(XSSFSheet sheet, int headerRow) {
        for (XSSFTable table : sheet.getTables()) {
            if (table.getStartCellReference() != null && table.getEndCellReference() != null
                    && table.getStartCellReference().getRow() == headerRow) {
                return table.getEndCellReference().getRow();
            }
        }
        return Math.min(sheet.getLastRowNum(), headerRow + MAX_ROWS);
    }

    /** 美股代號：英數字，可含 . 或 -（例如 BRK.B），最多 10 字元。 */
    static boolean isTicker(String value) {
        return value != null && TICKER_PATTERN.matcher(value.strip()).matches();
    }

    private static String text(Cell cell, DataFormatter formatter) {
        if (cell == null) {
            return "";
        }
        if (cell.getCellType() == CellType.FORMULA) {
            return cell.getCachedFormulaResultType() == CellType.STRING
                    ? cell.getStringCellValue().strip() : "";
        }
        return formatter.formatCellValue(cell).strip();
    }

    private static BigDecimal number(Cell cell) {
        if (cell == null) {
            return null;
        }
        CellType type = cell.getCellType() == CellType.FORMULA
                ? cell.getCachedFormulaResultType() : cell.getCellType();
        try {
            return switch (type) {
                case NUMERIC -> BigDecimal.valueOf(cell.getNumericCellValue());
                case STRING -> cell.getStringCellValue().isBlank()
                        ? null : new BigDecimal(cell.getStringCellValue().strip());
                default -> null;
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** @param averageCost 平均成本（USD）；未持有時為 0 */
    record Holding(String symbol, BigDecimal shares, BigDecimal averageCost) {

        boolean isHeld() {
            return shares.compareTo(BigDecimal.ZERO) > 0;
        }
    }

    record PortfolioSheet(List<Holding> holdings, List<String> settingsTickers) {
    }

    /** 比對用：持股、股票清單與現金餘額 (USD)。 */
    record Comparison(PortfolioSheet sheet, BigDecimal cashUsd) {
    }
}
