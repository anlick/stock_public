package idv.anlick.stock.task;

import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.StockSymbolFileLoader;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 專案根目錄附的範本 / 範例檔（給新使用者複製改名用）要能被程式正常讀取，且不含任何個人資料。
 * Maven 執行測試時工作目錄是專案根目錄。
 */
class ProjectTemplatesTest {

    @Test
    void portfolioNowTemplateHasRequiredHeadersAndNoPersonalData() throws Exception {
        PortfolioSheetReader.PortfolioSheet sheet =
                PortfolioSheetReader.read(Path.of("portfolio-now-template.xlsx"));

        // 讀得到 Holdings / Settings 表頭（缺表頭會丟 IOException），而且沒有任何持股或股票清單
        assertTrue(sheet.holdings().isEmpty(), "範本不應有持股：" + sheet.holdings());
        assertTrue(sheet.settingsTickers().isEmpty(), "範本不應有股票清單：" + sheet.settingsTickers());
    }

    @Test
    void portfolioTemplateHasOnlyAnUnmonitoredExample() throws Exception {
        List<Scheduler.StockInfo> infos =
                Scheduler.loadStockInfos(Path.of("portfolio-template.xlsx"), new BigDecimal("0.005"));

        assertEquals(1, infos.size());
        Scheduler.StockInfo example = infos.get(0);
        assertEquals("AAPL", example.getSymbol());
        // 買入價、賣出價都空白 → 不會被監控
        assertNull(example.getBuyPrice());
        assertNull(example.getSellPrice());
    }

    @Test
    void stockSymbolsExampleLoads() throws Exception {
        Set<String> symbols = new StockSymbolFileLoader("stock-symbols.example.txt").load();

        assertEquals(Set.of("AAPL", "MSFT", "NVDA"), symbols);
    }

    @Test
    void mutedSymbolsExampleMutesNothing() throws Exception {
        List<String> lines = Files.readAllLines(Path.of("muted-symbols.example.txt"), StandardCharsets.UTF_8);

        assertTrue(MuteList.parse(lines, LocalDate.of(2026, 12, 1)).entries().isEmpty());
    }
}
