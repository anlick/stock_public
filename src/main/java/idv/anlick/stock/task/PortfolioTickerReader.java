package idv.anlick.stock.task;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFTable;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

final class PortfolioTickerReader {

    private static final String SETTINGS_SHEET = "Settings";
    private static final String TICKER_HEADER = "Ticker";
    private static final int MAX_TICKERS = 30;

    private PortfolioTickerReader() {
    }

    static List<String> read(Path portfolioFile) throws IOException {
        byte[] workbookBytes = Files.readAllBytes(portfolioFile);
        DataFormatter formatter = new DataFormatter();

        try (XSSFWorkbook workbook =
                     new XSSFWorkbook(new ByteArrayInputStream(workbookBytes))) {
            XSSFSheet settings = workbook.getSheet(SETTINGS_SHEET);
            if (settings == null) {
                throw new IOException("Sheet not found: " + SETTINGS_SHEET);
            }

            TickerTableLayout layout = findTickerTable(settings, formatter);
            List<String> tickers = new ArrayList<>();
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
                    tickers.add(ticker);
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

            for (Cell cell : row) {
                if (!TICKER_HEADER.equalsIgnoreCase(
                        formatter.formatCellValue(cell).strip())) {
                    continue;
                }

                int lastDataRow = findTableEndRow(sheet, rowIndex)
                        .orElse(Math.min(sheet.getLastRowNum(), rowIndex + MAX_TICKERS));
                return new TickerTableLayout(
                        rowIndex + 1, lastDataRow, cell.getColumnIndex());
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

    private record TickerTableLayout(
            int firstDataRow,
            int lastDataRow,
            int tickerColumn) {
    }
}
