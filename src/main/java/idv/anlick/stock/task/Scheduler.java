package idv.anlick.stock.task;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.service.MarketHoursService;
import idv.anlick.stock.service.MuteList;
import idv.anlick.stock.service.SignalContextService;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.TradeSignal;
import idv.anlick.stock.service.StockPriceProvider;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.ToString;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class Scheduler {

    private static final Logger log = LoggerFactory.getLogger(Scheduler.class);

    /**
     * 排程間隔（毫秒）。冷卻倒數每輪也扣這個值，
     * 兩者共用同一個常數，notify-count-down-time 才會等於實際冷卻時間。
     */
    static final long CHECK_RATE_MS = 60_000L;

    // 第一個工作表的列位置（0 起算）
    private static final int SYMBOL_ROW = 0;      // 第 1 列：股票代號
    private static final int PERCENTAGE_ROW = 1;  // 第 2 列：門檻百分比
    private static final int SELL_ROW = 2;        // 第 3 列：賣出價
    private static final int BUY_ROW = 3;         // 第 4 列：買入價

    @Value("${stock.common-percentage-change}")
    private BigDecimal commonPercentageChange;

    @Value("${stock.portfolio-file-path}")
    private String portfolioFilePath;

    @Value("${stock.notify-count-down-time}")
    private long notifyCountdownTime;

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

    @Autowired
    private MarketHoursService marketHours;

    @Autowired
    private Clock clock;

    @Autowired
    private MuteList muteList;

    @Autowired(required = false)
    private SignalContextService signalContext;

    @Autowired(required = false)
    private SignalLog signalLog;

    // 本輪的靜音設定：muted-symbols.txt 整檔靜音的代號不發買入 / 賣出告警
    private volatile MuteList.Rules mutes = MuteList.Rules.EMPTY;

    // 本輪判斷訊號強度用的均線、ATR、財報（大寫代號 → 資料）
    private volatile java.util.Map<String, SignalStrength.Daily> dailyBySymbol = java.util.Map.of();

    // 記錄上一輪是否在盤中，只在狀態切換時寫 log
    private volatile Boolean lastRegularSession;

    @Scheduled(fixedRate = CHECK_RATE_MS)
    public void scheduled() {
        // Finnhub 價格在盤前、盤後、休市時不會更新，用舊價格判斷會整晚重複告警；
        // 這些時段交給 ExtendedHoursAlertScheduler（Yahoo 延長時段價格）
        boolean regular = marketHours.isRegularSession(clock.instant());
        if (!Boolean.valueOf(regular).equals(lastRegularSession)) {
            lastRegularSession = regular;
            log.info(regular
                    ? "Regular session started; portfolio price alerts are active"
                    : "Outside regular session; portfolio price alerts are paused");
        }
        if (!regular) {
            return;
        }
        java.time.LocalDate today = clock.instant()
                .atZone(java.time.ZoneId.of("America/New_York")).toLocalDate();
        mutes = muteList.load(today);
        try {
            // 每一輪都重新讀取 portfolio.xlsx：修改並存檔後，下一輪就會套用新的代號與價格
            List<StockInfo> stockInfos =
                    loadStockInfos(Path.of(portfolioFilePath), commonPercentageChange);
            dailyBySymbol = signalContext == null ? java.util.Map.of()
                    : signalContext.daily(stockInfos.stream().map(StockInfo::getSymbol).toList(), today);

            // CompletableFuture：每檔股票各自非同步處理（讀取快取 / 比對門檻 / 告警），最後一起等待完成
            AtomicInteger alertCount = new AtomicInteger();
            CompletableFuture<?>[] futures = stockInfos.stream()
                    .map(info -> CompletableFuture.runAsync(() -> {
                        if (checkAndNotify(info)) {
                            alertCount.incrementAndGet();
                        }
                    }))
                    .toArray(CompletableFuture[]::new);

            // 等待本輪所有股票都處理完，再結束這次排程
            CompletableFuture.allOf(futures).join();
            log.info("Checked {} symbols from {}; {} alert(s) sent",
                    stockInfos.size(), portfolioFilePath, alertCount.get());
        } catch (Exception e) {
            log.error("Portfolio alert check failed for {}; the next round will retry",
                    portfolioFilePath, e);
        }
    }

    /**
     * 讀取活頁簿第一個工作表的第 1～4 列。
     * 以代號儲存格的「欄號」對應門檻 / 賣出價 / 買入價，代號列中間有空欄也不會錯位。
     */
    static List<StockInfo> loadStockInfos(Path portfolioFile, BigDecimal defaultPercentage)
            throws IOException {
        // 先整份讀進記憶體再解析，縮短佔用檔案的時間，避免干擾 Calc / Excel 存檔
        byte[] content = Files.readAllBytes(portfolioFile);
        try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(content))) {
            Sheet sheet = workbook.getSheetAt(0);
            Row symbolRow = sheet.getRow(SYMBOL_ROW);
            if (Objects.isNull(symbolRow)) {
                return List.of();
            }
            Row percentageRow = sheet.getRow(PERCENTAGE_ROW);
            Row sellRow = sheet.getRow(SELL_ROW);
            Row buyRow = sheet.getRow(BUY_ROW);

            List<StockInfo> stockInfos = new ArrayList<>();
            for (Cell symbolCell : symbolRow) {
                String symbol = getCellValue(symbolCell).strip();
                if (symbol.isEmpty()) {
                    continue;
                }
                int column = symbolCell.getColumnIndex();
                // 門檻沒填則沿用 commonPercentageChange
                BigDecimal percentage = parseDecimal(percentageRow, column);
                stockInfos.add(new StockInfo(
                        symbol,
                        Objects.nonNull(percentage) ? percentage : defaultPercentage,
                        parseDecimal(buyRow, column),
                        parseDecimal(sellRow, column)));
            }
            return stockInfos;
        }
    }

    /**
     * 檢查單一股票是否觸發告警；有發出告警時回傳 true。
     */
    boolean checkAndNotify(StockInfo info) {
        boolean hasBuy = Objects.nonNull(info.getBuyPrice())
                && BigDecimal.ZERO.compareTo(info.getBuyPrice()) != 0;
        boolean hasSell = Objects.nonNull(info.getSellPrice())
                && BigDecimal.ZERO.compareTo(info.getSellPrice()) != 0;
        // 買入價、賣出價都沒設定，或整檔靜音，就不監控
        if (!hasBuy && !hasSell) {
            return false;
        }
        if (mutes.mutesAll(info.getSymbol().strip())) {
            return false;
        }

        long notifyTime = countdownBySymbol.getOrDefault(info.getSymbol(), 0L) - CHECK_RATE_MS;
        countdownBySymbol.put(info.getSymbol(), notifyTime); // 寫回，下一輪才看得到
        if (notifyTime > 0L) {
            return false;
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
            return false;
        }
        missingPriceWarnings.remove(info.getSymbol());

        if (BigDecimal.ZERO.compareTo(currentPrice) == 0) {
            return false;
        }

        TradeSignal.Alert message = null;

        // 2-a. 賣出價：成交價上漲超過此價 percentage 則告警（高於 → 賣出）
        //      漲幅 = (現價 - 賣出價) / 賣出價
        if (hasSell) {
            BigDecimal risePercentage = currentPrice.subtract(info.getSellPrice())
                    .divide(info.getSellPrice(), PERCENTAGE_SCALE, RoundingMode.HALF_DOWN);
            if (risePercentage.compareTo(info.getPercentage()) > 0) {
                message = withStrength(SignalStrength.Side.SELL, info, currentPrice,
                        String.format(SELL_MESSAGE_FORMAT,
                                info.getSymbol(), info.getSellPrice(), currentPrice, risePercentage));
            }
        }

        // 2-b. 買入價：成交價下跌超過此價 percentage 則告警（低於 → 買入）
        //      跌幅 = (買入價 - 現價) / 買入價
        if (Objects.isNull(message) && hasBuy) {
            BigDecimal dropPercentage = info.getBuyPrice().subtract(currentPrice)
                    .divide(info.getBuyPrice(), PERCENTAGE_SCALE, RoundingMode.HALF_DOWN);
            if (dropPercentage.compareTo(info.getPercentage()) > 0) {
                message = withStrength(SignalStrength.Side.BUY, info, currentPrice,
                        String.format(BUY_MESSAGE_FORMAT,
                                info.getSymbol(), info.getBuyPrice(), currentPrice, dropPercentage));
            }
        }

        // 3. 觸發告警
        if (Objects.isNull(message)) {
            return false;
        }
        // 只有實際發出告警後才進入冷卻，避免短時間重複告警；
        // 沒告警 / 查價失敗則不冷卻，下一輪繼續監控
        countdownBySymbol.put(info.getSymbol(), notifyCountdownTime);
        System.out.println(message.message() + "\t\t " + LocalDateTime.now());
        telegramApi.sendMessage(message.message());
        if (signalLog != null) {
            signalLog.record(List.of(message.signal()), clock.instant());
        }
        return true;
    }

    /** 第一行標示買進 / 賣出訊號與強度，最後一行是強度依據。 */
    private TradeSignal.Alert withStrength(SignalStrength.Side side, StockInfo info,
                                           BigDecimal currentPrice, String alert) {
        String word = side == SignalStrength.Side.BUY ? "買入" : "賣出";
        SignalStrength.Daily daily = dailyBySymbol.getOrDefault(
                info.getSymbol().strip().toUpperCase(java.util.Locale.ROOT), SignalStrength.Daily.NONE);
        SignalStrength.Result strength = SignalStrength.score(side, 2, "portfolio.xlsx " + word + "價",
                new SignalStrength.Inputs(currentPrice, daily, null));
        String newline = System.lineSeparator();
        return new TradeSignal.Alert(strength.header() + newline + alert + newline + strength.basis(),
                new TradeSignal(info.getSymbol().strip().toUpperCase(java.util.Locale.ROOT), strength,
                        TradeSignal.PRICE_TARGET, "盤中", currentPrice));
    }

    /**
     * 從指定列、指定欄取出數值並轉成 BigDecimal；列/格不存在、空白或非數字皆回 null。
     * 同時支援 STRING 與 NUMERIC 型別的儲存格。
     */
    private static BigDecimal parseDecimal(Row row, int column) {
        if (Objects.isNull(row)) {
            return null;
        }
        Cell cell = row.getCell(column);
        if (Objects.isNull(cell)) {
            return null;
        }
        String value = getCellValue(cell);
        if (value.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String getCellValue(Cell cell) {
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
