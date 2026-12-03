package idv.anlick.stock.task;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.service.StockPriceProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 盤中告警寫進 log，不用 System.out（規格 AC-14）。 */
class SchedulerLogTest {

    @Test
    @DisplayName("AC-14：告警有 1 筆 INFO 含訊息全文；Telegram 內容與冷卻不變")
    void alertsAreLogged() {
        StockPriceProvider prices = mock(StockPriceProvider.class);
        TelegramApi telegram = mock(TelegramApi.class);
        when(prices.getCurrentPrice("NKE")).thenReturn(Optional.of(new BigDecimal("35.03")));
        Scheduler scheduler = new Scheduler();
        ReflectionTestUtils.setField(scheduler, "notifyCountdownTime", 360_000L);
        ReflectionTestUtils.setField(scheduler, "stockPriceProvider", prices);
        ReflectionTestUtils.setField(scheduler, "telegramApi", telegram);
        ReflectionTestUtils.setField(scheduler, "clock",
                Clock.fixed(Instant.parse("2026-12-03T15:00:00Z"), ZoneOffset.UTC));
        Scheduler.StockInfo info =
                new Scheduler.StockInfo("NKE", new BigDecimal("0.005"), null, new BigDecimal("32"));

        Logger logger = (Logger) LoggerFactory.getLogger(Scheduler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertTrue(scheduler.checkAndNotify(info));
            // 冷卻中：不再通知，也不再寫 log
            assertFalse(scheduler.checkAndNotify(info));
        } finally {
            logger.detachAppender(appender);
        }

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(telegram, times(1)).sendMessage(message.capture());
        assertTrue(message.getValue().startsWith("🔴 賣出訊號｜強度 "), message.getValue());
        assertTrue(message.getValue().contains("NKE 賣出告警: 賣出價=32, 現價=35.03, 漲幅=0.0947"), message.getValue());
        assertEquals(1, appender.list.size());
        assertEquals(Level.INFO, appender.list.get(0).getLevel());
        assertTrue(appender.list.get(0).getFormattedMessage().contains(message.getValue()));
    }

    @Test
    @DisplayName("AC-14：主程式碼只有 FinnhubDemo 使用 System.out")
    void onlyTheDemoPrintsToTheConsole() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            List<String> users = files.filter(file -> file.toString().endsWith(".java"))
                    .filter(file -> read(file).contains("System.out"))
                    .map(file -> file.getFileName().toString())
                    .toList();
            assertEquals(List.of("FinnhubDemo.java"), users);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
