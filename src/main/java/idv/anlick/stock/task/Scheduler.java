package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.service.StockPriceProvider;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.ToString;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.FileInputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

@Component
public class Scheduler {

    private static final Logger log = LoggerFactory.getLogger(Scheduler.class);

    @Value("${stock.common-percentage-change}")
    private BigDecimal commonPercentageChange;

    @Value("${stock.portfolio-file-path}")
    private String portfolioFilePath;

    @Value("${stock.notify-count-down-time}")
    private long notifyCountdownTime;

    private static final Long PERIOD = 6000L;
    private static final String SELL_MESSAGE_FORMAT = "%s 賣出告警: 賣出價=%s, 現價=%s, 漲幅=%s";
    private static final String BUY_MESSAGE_FORMAT = "%s 買入告警: 買入價=%s, 現價=%s, 跌幅=%s";
    private static final int PERCENTAGE_SCALE = 4;

    // 跨輪保存每檔股票的倒數時間（symbol -> countdownTime）。
    // 此欄位不會每輪重建，CompletableFuture 多執行緒寫入故用 ConcurrentHashMap。
    private final java.util.Map<String, Long> countdownBySymbol = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> missingPriceWarnings = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Autowired
    private StockPriceProvider stockPriceProvider;

    @Autowired
    private TelegramApi telegramApi;

    @Scheduled(fixedRate = 60000)
    public void scheduled() {
        List<StockInfo> stockInfos = new java.util.ArrayList<>();

        try(
                FileInputStream fis = new FileInputStream(portfolioFilePath);
                Workbook workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(fis);
                ) {
            Sheet sheet = workbook.getSheetAt(0);

            // row0：symbol
            Row symbolRow = sheet.getRow(0);
            for (Cell cell : symbolRow) {
                String symbol = cell.getStringCellValue();
                StockInfo info = new StockInfo(symbol, commonPercentageChange, null, null);
                stockInfos.add(info);
            }

            // row1：percentage（小數，如 0.05 = 5%）；沒填則沿用 commonPercentageChange
            Row percentageRow = sheet.getRow(1);
            for (int index = 0; index < stockInfos.size(); index++) {
                BigDecimal percentage = parseDecimal(percentageRow, index);
                if (Objects.nonNull(percentage)) {
                    stockInfos.get(index).setPercentage(percentage);
                }
            }

            // row2(第三列)：賣出價（高於此價 → 賣出）
            Row sellRow = sheet.getRow(2);
            for (int index = 0; index < stockInfos.size(); index++) {
                stockInfos.get(index).setSellPrice(parseDecimal(sellRow, index));
            }

            // row3(第四列)：買入價（低於此價 → 買入）
            Row buyRow = sheet.getRow(3);
            for (int index = 0; index < stockInfos.size(); index++) {
                stockInfos.get(index).setBuyPrice(parseDecimal(buyRow, index));
            }

            // CompletableFuture：每檔股票各自非同步處理（讀取快取 / 比對門檻 / 告警），最後一起等待完成
            CompletableFuture<?>[] futures = stockInfos.stream()
                    .map(info -> CompletableFuture.runAsync(() -> {
                        if (Objects.isNull(info)) {
                            return;
                        }
                        boolean hasBuy = Objects.nonNull(info.getBuyPrice())
                                && BigDecimal.ZERO.compareTo(info.getBuyPrice()) != 0;
                        boolean hasSell = Objects.nonNull(info.getSellPrice())
                                && BigDecimal.ZERO.compareTo(info.getSellPrice()) != 0;
                        // 買入價、賣出價都沒設定就不監控
                        if (!hasBuy && !hasSell) {
                            return;
                        }

                        long notifyTime = countdownBySymbol.getOrDefault(info.getSymbol(), 0L) - PERIOD;
                        countdownBySymbol.put(info.getSymbol(), notifyTime); // 寫回，下一輪才看得到
                        if (notifyTime > 0L) {
                            return;
                        }

                        // 1. 從共用現價快取取得目前成交價
                        BigDecimal currentPrice = stockPriceProvider
                                .getCurrentPrice(info.getSymbol())
                                .orElse(null);
                        if (Objects.isNull(currentPrice)) {
                            if (missingPriceWarnings.add(info.getSymbol())) {
                                log.warn("No cached price for {}; ensure it is listed in stock-symbols.txt",
                                        info.getSymbol());
                            }
                            return;
                        }
                        missingPriceWarnings.remove(info.getSymbol());

                        if (BigDecimal.ZERO.compareTo(currentPrice) == 0) {
                            return;
                        }

                        String message = null;

                        // 2-a. 賣出價：成交價上漲超過此價 percentage 則告警（高於 → 賣出）
                        //      漲幅 = (現價 - 賣出價) / 賣出價
                        if (hasSell) {
                            BigDecimal risePercentage = currentPrice.subtract(info.getSellPrice())
                                    .divide(info.getSellPrice(), PERCENTAGE_SCALE, RoundingMode.HALF_DOWN);
                            if (risePercentage.compareTo(info.getPercentage()) > 0) {
                                message = String.format(SELL_MESSAGE_FORMAT,
                                        info.getSymbol(), info.getSellPrice(), currentPrice, risePercentage);
                            }
                        }

                        // 2-b. 買入價：成交價下跌超過此價 percentage 則告警（低於 → 買入）
                        //      跌幅 = (買入價 - 現價) / 買入價
                        if (Objects.isNull(message) && hasBuy) {
                            BigDecimal dropPercentage = info.getBuyPrice().subtract(currentPrice)
                                    .divide(info.getBuyPrice(), PERCENTAGE_SCALE, RoundingMode.HALF_DOWN);
                            if (dropPercentage.compareTo(info.getPercentage()) > 0) {
                                message = String.format(BUY_MESSAGE_FORMAT,
                                        info.getSymbol(), info.getBuyPrice(), currentPrice, dropPercentage);
                            }
                        }

                        // 3. 觸發告警
                        if (Objects.nonNull(message)) {
                            // 只有實際發出告警後才進入冷卻，避免短時間重複告警；
                            // 沒告警 / 查價失敗則不冷卻，下一輪繼續監控
                            countdownBySymbol.put(info.getSymbol(), notifyCountdownTime);
                            System.out.println(message + "\t\t " +LocalDateTime.now());
                            telegramApi.sendMessage(message);
                        }
                    }))
                    .toArray(CompletableFuture[]::new);

            // 等待本輪所有股票都處理完，再結束這次排程
            CompletableFuture.allOf(futures).join();
        } catch  (Exception e) {
            e.printStackTrace();
        }
    }

    /**
     * 從指定列、指定欄取出數值並轉成 BigDecimal；列/格不存在、空白或非數字皆回 null。
     * 同時支援 STRING 與 NUMERIC 型別的儲存格。
     */
    private BigDecimal parseDecimal(Row row, int index) {
        if (Objects.isNull(row)) {
            return null;
        }
        Cell cell = row.getCell(index);
        if (Objects.isNull(cell)) {
            return null;
        }
        String value = getCellValue(cell);
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String getCellValue(Cell cell) {
        return switch (cell.getCellType()) {
            case STRING -> cell.getStringCellValue();
            case NUMERIC -> String.valueOf(cell.getNumericCellValue());
            default -> "";
        };
    }

    @Data
    @AllArgsConstructor
    @ToString
    static class StockInfo {
        private String symbol;
        private BigDecimal percentage;
        private BigDecimal buyPrice;
        private BigDecimal sellPrice;
    }

}
