package idv.anlick.stock.task;

import idv.anlick.stock.model.DailyBar;
import idv.anlick.stock.service.ExcelReportWriter;
import idv.anlick.stock.service.SignalStrength;
import idv.anlick.stock.service.SignalStrength.Side;
import idv.anlick.stock.service.TradeSignal;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class SignalLogTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 30);
    private static final Instant MONDAY_11AM = Instant.parse("2026-11-30T16:00:00Z"); // 11:00 ET

    @TempDir
    Path tempDir;

    @Test
    void appendsOneRowPerSignalAndSkipsRepeatsOnTheSameDay() {
        TradeSignal stop = new TradeSignal("NVDA", SignalStrength.fixed(Side.SELL, 3, "停損線"),
                TradeSignal.HOLDING, "盤中", new BigDecimal("93"));
        TradeSignal buy = new TradeSignal("GLW", SignalStrength.score(Side.BUY, 2, "突破 20 日高點",
                new SignalStrength.Inputs(new BigDecimal("102"), SignalStrength.Daily.NONE, null)),
                TradeSignal.CANDIDATE, "盤中", new BigDecimal("102"));

        List<List<Object>> rows = SignalLog.append(new ArrayList<>(), List.of(stop, buy), MONDAY_11AM);
        assertEquals(2, rows.size());
        assertEquals(List.of(MONDAY, LocalDateTime.of(2026, 11, 30, 11, 0), "NVDA", "賣出", 3, "強", "停損線",
                "持股賣點", "盤中"), rows.get(0).subList(0, 9));
        assertEquals(new BigDecimal("93"), rows.get(0).get(9));
        assertEquals("固定為強", rows.get(0).get(10));
        assertNull(rows.get(0).get(11));

        // 同一天再響一次（例如冷卻後）不重複記錄；隔天會記
        assertEquals(2, SignalLog.append(rows, List.of(stop), MONDAY_11AM.plusSeconds(3600)).size());
        assertEquals(3, SignalLog.append(rows, List.of(stop), MONDAY_11AM.plusSeconds(86_400)).size());
    }

    @Test
    void forwardsSentSignalsEvenWhenReportsAreDisabled() {
        // AC-7：stock.report.enabled=false 時仍轉交給模擬交易；不寫訊號紀錄
        TradeSignal buy = new TradeSignal("NKE", SignalStrength.fixed(Side.BUY, 2, "便宜區"),
                TradeSignal.CHEAP_ZONE, "收盤", new BigDecimal("37.80"));
        List<List<TradeSignal>> received = new ArrayList<>();
        SignalLog disabled = new SignalLog(new ExcelReportWriter(), false, tempDir.toString(), "signal-log.xlsx");
        disabled.setListeners(List.of((signals, sentAt) -> {
            throw new IllegalStateException("轉交失敗不影響其他對象");
        }, (signals, sentAt) -> received.add(signals)));

        disabled.record(List.of(buy), MONDAY_11AM);
        disabled.record(List.of(), MONDAY_11AM);

        assertEquals(List.of(List.of(buy)), received);
        assertFalse(Files.exists(tempDir.resolve("signal-log.xlsx")));
    }

    @Test
    void fillsForwardReturnsOnceEnoughBarsExist() {
        List<Object> row = new ArrayList<>(List.of(MONDAY, LocalDateTime.of(2026, 11, 30, 16, 30), "AMD", "買進",
                2.0, "中", "突破 20 日高點", "收盤訊號", "收盤"));
        row.add(100.0);
        row.add("基礎 2");
        row.add(null);
        row.add(null);
        row.add(null);
        List<List<Object>> rows = new ArrayList<>(List.of(row));

        // 訊號日之後只有 7 根日 K：補 5 日，10、20 日留空
        AtomicInteger fetches = new AtomicInteger();
        SignalLog.fillReturns(rows, symbol -> {
            fetches.incrementAndGet();
            return bars(MONDAY, 7);
        });
        assertEquals(0, new BigDecimal("0.05").compareTo((BigDecimal) row.get(11))); // 第 5 根收盤 105
        assertNull(row.get(12));

        // 之後再補：已有的值不重算
        SignalLog.fillReturns(rows, symbol -> bars(MONDAY, 25));
        assertEquals(0, new BigDecimal("0.05").compareTo((BigDecimal) row.get(11)));
        assertEquals(0, new BigDecimal("0.10").compareTo((BigDecimal) row.get(12)));
        assertEquals(0, new BigDecimal("0.20").compareTo((BigDecimal) row.get(13)));

        // 都補完的列不再抓日 K
        SignalLog.fillReturns(rows, symbol -> {
            fetches.incrementAndGet();
            return List.of();
        });
        assertEquals(1, fetches.get());
    }

    @Test
    void recordsAndUpdatesTheWorkbook() throws Exception {
        SignalLog signalLog = new SignalLog(new ExcelReportWriter(), true, tempDir.toString(), "signal-log.xlsx");
        signalLog.updateReturns(symbol -> List.of(), MONDAY);
        assertFalse(Files.exists(tempDir.resolve("signal-log.xlsx")), "nothing to update yet");

        signalLog.record(List.of(new TradeSignal("AMD", SignalStrength.fixed(Side.BUY, 2, "portfolio.xlsx 買入價"),
                TradeSignal.PRICE_TARGET, "盤中", new BigDecimal("100"))), MONDAY_11AM);
        signalLog.updateReturns(symbol -> bars(MONDAY, 6), MONDAY.plusDays(8));

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(
                Files.readAllBytes(tempDir.resolve("signal-log.xlsx"))))) {
            Sheet sheet = workbook.getSheet("訊號紀錄");
            assertEquals(1, sheet.getLastRowNum());
            assertEquals("AMD", sheet.getRow(1).getCell(2).getStringCellValue());
            assertEquals(2.0, sheet.getRow(1).getCell(4).getNumericCellValue());
            assertEquals(0.05, sheet.getRow(1).getCell(11).getNumericCellValue(), 1e-9);
            assertNull(sheet.getRow(1).getCell(12));
        }
    }

    /** 訊號日之後的 count 根日 K，第 i 根收盤 100 + i。 */
    private static List<DailyBar> bars(LocalDate signalDate, int count) {
        List<DailyBar> bars = new ArrayList<>();
        bars.add(new DailyBar(signalDate, BigDecimal.TEN, BigDecimal.ONE, new BigDecimal("100"), 0));
        for (int i = 1; i <= count; i++) {
            bars.add(new DailyBar(signalDate.plusDays(i), BigDecimal.TEN, BigDecimal.ONE,
                    new BigDecimal(100 + i), 0));
        }
        return bars;
    }
}
