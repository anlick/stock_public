package idv.anlick.stock.task;

import org.apache.poi.ss.util.AreaReference;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Settings 股票清單最多 50 檔：有表格時以表格範圍為界，沒有表格時最多往下讀 50 列。 */
class PortfolioTickerReaderTest {

    @TempDir
    Path tempDir;

    @Test
    void readsFiftyTickersWithinTheTable() throws Exception {
        List<PortfolioTickerReader.TickerEntry> tickers =
                PortfolioTickerReader.read(createWorkbook(55, true));

        assertEquals(50, tickers.size());
        assertEquals("T50", tickers.get(49).ticker());
    }

    @Test
    void readsUpToFiftyTickersWithoutATable() throws Exception {
        List<PortfolioTickerReader.TickerEntry> tickers =
                PortfolioTickerReader.read(createWorkbook(55, false));

        assertEquals(50, tickers.size());
        assertEquals("T50", tickers.get(49).ticker());
    }

    /** 標題列下方寫 rows 列代號；withTable 時表格只涵蓋前 50 列。 */
    private Path createWorkbook(int rows, boolean withTable) throws Exception {
        Path file = tempDir.resolve("portfolio-now.xlsx");
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet settings = workbook.createSheet("Settings");
            var header = settings.createRow(0);
            header.createCell(0).setCellValue("Ticker");
            header.createCell(1).setCellValue("即時價格");
            for (int index = 1; index <= rows; index++) {
                settings.createRow(index).createCell(0).setCellValue("T" + index);
            }
            if (withTable) {
                settings.createTable(new AreaReference(
                        new CellReference(0, 0), new CellReference(50, 1),
                        workbook.getSpreadsheetVersion()));
            }
            try (OutputStream output = Files.newOutputStream(file)) {
                workbook.write(output);
            }
        }
        return file;
    }
}
