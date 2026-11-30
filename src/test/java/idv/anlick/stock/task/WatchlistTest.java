package idv.anlick.stock.task;

import idv.anlick.stock.service.StockSymbolFileLoader;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WatchlistTest {

    @TempDir
    Path tempDir;

    @Test
    void heldSymbolsAreHoldingsWithSharesAndSurviveAnUnreadableFile() throws Exception {
        Path symbols = tempDir.resolve("stock-symbols.txt");
        Files.writeString(symbols, "AMD\n", StandardCharsets.UTF_8);
        Path portfolioNow = tempDir.resolve("portfolio-now.xlsx");
        writePortfolioNow(portfolioNow);
        Watchlist watchlist = new Watchlist(new StockSymbolFileLoader(symbols.toString()),
                tempDir.resolve("portfolio.xlsx").toString(), portfolioNow.toString(), new BigDecimal("0.005"));

        // CRWD 股數 0：在 Holdings 表上但已賣光，不算持有
        assertEquals(Set.of("NOK"), watchlist.heldSymbols());
        assertEquals(Set.of("AMD", "NOK", "PLTR"), watchlist.coreSymbols());

        // Calc 存檔到一半讀不到：沿用上一次的持股
        Files.writeString(portfolioNow, "not a workbook", StandardCharsets.UTF_8);
        assertEquals(Set.of("NOK"), watchlist.heldSymbols());
    }

    private static void writePortfolioNow(Path file) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet holdings = workbook.createSheet("Holdings");
            Row header = holdings.createRow(4);
            header.createCell(0).setCellValue("Ticker");
            header.createCell(1).setCellValue("持有股數");
            header.createCell(2).setCellValue("平均成本 (USD)");
            Row nok = holdings.createRow(5);
            nok.createCell(0).setCellValue("nok");
            nok.createCell(1).setCellValue(1100);
            nok.createCell(2).setCellValue(9.73);
            Row crwd = holdings.createRow(6);
            crwd.createCell(0).setCellValue("CRWD");
            crwd.createCell(1).setCellValue(0);
            crwd.createCell(2).setCellValue(0);

            XSSFSheet settings = workbook.createSheet("Settings");
            Row settingsHeader = settings.createRow(12);
            settingsHeader.createCell(0).setCellValue("Ticker");
            settingsHeader.createCell(1).setCellValue("Exchange");
            settings.createRow(13).createCell(0).setCellValue("PLTR");
            try (OutputStream output = Files.newOutputStream(file)) {
                workbook.write(output);
            }
        }
    }
}
