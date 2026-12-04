package idv.anlick.stock.service;

import idv.anlick.stock.api.TelegramApi;
import idv.anlick.stock.service.QuoteOutageMonitor.Source;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static idv.anlick.stock.service.QuoteOutageMonitor.Source.FINNHUB;
import static idv.anlick.stock.service.QuoteOutageMonitor.Source.YAHOO;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 報價中斷、再提醒、恢復的判斷與訊息（規格 AC-1～AC-6、AC-9、AC-10）。 */
@Timeout(20)
class QuoteOutageMonitorTest {

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final String IDLE_NOTE = "，不含電腦睡眠或沒有檢查的時間";

    private static final String YAHOO_OUTAGE = """
            ⚠️ 報價中斷｜Yahoo
            開始：美東 12/03 10:00／台北 12/03 23:00（已 5 分鐘）
            全部代號都抓不到報價，這些提醒目前沒有檢查：
            ・持股賣點（停損、停利、跌破 20 日低點）、觀察買點、持股財報提醒
            ・盤前盤後警示、盤前盤後買入 / 賣出告警、時段摘要
            ・🧪 模擬交易的成交與出場
            停損停利請自己看券商報價，恢復時會再通知""";
    private static final String FINNHUB_OUTAGE = """
            ⚠️ 報價中斷｜Finnhub
            開始：美東 12/03 10:00／台北 12/03 23:00（已 10 分鐘）
            全部代號都抓不到現價，這些提醒目前沒有檢查：
            ・盤中買入 / 賣出告警（portfolio.xlsx）
            ・帳本網頁與 portfolio-now-prices.csv 的現價也不會更新
            你設的價位請自己看券商報價，恢復時會再通知""";
    private static final String YAHOO_RECOVERY = """
            ✅ 報價恢復｜Yahoo
            開始：美東 12/03 10:00／台北 12/03 23:00
            恢復：美東 12/03 11:30／台北 12/04 00:30
            長度：1 小時 30 分鐘
            中斷期間的訊號沒有檢查，碰到又彈回的價位不會補發，請自己看這段期間的價格""";

