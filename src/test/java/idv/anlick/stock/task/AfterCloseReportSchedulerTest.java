package idv.anlick.stock.task;

import idv.anlick.stock.model.DailyBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AfterCloseReportSchedulerTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 30);

    @Test
    void snapshotUsesTodaysCloseAndAtrForTheLines() {
        PortfolioSheetReader.Holding holding = new PortfolioSheetReader.Holding("AMD",
                new BigDecimal("10"), new BigDecimal("100"));

        ReportExporter.HoldingSnapshot snapshot = AfterCloseReportScheduler.snapshot(holding,
                bars(MONDAY), MONDAY, new BigDecimal("1.5"), new BigDecimal("3"), null);

        assertEquals(0, new BigDecimal("104").compareTo(snapshot.close()));
        assertEquals(0, new BigDecimal("100").compareTo(snapshot.previousClose()));
        // 每根日 K 的真實波幅都是 2（最後一根 105−100 = 5）→ ATR = (13×2 + 5) / 14 ≈ 2.2143
        BigDecimal atr = new BigDecimal("2.2143");
        assertEquals(0, atr.compareTo(snapshot.atr()));
        assertEquals(0, new BigDecimal("100").subtract(atr.multiply(new BigDecimal("1.5")))
                .compareTo(snapshot.stopLine()));
        assertEquals(0, new BigDecimal("100").add(atr.multiply(new BigDecimal("3")))
                .compareTo(snapshot.takeProfitLine()));
        assertNull(snapshot.ma50(), "only 31 bars");

        // 沒有今天的日 K（休市或資料未更新）時只留持股資料
        ReportExporter.HoldingSnapshot holiday = AfterCloseReportScheduler.snapshot(holding,
                bars(MONDAY.minusDays(3)), MONDAY, new BigDecimal("1.5"), new BigDecimal("3"), null);
        assertNull(holiday.close());
        assertNull(holiday.stopLine());
    }

    /** 30 根收盤 100（高 101、低 99），最後一根（lastDate）收 104。 */
    private static List<DailyBar> bars(LocalDate lastDate) {
        List<DailyBar> bars = new ArrayList<>();
        for (int i = 30; i >= 1; i--) {
            bars.add(new DailyBar(lastDate.minusDays(i), new BigDecimal("101"), new BigDecimal("99"),
                    new BigDecimal("100"), 0));
        }
        bars.add(new DailyBar(lastDate, new BigDecimal("105"), new BigDecimal("100"), new BigDecimal("104"), 0));
        return bars;
    }
}
