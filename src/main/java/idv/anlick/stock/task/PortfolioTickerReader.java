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
import java.util.List;
import java.util.Optional;

final class PortfolioTickerReader {

    private static final String SETTINGS_SHEET = "Settings";
    private static final String TICKER_HEADER = "Ticker";
    private static final String CURRENT_PRICE_HEADER = "即時價格";
    private static final int MAX_TICKERS = 30;

    private PortfolioTickerReader() {
    }

    static List<TickerEntry> read(Path portfolioFile) throws IOException {
        byte[] workbookBytes = Files.readAllBytes(portfolioFile);
        DataFormatter formatter = new DataFormatter();

        try (XSSFWorkbook workbook =
                     new XSSFWorkbook(new ByteArrayInputStream(workbookBytes))) {
            XSSFSheet settings = workbook.getSheet(SETTINGS_SHEET);
            if (settings == null) {
                throw new IOException("Sheet not found: " + SETTINGS_SHEET);
            }

            TickerTableLayout layout = findTickerTable(settings, formatter);
            List<TickerEntry> tickers = new ArrayList<>();
            for (int rowIndex = layout.firstDataRow();
                 rowIndex <= layout.lastDataRow();
                 rowIndex++) {
                Row row = settings.getRow(rowIndex);
                if (row == null) {
                    continue;
                }
                Cell cell = row.getCell(layout.tickerColumn());
                String ticker = cell == null
                        ? ""
                        : formatter.formatCellValue(cell).strip();
                if (!ticker.isBlank()) {
                    BigDecimal currentPrice = layout.currentPriceColumn() == null
                            ? null
                            : readPrice(row.getCell(layout.currentPriceColumn()));
                    tickers.add(new TickerEntry(ticker, currentPrice));
                }
            }
            return List.copyOf(tickers);
        }
    }

    private static TickerTableLayout findTickerTable(
            XSSFSheet sheet, DataFormatter formatter) throws IOException {
        for (int rowIndex = sheet.getFirstRowNum();
             rowIndex <= sheet.getLastRowNum();
             rowIndex++) {
            Row row = sheet.getRow(rowIndex);
            if (row == null) {
                continue;
            }

            Integer tickerColumn = null;
            Integer currentPriceColumn = null;
            for (Cell cell : row) {
                String header = formatter.formatCellValue(cell).strip();
                if (TICKER_HEADER.equalsIgnoreCase(header)) {
                    tickerColumn = cell.getColumnIndex();
                } else if (CURRENT_PRICE_HEADER.equals(header)) {
                    currentPriceColumn = cell.getColumnIndex();
                }
            }
            if (tickerColumn != null) {
                int lastDataRow = findTableEndRow(sheet, rowIndex)
                        .orElse(Math.min(sheet.getLastRowNum(), rowIndex + MAX_TICKERS));
                return new TickerTableLayout(
                        rowIndex + 1, lastDataRow, tickerColumn, currentPriceColumn);
            }
        }
        throw new IOException("Cannot find header '" + TICKER_HEADER
                + "' in sheet " + SETTINGS_SHEET);
    }

    private static Optional<Integer> findTableEndRow(XSSFSheet sheet, int headerRow) {
        return sheet.getTables().stream()
                .filter(table -> startsOnRow(table, headerRow))
                .map(table -> table.getEndCellReference().getRow())
                .findFirst();
    }

    private static boolean startsOnRow(XSSFTable table, int rowIndex) {
        return table.getStartCellReference() != null
                && table.getEndCellReference() != null
                && table.getStartCellReference().getRow() == rowIndex;
    }

    private static BigDecimal readPrice(Cell cell) {
        if (cell == null) {
            return null;
        }

        CellType valueType = cell.getCellType() == CellType.FORMULA
                ? cell.getCachedFormulaResultType()
                : cell.getCellType();
        try {
            BigDecimal price = switch (valueType) {
                case NUMERIC -> BigDecimal.valueOf(cell.getNumericCellValue());
                case STRING -> new BigDecimal(cell.getStringCellValue().strip());
                default -> null;
            };
            return price != null && price.compareTo(BigDecimal.ZERO) > 0
                    ? price
                    : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    record TickerEntry(String ticker, BigDecimal currentPrice) {
    }

    private record TickerTableLayout(
            int firstDataRow,
            int lastDataRow,
            int tickerColumn,
            Integer currentPriceColumn) {
    }
}