    private Instant start = newYork("2026-12-03T10:00");
    private volatile Instant now = start;
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    };
    private final List<String> sent = new CopyOnWriteArrayList<>();
    private final TelegramApi telegram = new TelegramApi() {
        @Override
        public void sendMessage(String text) {
            sent.add(text);
        }
    };
    private QuoteOutageMonitor monitor = monitor(true, 5, 10);

    private QuoteOutageMonitor monitor(boolean enabled, int yahooMinutes, int finnhubMinutes) {
        return new QuoteOutageMonitor(clock, new MarketHoursService(), telegram, enabled, yahooMinutes, finnhubMinutes);
    }

    private static Instant newYork(String dateTime) {
        return LocalDateTime.parse(dateTime).atZone(NEW_YORK).toInstant();
    }

    /** t = 0 改成另一個美東時間，並重新開始。 */
    private void startAt(String dateTime) {
        start = newYork(dateTime);
        sent.clear();
        monitor = monitor(true, 5, 10);
    }

    private void at(long seconds) {
        now = start.plusSeconds(seconds);
    }

    private void fail(Source source, long... seconds) {
        for (long t : seconds) {
            at(t);
            monitor.quoteResult(source, false);
        }
    }

    /** 從 from 到 to（含，秒）每 60 秒失敗一次。 */
    private void failEveryMinute(Source source, long from, long to) {
        for (long t = from; t <= to; t += 60) {
            fail(source, t);
        }
    }

    private void succeed(Source source, long seconds) {
        at(seconds);
        monitor.quoteResult(source, true);
    }

    private static long minutes(long minutes) {
        return minutes * 60;
    }

    /** 目前送出的訊息；換行統一成 \n。 */
    private List<String> messages() {
        return sent.stream().map(text -> text.replace(System.lineSeparator(), "\n")).toList();
    }

    private String line(int message, int line) {
        return messages().get(message).split("\n")[line];
    }

    // ---- AC-1 ----

    @Test
    @DisplayName("AC-1：滿 5 分鐘而且 5 輪才通知，之後 60 分鐘內不再通知")
    void notifiesOnceAfterFiveMinutes() {
        fail(YAHOO, 0, 60, 120, 180, 240, 299);
        assertEquals(0, sent.size());
        fail(YAHOO, 300);
        assertEquals(List.of(YAHOO_OUTAGE), messages());
        failEveryMinute(YAHOO, 360, 3840);
        assertEquals(1, sent.size());
    }

    @Test
    @DisplayName("AC-1：失敗間隔較長時，要等到第 5 輪")
    void needsFiveRounds() {
        fail(YAHOO, 0, 150, 300, 450);
        assertEquals(0, sent.size());
        fail(YAHOO, 600);
        assertEquals(1, sent.size());
        assertTrue(line(0, 1).endsWith("（已 10 分鐘）"), line(0, 1));
    }

    @Test
    @DisplayName("AC-1：每 10 秒一檔逾時，也是 5 分鐘通知")
    void slowTimeoutsCountByMinute() {
        for (long t = 10; t <= 300; t += 10) {
            fail(YAHOO, t);
        }
        assertEquals(0, sent.size());
        fail(YAHOO, 310);
        assertEquals(1, sent.size());
    }

    // ---- AC-2 ----

    @Test
    @DisplayName("AC-2：任何一檔成功就重新計算")
    void anySuccessStartsOver() {
        failEveryMinute(YAHOO, 0, 240);
        succeed(YAHOO, 270);
        failEveryMinute(YAHOO, 300, 540);
        assertEquals(0, sent.size());
        fail(YAHOO, 600);
        assertEquals(1, sent.size());
        assertEquals("開始：美東 12/03 10:05／台北 12/03 23:05（已 5 分鐘）", line(0, 1));
    }

    @Test
    @DisplayName("AC-2：沒有通知過中斷，成功時也沒有恢復通知")
    void noRecoveryWithoutOutage() {
        failEveryMinute(YAHOO, 0, 240);
        succeed(YAHOO, 250);
        assertEquals(0, sent.size());
    }

    // ---- AC-3 ----

    @Test
    @DisplayName("AC-3：60 分鐘後再提醒，恢復時通知一次")
    void remindsAfterAnHourAndReportsRecovery() {
        failEveryMinute(YAHOO, 0, minutes(64));
        assertEquals(1, sent.size());
        fail(YAHOO, minutes(65));
        assertEquals(2, sent.size());
        assertEquals(YAHOO_OUTAGE.replace("報價中斷｜", "報價仍中斷｜").replace("已 5 分鐘", "已 1 小時 5 分鐘"),
                messages().get(1));
        failEveryMinute(YAHOO, minutes(66), minutes(89));
        succeed(YAHOO, minutes(90));
        assertEquals(3, sent.size());
        assertEquals(YAHOO_RECOVERY, messages().get(2));
        succeed(YAHOO, minutes(91));
        succeed(YAHOO, minutes(200));
        assertEquals(3, sent.size());
    }

    @Test
    @DisplayName("恢復後再中斷，要重新滿足門檻，開始時間也重新計算")
    void aSecondOutageIsCountedFromScratch() {
        failEveryMinute(YAHOO, 0, 300);
        succeed(YAHOO, 330);
        failEveryMinute(YAHOO, 360, 600);
        assertEquals(2, sent.size());
        fail(YAHOO, 660);
        assertEquals(3, sent.size());
        assertEquals("⚠️ 報價中斷｜Yahoo", line(2, 0));
        assertEquals("開始：美東 12/03 10:06／台北 12/03 23:06（已 5 分鐘）", line(2, 1));
    }

    // ---- AC-4 ----

    @Test
    @DisplayName("AC-4：還沒通知過就睡眠 3 小時，醒來重新起算")
    void sleepBeforeTheNotice() {
        failEveryMinute(YAHOO, 0, minutes(3));
        failEveryMinute(YAHOO, minutes(183), minutes(187));
        assertEquals(0, sent.size());
        fail(YAHOO, minutes(188));
        assertEquals(1, sent.size());
        assertEquals("開始：美東 12/03 13:03／台北 12/04 02:03（已 5 分鐘）", line(0, 1));
    }

    @Test
    @DisplayName("AC-4：通知過才睡眠，算同一次中斷，長度扣掉睡眠")
    void sleepAfterTheNotice() {
        failEveryMinute(YAHOO, 0, minutes(10));
        assertEquals(1, sent.size());
        failEveryMinute(YAHOO, minutes(190), minutes(194));
        assertEquals(1, sent.size());
        fail(YAHOO, minutes(195));
        assertEquals(2, sent.size());
        assertEquals("⚠️ 報價仍中斷｜Yahoo", line(1, 0));
        assertEquals("開始：美東 12/03 10:00／台北 12/03 23:00（已 15 分鐘" + IDLE_NOTE + "）", line(1, 1));
        succeed(YAHOO, minutes(196));
        assertEquals(3, sent.size());
        assertEquals("恢復：美東 12/03 13:16／台北 12/04 02:16", line(2, 2));
        assertEquals("長度：16 分鐘" + IDLE_NOTE, line(2, 3));
    }

    @Test
    @DisplayName("AC-4：通知過，醒來第一次就成功，立刻通知恢復")
    void recoveryRightAfterSleep() {
        failEveryMinute(YAHOO, 0, minutes(10));
        succeed(YAHOO, minutes(190));
        assertEquals(2, sent.size());
        assertEquals("✅ 報價恢復｜Yahoo", line(1, 0));
        assertEquals("長度：10 分鐘" + IDLE_NOTE, line(1, 3));
    }

    @Test
    @DisplayName("AC-4：只有日 K 請求的期間不是睡眠")
    void dailyBarRequestsAreNotSleep() {
        fail(YAHOO, 0, 60);
        for (long t = 70; t <= 360; t += 10) {
            at(t);
            monitor.requestEnded(YAHOO);
        }
        fail(YAHOO, 370, 430);
        assertEquals(0, sent.size());
        fail(YAHOO, 490);
        assertEquals(1, sent.size());
        assertEquals("開始：美東 12/03 10:00／台北 12/03 23:00（已 8 分鐘）", line(0, 1));
    }

    @Test
    @DisplayName("停頓後先有日 K 請求，報價的連續失敗仍然重新起算，睡眠時間只扣一次")
    void sleepEndingWithADailyBarRequest() {
        failEveryMinute(YAHOO, 0, minutes(3));
        at(minutes(183));
        monitor.requestEnded(YAHOO);
        failEveryMinute(YAHOO, minutes(184), minutes(188));
        assertEquals(0, sent.size());
        fail(YAHOO, minutes(189));
        assertEquals("開始：美東 12/03 13:04／台北 12/04 02:04（已 5 分鐘）", line(0, 1));

        at(minutes(300));
        monitor.requestEnded(YAHOO);
        succeed(YAHOO, minutes(301));
        assertEquals("長度：6 分鐘" + IDLE_NOTE, line(1, 3));
    }

    @ParameterizedTest
    @CsvSource({"180, 10:00", "181, 10:07"})
    @DisplayName("停頓要超過 3 分鐘，剛好 3 分鐘不算")
    void idleLongerThanThreeMinutes(long gap, String expectedStart) {
        // 失敗到第 4 分鐘，隔 gap 秒後再每 60 秒失敗一次直到通知
        failEveryMinute(YAHOO, 0, 240);
        failEveryMinute(YAHOO, 240 + gap, 240 + gap + 300);
        assertEquals(1, sent.size());
        assertTrue(line(0, 1).startsWith("開始：美東 12/03 " + expectedStart), line(0, 1));
    }

    // ---- AC-5 ----

    @ParameterizedTest
    @CsvSource({
            "2026-12-25T10:00, 30", // 休市
            "2026-12-05T10:00, 30", // 週六
            "2026-12-03T20:00, 30",
            "2026-12-03T03:30, 29",
            "2026-12-03T19:56, 30"})
    @DisplayName("AC-5：Yahoo 監控時段外的失敗不算")
    void yahooOutsideMonitoredHours(String from, long lastMinute) {
        startAt(from);
        failEveryMinute(YAHOO, 0, minutes(lastMinute));
        assertEquals(0, sent.size());
    }

    @Test
    @DisplayName("AC-5：Yahoo 03:50 開始失敗，從 04:00 起算")
    void yahooStartsCountingAtFour() {
        startAt("2026-12-03T03:50");
        failEveryMinute(YAHOO, 0, minutes(14));
        assertEquals(0, sent.size());
        fail(YAHOO, minutes(15));
        assertEquals("開始：美東 12/03 04:00／台北 12/03 17:00（已 5 分鐘）", line(0, 1));
        failEveryMinute(YAHOO, minutes(16), minutes(30));
        assertEquals(1, sent.size());
    }

    @Test
    @DisplayName("AC-5：Finnhub 只看交易日的盤中")
    void finnhubOnlyDuringRegularSession() {
        startAt("2026-12-03T09:00");
        failEveryMinute(FINNHUB, 0, minutes(39));
        assertEquals(0, sent.size());
        fail(FINNHUB, minutes(40));
        assertEquals("開始：美東 12/03 09:30／台北 12/03 22:30（已 10 分鐘）", line(0, 1));

        startAt("2026-12-03T16:00");
        failEveryMinute(FINNHUB, 0, minutes(30));
        assertEquals(0, sent.size());

        // 沒有 Yahoo 時段資料時，MarketHoursService 用時鐘判斷，平日的休市日會誤認為盤中
        startAt("2026-12-25T10:00");
        assertTrue(new MarketHoursService().isRegularSession(start));
        failEveryMinute(FINNHUB, 0, minutes(30));
        assertEquals(0, sent.size());
    }

    @Test
    @DisplayName("AC-5：時段外恢復當下就通知，收盤後的時間不算中斷")
    void recoveryOutsideMonitoredHours() {
        startAt("2026-12-03T15:40");
        failEveryMinute(FINNHUB, 0, minutes(9));
        assertEquals(0, sent.size());
        fail(FINNHUB, minutes(10));
        assertEquals(1, sent.size());
        failEveryMinute(FINNHUB, minutes(11), minutes(139));
        assertEquals(1, sent.size());
        succeed(FINNHUB, minutes(140));
        assertEquals(2, sent.size());
        assertEquals("""
                ✅ 報價恢復｜Finnhub
                開始：美東 12/03 15:40／台北 12/04 04:40
                恢復：美東 12/03 18:00／台北 12/04 07:00
                長度：19 分鐘，不含電腦睡眠或沒有檢查的時間
                中斷期間的訊號沒有檢查，碰到又彈回的價位不會補發，請自己看這段期間的價格""", messages().get(1));
    }

    // ---- AC-6 ----

    @Test
    @DisplayName("AC-6：兩個來源分開計算")
    void sourcesAreIndependent() {
        for (long t = 0; t <= 420; t += 60) {
            if (t < 420) {
                fail(YAHOO, t);
            }
            fail(FINNHUB, t);
            assertEquals(t < 300 ? 0 : 1, sent.size(), "t=" + t);
        }
        assertEquals(List.of(YAHOO_OUTAGE), messages());
        succeed(YAHOO, 420);
        assertEquals("✅ 報價恢復｜Yahoo", line(1, 0));
        fail(FINNHUB, 480, 540, 599);
        assertEquals(2, sent.size());
        fail(FINNHUB, 600);
        assertEquals(3, sent.size());
        assertEquals(FINNHUB_OUTAGE, messages().get(2));
    }

    // ---- AC-9 ----

    @Test
    @DisplayName("AC-9：設定值：停用、2 分鐘、0 當作 1")
    void settings() {
        monitor = monitor(false, 5, 10);
        failEveryMinute(YAHOO, 0, minutes(90));
        succeed(YAHOO, minutes(91));
        assertEquals(0, sent.size());

        for (int yahooMinutes : new int[]{2, 0, -3}) {
            sent.clear();
            monitor = monitor(true, yahooMinutes, 10);
            failEveryMinute(YAHOO, 0, 180);
            assertEquals(0, sent.size());
            fail(YAHOO, 240);
            assertEquals(1, sent.size());
        }
    }

    @Test
    @DisplayName("AC-9：不是買賣訊號；監控只依賴時鐘、交易時段與 Telegram（沒有 SignalLog、模擬交易、MuteList）")
    void messagesAreNotSignals() {
        failEveryMinute(YAHOO, 0, minutes(65));
        succeed(YAHOO, minutes(66));
        assertEquals(3, sent.size());
        sent.forEach(text -> assertFalse(SignalStrength.containsTradeSignal(text)));

        Set<Class<?>> collaborators = Arrays.stream(QuoteOutageMonitor.class.getDeclaredFields())
                .filter(field -> !Modifier.isStatic(field.getModifiers()))
                .map(Field::getType)
                .filter(type -> type.getName().startsWith("idv.anlick"))
                .collect(Collectors.toSet());
        assertEquals(Set.of(MarketHoursService.class, TelegramApi.class), collaborators);
    }

    // ---- AC-10 ----

    @RepeatedTest(20)
    @DisplayName("AC-10：3 個執行緒同時回報達標的失敗，只通知一次")
    void concurrentFailuresNotifyOnce() throws Exception {
        failEveryMinute(YAHOO, 0, 240);
        at(300);
        CyclicBarrier barrier = new CyclicBarrier(3);
        List<Thread> threads = IntStream.range(0, 3).mapToObj(i -> new Thread(() -> {
            try {
                barrier.await(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            monitor.quoteResult(YAHOO, false);
        })).toList();
        threads.forEach(Thread::start);
        for (Thread thread : threads) {
            thread.join(Duration.ofSeconds(5).toMillis());
            assertFalse(thread.isAlive());
        }
        assertEquals(List.of(YAHOO_OUTAGE), messages());
    }

    @Test
    @DisplayName("AC-10：監控本身的任何錯誤都不丟給呼叫端")
    void errorsNeverReachTheCaller() {
        TelegramApi broken = new TelegramApi() {
            @Override
            public void sendMessage(String text) {
                sent.add(text);
                throw new IllegalStateException("送不出去");
            }
        };
        monitor = new QuoteOutageMonitor(clock, new MarketHoursService(), broken, true, 5, 10);
        assertDoesNotThrow(() -> {
            failEveryMinute(YAHOO, 0, 600);
            succeed(YAHOO, 660);
        });
        // 出錯也算通知過，不會每次失敗都重送
        assertEquals(2, sent.size());

        monitor = new QuoteOutageMonitor(null, null, null, true, 5, 10);
        assertDoesNotThrow(() -> {
            monitor.quoteResult(FINNHUB, false);
            monitor.quoteResult(FINNHUB, true);
            monitor.requestEnded(FINNHUB);
        });
    }

    // ---- 規格階段 4 AC-15：Finnhub 訊息的現價那一行依 csv-export-enabled ----

    @Test
    @DisplayName("階段 4 AC-15：csv-export-enabled=true → 「帳本網頁與 portfolio-now-prices.csv 的現價也不會更新」，其他行不變")
    void finnhubLineWithCsv() {
        monitor = new QuoteOutageMonitor(clock, new MarketHoursService(), telegram, true, 5, 10, true);
        fail(FINNHUB, 0, 60, 120, 180, 240, 300, 360, 420, 480, 540, 600);
        assertEquals(List.of(FINNHUB_OUTAGE), messages());
    }

    @Test
    @DisplayName("階段 4 AC-15：csv-export-enabled=false → 「帳本網頁的現價也不會更新」，其他行不變")
    void finnhubLineWithoutCsv() {
        monitor = new QuoteOutageMonitor(clock, new MarketHoursService(), telegram, true, 5, 10, false);
        fail(FINNHUB, 0, 60, 120, 180, 240, 300, 360, 420, 480, 540, 600);
        assertEquals(List.of(FINNHUB_OUTAGE.replace("・帳本網頁與 portfolio-now-prices.csv 的現價也不會更新",
                "・帳本網頁的現價也不會更新")), messages());
        assertTrue(messages().get(0).contains("\n・帳本網頁的現價也不會更新\n"));
    }
}
