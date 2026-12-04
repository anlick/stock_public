package idv.anlick.stock.task;

import idv.anlick.stock.service.ledger.LedgerComparison;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;

/**
 * 並行期比對的 xlsx 那一邊（規格階段 4 第 3.1 節）：用 {@link PortfolioSheetReader} 讀 portfolio-now.xlsx 的
 * Holdings、Settings 股票清單與 Dashboard 的現金餘額 (USD)，和訊號的 xlsx 讀法相同（公式讀 Calc 存檔時的結果）。
 * 讀不到時丟出 {@link LedgerComparison.Unavailable}，訊息只有原因與路徑（不含金額、股數、代號）。
 */
@Component
public class PortfolioWorkbookSide implements LedgerComparison.Workbook {

    @Override
    public LedgerComparison.Side read(Path file) throws LedgerComparison.Unavailable {
        if (!Files.isRegularFile(file)) {
            throw missing(file);
        }
        PortfolioSheetReader.Comparison workbook;
        try {
            workbook = PortfolioSheetReader.readForComparison(file);
        } catch (NoSuchFileException e) {
            throw missing(file);
        } catch (PortfolioSheetReader.NotWorkbookException e) {
            throw new LedgerComparison.Unavailable("讀不到 portfolio-now.xlsx：檔案不是 xlsx 活頁簿，或已經損壞（"
                    + e.getMessage() + "）：" + file);
        } catch (PortfolioSheetReader.LayoutException e) {
            throw new LedgerComparison.Unavailable("portfolio-now.xlsx 缺工作表、表頭或標籤（" + e.getMessage() + "）："
                    + file);
        } catch (IOException e) {
            throw new LedgerComparison.Unavailable("讀不到 portfolio-now.xlsx（可能被其他程式鎖住）：" + file);
        } catch (RuntimeException e) {
            throw new LedgerComparison.Unavailable("讀不到 portfolio-now.xlsx：內容讀不懂（" + e.getClass().getSimpleName()
                    + "）：" + file);
        }
        List<LedgerComparison.Position> holdings = workbook.sheet().holdings().stream()
                .map(holding -> new LedgerComparison.Position(holding.symbol(), holding.shares().doubleValue(),
                        holding.averageCost().doubleValue()))
                .toList();
        return new LedgerComparison.Side(workbook.sheet().settingsTickers(), holdings,
                workbook.cashUsd().doubleValue());
    }

    private static LedgerComparison.Unavailable missing(Path file) {
        return new LedgerComparison.Unavailable("找不到 portfolio-now.xlsx：" + file);
    }
}
