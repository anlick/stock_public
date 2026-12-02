package idv.anlick.stock.task;

import idv.anlick.stock.service.StockPriceProvider;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFTable;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Optional;

@Component
@ConditionalOnProperty(
        name = "stock.portfolio-now.direct-write-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class PortfolioPriceUpdateScheduler {

    private static final Logger log =
            LoggerFactory.getLogger(PortfolioPriceUpdateScheduler.class);

    private static final String SETTINGS_SHEET = "Settings";
    private static final String TICKER_HEADER = "Ticker";
    private static final String CURRENT_PRICE_HEADER = "即時價格";
    private static final int MAX_TICKERS = 50;

    private final StockPriceProvider stockPriceProvider;
    private final Path portfolioFile;
    private final DataFormatter dataFormatter = new DataFormatter();

    public PortfolioPriceUpdateScheduler(
            StockPriceProvider stockPriceProvider,
            @Value("${stock.portfolio-now.file-path:./portfolio-now.xlsx}")
            String portfolioFile) {
        this.stockPriceProvider = stockPriceProvider;
        this.portfolioFile = Path.of(portfolioFile).toAbsolutePath().normalize();
    }

    @Scheduled(
            fixedDelayString = "${stock.portfolio-now.update-delay-ms:30000}",
            initialDelayString = "${stock.portfolio-now.initial-delay-ms:5000}")
    public void scheduledUpdate() {
        try {
            UpdateResult result = updateCurrentPrices();
            if (result.updatedCount() > 0) {
                log.info("Updated {}/{} current prices in {}",
                        result.updatedCount(), result.tickerCount(), portfolioFile);
            } else {
                log.debug("No current price changes written to {} ({} tickers)",
                        portfolioFile, result.tickerCount());
            }
        } catch (IOException e) {
            log.warn("Cannot update current prices in {}; the next schedule will retry: {}",
                    portfolioFile, e.getMessage());
        }
    }

    public UpdateResult updateCurrentPrices() throws IOException {
        byte[] originalWorkbook = Files.readAllBytes(portfolioFile);

        try (XSSFWorkbook workbook =
                     new XSSFWorkbook(new ByteArrayInputStream(originalWorkbook))) {
            XSSFSheet settings = workbook.getSheet(SETTINGS_SHEET);
            if (settings == null) {
                throw new IOException("Sheet not found: " + SETTINGS_SHEET);
            }

            PriceTableLayout layout = findPriceTableLayout(settings);
            int tickerCount = 0;
            int updatedCount = 0;

            for (int rowIndex = layout.firstDataRow();
                 rowIndex <= layout.lastDataRow();
                 rowIndex++) {
                Row row = settings.getRow(rowIndex);
                if (row == null) {
                    continue;
                }

                String ticker = readText(row.getCell(layout.tickerColumn()));
                if (ticker.isBlank()) {
                    continue;
                }
                tickerCount++;

                Optional<BigDecimal> currentPrice =
                        stockPriceProvider.getCurrentPrice(ticker)
                                .filter(price -> price.compareTo(BigDecimal.ZERO) > 0);
                if (currentPrice.isEmpty()) {
                    continue;
                }

                Cell priceCell = row.getCell(
                        layout.currentPriceColumn(), Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
                if (hasSameNumericValue(priceCell, currentPrice.get())) {
                    continue;
                }

                if (priceCell.getCellType() == CellType.FORMULA) {
                    priceCell.removeFormula();
                }
                priceCell.setCellValue(currentPrice.get().doubleValue());
                updatedCount++;
            }

            if (updatedCount > 0) {
                workbook.setForceFormulaRecalculation(true);
                replaceWorkbook(workbook, originalWorkbook);
            }
            return new UpdateResult(tickerCount, updatedCount);
        }
    }

    Path getPortfolioFile() {
        return portfolioFile;
    }

    private PriceTableLayout findPriceTableLayout(XSSFSheet sheet) throws IOException {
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
                String header = readText(cell);
                if (TICKER_HEADER.equalsIgnoreCase(header)) {
                    tickerColumn = cell.getColumnIndex();
                } else if (CURRENT_PRICE_HEADER.equals(header)) {
                    currentPriceColumn = cell.getColumnIndex();
                }
            }

            if (tickerColumn != null && currentPriceColumn != null) {
                int lastDataRow = findTableEndRow(sheet, rowIndex)
                        .orElse(Math.min(sheet.getLastRowNum(), rowIndex + MAX_TICKERS));
                return new PriceTableLayout(
                        rowIndex + 1, lastDataRow, tickerColumn, currentPriceColumn);
            }
        }

        throw new IOException("Cannot find headers '" + TICKER_HEADER
                + "' and '" + CURRENT_PRICE_HEADER + "' in sheet " + SETTINGS_SHEET);
    }

    private Optional<Integer> findTableEndRow(XSSFSheet sheet, int headerRow) {
        return sheet.getTables().stream()
                .filter(table -> startsOnRow(table, headerRow))
                .map(table -> table.getEndCellReference().getRow())
                .findFirst();
    }

    private boolean startsOnRow(XSSFTable table, int rowIndex) {
        return table.getStartCellReference() != null
                && table.getEndCellReference() != null
                && table.getStartCellReference().getRow() == rowIndex;
    }

    private String readText(Cell cell) {
        if (cell == null) {
            return "";
        }
        return dataFormatter.formatCellValue(cell).strip();
    }

    private boolean hasSameNumericValue(Cell cell, BigDecimal newValue) {
        return cell.getCellType() == CellType.NUMERIC
                && BigDecimal.valueOf(cell.getNumericCellValue()).compareTo(newValue) == 0;
    }

    private void replaceWorkbook(XSSFWorkbook workbook, byte[] originalWorkbook)
            throws IOException {
        Path parent = portfolioFile.getParent();
        if (parent == null) {
            throw new IOException("Portfolio file has no parent directory: " + portfolioFile);
        }

        Path temporaryFile = Files.createTempFile(
                parent, portfolioFile.getFileName().toString() + ".", ".tmp");
        try {
            try (OutputStream output = Files.newOutputStream(temporaryFile)) {
                workbook.write(output);
            }
            if (!Arrays.equals(originalWorkbook, Files.readAllBytes(portfolioFile))) {
                throw new IOException(
                        "Portfolio file changed while the price update was in progress");
            }
            try {
                Files.move(temporaryFile, portfolioFile,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporaryFile, portfolioFile,
                        StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporaryFile);
        }
    }

    public record UpdateResult(int tickerCount, int updatedCount) {
    }

    private record PriceTableLayout(
            int firstDataRow,
            int lastDataRow,
            int tickerColumn,
            int currentPriceColumn) {
    }
}
