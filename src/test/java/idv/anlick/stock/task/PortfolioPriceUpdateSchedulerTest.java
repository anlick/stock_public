package idv.anlick.stock.task;

import idv.anlick.stock.service.StockPriceProvider;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PortfolioPriceUpdateSchedulerTest {

    @TempDir
    Path tempDir;

    @Test
    void writesProviderPricesAndPreservesMissingPricesFormulasAndFormatting()
            throws Exception {
        Path portfolioFile = tempDir.resolve("portfolio-now.xlsx");
        int originalPriceStyle = createWorkbook(portfolioFile);

        StockPriceProvider provider = mock(StockPriceProvider.class);
        when(provider.getCurrentPrice("NOK"))
                .thenReturn(Optional.of(new BigDecimal("9.37")));
        when(provider.getCurrentPrice("TTD")).thenReturn(Optional.empty());

        PortfolioPriceUpdateScheduler scheduler =
                new PortfolioPriceUpdateScheduler(provider, portfolioFile.toString());

        PortfolioPriceUpdateScheduler.UpdateResult result =
                scheduler.updateCurrentPrices();

        assertEquals(2, result.tickerCount());
        assertEquals(1, result.updatedCount());
        assertEquals(portfolioFile.toAbsolutePath().normalize(),
                scheduler.getPortfolioFile());

        try (InputStream input = Files.newInputStream(portfolioFile);
             XSSFWorkbook workbook = new XSSFWorkbook(input)) {
            XSSFSheet settings = workbook.getSheet("Settings");

            assertEquals(CellType.NUMERIC, settings.getRow(1).getCell(7).getCellType());
            assertEquals(9.37, settings.getRow(1).getCell(7).getNumericCellValue(), 0.00001);
            assertEquals(originalPriceStyle,
                    settings.getRow(1).getCell(7).getCellStyle().getIndex());

            assertEquals(CellType.FORMULA, settings.getRow(2).getCell(7).getCellType());
            assertEquals("GOOGLEFINANCE(C3,\"price\")",
                    settings.getRow(2).getCell(7).getCellFormula());
            assertEquals("IF(G2<>\"\",G2,H2)",
                    settings.getRow(1).getCell(8).getCellFormula());
            assertTrue(workbook.getForceFormulaRecalculation());
        }
    }

    @Test
    void leavesWorkbookUntouchedWhenProviderHasNoUsablePrice() throws Exception {
        Path portfolioFile = tempDir.resolve("portfolio-now.xlsx");
        createWorkbook(portfolioFile);
        byte[] original = Files.readAllBytes(portfolioFile);

        StockPriceProvider provider = mock(StockPriceProvider.class);
        when(provider.getCurrentPrice("NOK"))
                .thenReturn(Optional.of(BigDecimal.ZERO));
        when(provider.getCurrentPrice("TTD")).thenReturn(Optional.empty());

        PortfolioPriceUpdateScheduler.UpdateResult result =
                new PortfolioPriceUpdateScheduler(provider, portfolioFile.toString())
                        .updateCurrentPrices();

        assertEquals(2, result.tickerCount());
        assertEquals(0, result.updatedCount());
        assertTrue(java.util.Arrays.equals(original, Files.readAllBytes(portfolioFile)));
    }

    @Test
    void updatesARealPortfolioWorkbookCopyWithoutChangingTheSource() throws Exception {
        Path source = Path.of("portfolio-now.xlsx").toAbsolutePath().normalize();
        assumeTrue(Files.exists(source));
        int workbookTickerCount = PortfolioTickerReader.read(source).size();
        byte[] original = Files.readAllBytes(source);
        Path copy = tempDir.resolve("portfolio-now-copy.xlsx");
        Files.copy(source, copy);
        CellState untouchedPriceBefore = readCellState(source, 14, 7);
        CellState effectivePriceBefore = readCellState(source, 13, 8);

        StockPriceProvider provider = mock(StockPriceProvider.class);
        when(provider.getCurrentPrice("NOK"))
                .thenReturn(Optional.of(new BigDecimal("99.99")));

        PortfolioPriceUpdateScheduler.UpdateResult result =
                new PortfolioPriceUpdateScheduler(provider, copy.toString())
                        .updateCurrentPrices();

        assertEquals(workbookTickerCount, result.tickerCount());
        assertEquals(1, result.updatedCount());
        assertTrue(java.util.Arrays.equals(original, Files.readAllBytes(source)));

        try (InputStream input = Files.newInputStream(copy);
             XSSFWorkbook workbook = new XSSFWorkbook(input)) {
            XSSFSheet settings = workbook.getSheet("Settings");
            assertEquals(99.99,
                    settings.getRow(13).getCell(7).getNumericCellValue(), 0.00001);
            assertEquals(untouchedPriceBefore,
                    CellState.from(settings.getRow(14).getCell(7)));
            assertEquals(effectivePriceBefore,
                    CellState.from(settings.getRow(13).getCell(8)));
            assertEquals(1, settings.getTables().size());
        }
    }

    private CellState readCellState(Path workbookFile, int rowIndex, int columnIndex)
            throws Exception {
        try (InputStream input = Files.newInputStream(workbookFile);
             XSSFWorkbook workbook = new XSSFWorkbook(input)) {
            return CellState.from(
                    workbook.getSheet("Settings").getRow(rowIndex).getCell(columnIndex));
        }
    }

    private int createWorkbook(Path portfolioFile) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet settings = workbook.createSheet("Settings");
            Row header = settings.createRow(0);
            header.createCell(0).setCellValue("Ticker");
            header.createCell(7).setCellValue("即時價格");
            header.createCell(8).setCellValue("有效價格");

            CellStyle priceStyle = workbook.createCellStyle();
            priceStyle.setDataFormat(
                    workbook.createDataFormat().getFormat("$0.00"));

            Row nok = settings.createRow(1);
            nok.createCell(0).setCellValue("NOK");
            nok.createCell(7).setCellFormula("GOOGLEFINANCE(C2,\"price\")");
            nok.getCell(7).setCellStyle(priceStyle);
            nok.createCell(8).setCellFormula("IF(G2<>\"\",G2,H2)");

            Row ttd = settings.createRow(2);
            ttd.createCell(0).setCellValue("TTD");
            ttd.createCell(7).setCellFormula("GOOGLEFINANCE(C3,\"price\")");
            ttd.getCell(7).setCellStyle(priceStyle);
            ttd.createCell(8).setCellFormula("IF(G3<>\"\",G3,H3)");

            try (OutputStream output = Files.newOutputStream(portfolioFile)) {
                workbook.write(output);
            }
            return priceStyle.getIndex();
        }
    }

    private record CellState(CellType type, String value) {

        private static CellState from(org.apache.poi.ss.usermodel.Cell cell) {
            String value = switch (cell.getCellType()) {
                case FORMULA -> cell.getCellFormula();
                case NUMERIC -> BigDecimal.valueOf(cell.getNumericCellValue())
                        .stripTrailingZeros()
                        .toPlainString();
                case STRING -> cell.getStringCellValue();
                case BOOLEAN -> Boolean.toString(cell.getBooleanCellValue());
                case ERROR -> Byte.toString(cell.getErrorCellValue());
                case BLANK, _NONE -> "";
            };
            return new CellState(cell.getCellType(), value);
        }
    }
}
