package idv.anlick.stock.api;

import ch.qos.logback.classic.Level;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.scheduling.annotation.Async;
import org.springframework.test.util.ReflectionTestUtils;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static idv.anlick.stock.api.TelegramFixture.TOKEN;
import static idv.anlick.stock.api.TelegramFixture.response;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 依序送出、重試、放棄、關閉、遮蔽 token、長訊息的送出（規格 AC-1～AC-12、AC-14～AC-18、AC-24～AC-26）。 */
@Timeout(20)
@ExtendWith(OutputCaptureExtension.class)
class TelegramDeliveryTest {

    private static final String RATE_LIMITED_7 = "{\"ok\":false,\"error_code\":429,"
            + "\"description\":\"Too Many Requests: retry after 7\",\"parameters\":{\"retry_after\":7}}";
    private static final String ENCODED_TOKEN = "123456%3ATEST-token_abc";
    private static final String BOT_URL = "https://api.telegram.org/bot";
    private static final String TOKEN_URL = BOT_URL + TOKEN + "/sendMessage";

    private TelegramFixture f = new TelegramFixture();

    @AfterEach
    void close() {
        f.close();
    }

    private void use(TelegramFixture fixture) {
        f.close();
        f = fixture;
    }

    /** M1～Mn 都在現在進佇列。 */
    private void send(int n) {
        messages(n).forEach(f.api::sendMessage);
    }

    private static List<String> messages(int n) {
        return IntStream.rangeClosed(1, n).mapToObj(i -> "M" + i).toList();
    }

    /** 依呼叫次數回應指定訊息，用完後一直回 200；其他訊息都回 200。 */
    private void respondTo(String text, TelegramFixture.Http... responses) {
        AtomicInteger index = new AtomicInteger();
        f.http = call -> text.equals(call.text()) && index.get() < responses.length
                ? responses[index.getAndIncrement()].respond(call) : response(200);
    }

    private static TelegramFixture.Http status(int status) {
        return call -> response(status);
    }

    private static TelegramFixture.Http status(int status, String body) {
        return call -> response(status, body);
    }

    private static TelegramFixture.Http failing(Exception e) {
        return call -> {
            throw e;
        };
    }

    private static String retryAfter(Object value) {
        return "{\"ok\":false,\"error_code\":429,\"parameters\":{\"retry_after\":" + value + "}}";
    }

    private static List<Double> seconds(double... values) {
        return Arrays.stream(values).boxed().toList();
    }

    /** 三段的訊息：三個區塊各約 3,000 字，中間是空行。 */
    private static String threeSegments(String firstLine) {
        return firstLine + "\n" + "a".repeat(2900) + "\r\n\r\n" + "b".repeat(3000) + "\r\n\r\n" + "c".repeat(3000);
    }

    /** 最後一行：分段的標記，或沒分段的訊息本身。 */
    private static String lastLine(String text) {
        return text.substring(text.lastIndexOf('\n') + 1);
    }

    private List<String> sentLastLines() {
        return f.texts().stream().map(TelegramDeliveryTest::lastLine).toList();
    }

    // ---- 依序與不卡呼叫端 ----

    @Test
    @DisplayName("AC-1：依進入順序送出，兩次嘗試間隔 1 秒；間隔早就過了就立刻送")
    void messagesAreSentInOrderWithAnInterval() {
        send(5);
        f.drain();
        assertEquals(messages(5), f.texts());
        assertEquals(seconds(0, 1, 2, 3, 4), f.times());

        f.at(10);
        f.api.sendMessage("M6");
        f.drain();
        assertEquals(seconds(10), f.times("M6"));
    }

    @Test
    @DisplayName("AC-1：間隔從上一次嘗試結束起算")
    void theIntervalStartsWhenTheAttemptEnds() {
        f.http = call -> {
            f.advance(Duration.ofSeconds(3));
            return response(200);
        };
        send(2);
        f.drain();
        assertEquals(seconds(0, 4), f.times());
    }

    @Test
    @DisplayName("影響範圍：系統時鐘往回調時，一次等待不超過應等的秒數")
    void clockMovingBackwardsDoesNotLengthenTheWait() {
        f.at(5000);
        f.api.sendMessage("M1");
        f.drain();
        f.at(1400);
        f.api.sendMessage("M2");
        f.drain();
        assertEquals(List.of(Duration.ofSeconds(1)), f.sleeps);
        assertEquals(seconds(5000, 1401), f.times());
    }

    @Test
    @DisplayName("AC-2：HTTP 卡住時呼叫端照樣立刻返回，放行後依呼叫順序送出；沒有 @Async")
    void callersNeverWaitForHttp() throws Exception {
        use(TelegramFixture.threaded());
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch sent = new CountDownLatch(3);
        f.http = call -> {
            release.await();
            sent.countDown();
            return response(200);
        };

        assertTimeout(Duration.ofSeconds(2), () -> {
            f.api.sendMessage("M1");
            f.api.sendSilentMessage("M2");
            f.api.sendMessage("M3");
        });
        release.countDown();

        assertTrue(sent.await(5, TimeUnit.SECONDS));
        assertEquals(messages(3), f.texts());
        assertFalse(TelegramApi.class.isAnnotationPresent(Async.class));
        for (Method method : TelegramApi.class.getDeclaredMethods()) {
            assertFalse(method.isAnnotationPresent(Async.class), method.getName());
        }
    }

    @Test
    @DisplayName("AC-3：多個執行緒同時呼叫，每則剛好一次，同一個執行緒的順序不變，HTTP 一次只有一個")
    void concurrentCallersKeepTheirOwnOrder() throws Exception {
        use(TelegramFixture.threaded());
        CountDownLatch sent = new CountDownLatch(200);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maxRunning = new AtomicInteger();
        f.http = call -> {
            maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
            Thread.yield();
            running.decrementAndGet();
            sent.countDown();
            return response(200);
        };

        CountDownLatch start = new CountDownLatch(1);
        List<Thread> callers = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            String name = "T" + t + "-";
            Thread caller = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    return;
                }
                IntStream.range(0, 25).forEach(i -> f.api.sendMessage(name + i));
            });
            caller.start();
            callers.add(caller);
        }
        start.countDown();
        for (Thread caller : callers) {
            caller.join();
        }

        assertTrue(sent.await(10, TimeUnit.SECONDS));
        assertEquals(200, f.calls.size());
        assertEquals(1, maxRunning.get());
        assertEquals(1, f.calls.stream().map(TelegramFixture.Call::thread).distinct().count());
        for (int t = 0; t < 8; t++) {
            String name = "T" + t + "-";
            assertEquals(IntStream.range(0, 25).mapToObj(i -> name + i).toList(),
                    f.texts().stream().filter(text -> text.startsWith(name)).toList());
        }
    }

    // ---- 重試 ----

    @Test
    @DisplayName("AC-4：429 等 retry_after 秒後重試，兩次的內容相同")
    void rateLimitWaitsForRetryAfter() {
        respondTo("M1", status(429, RATE_LIMITED_7));
        send(2);
        f.drain();
        assertEquals(seconds(0, 7), f.times("M1"));
        assertEquals(seconds(8), f.times("M2"));
        assertEquals(f.calls.get(0).body(), f.calls.get(1).body());
        assertEquals(1, f.warns().size());
        assertEquals(0, f.errors().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<html>", "{}", "{\"parameters\":{}}", "{\"parameters\":5}",
            "{\"parameters\":{\"retry_after\":0}}", "{\"parameters\":{\"retry_after\":-1}}",
            "{\"parameters\":{\"retry_after\":\"abc\"}}", "{\"parameters\":{\"retry_after\":\"7\"}}",
            "{\"parameters\":{\"retry_after\":7.5}}", "{\"parameters\":{\"retry_after\":null}}"})
    @DisplayName("AC-5：429 沒有可用的 retry_after 時改用一般重試間隔")
    void rateLimitWithoutRetryAfterUsesTheRegularDelay(String body) {
        respondTo("M1", status(429, body));
        send(1);
        f.drain();
        assertEquals(seconds(0, 2), f.times());
        assertEquals(0, f.errors().size());
    }

    @Test
    @DisplayName("AC-5：429 沒有回應內容（null）")
    void rateLimitWithoutBodyUsesTheRegularDelay() {
        respondTo("M1", status(429, null));
        send(1);
        f.drain();
        assertEquals(seconds(0, 2), f.times());
    }

    @Test
    @DisplayName("需求 A.3：retry_after 數值過大不丟例外，後面的訊息仍會送出")
    void hugeRetryAfterDoesNotBreakTheQueue() {
        for (String value : List.of("2147483648", "9223372036854775807", "1" + "0".repeat(60))) {
            use(new TelegramFixture());
            respondTo("M1", status(429, retryAfter(value)));
            send(2);
            f.drain();
            assertEquals(1, f.times("M1").size());
            assertEquals(1, f.errors().size());
            assertEquals(seconds(Integer.MAX_VALUE), f.times("M2"));
        }
    }

    @Test
    @DisplayName("AC-6：等待 2、5、15 秒，後面的訊息跟著晚到")
    void regularDelaysGrow() {
        TelegramFixture.Http refused = failing(new ConnectException("refused"));
        respondTo("M1", refused, refused, refused);
        send(3);
        f.drain();
        assertEquals(seconds(0, 2, 7, 22), f.times("M1"));
        assertEquals(seconds(23), f.times("M2"));
        assertEquals(seconds(24), f.times("M3"));
        assertEquals(3, f.warns().size());
        assertEquals(0, f.errors().size());
    }

    static Stream<TelegramFixture.Http> retryableFailures() {
        return Stream.of(failing(new ConnectException("refused")),
                failing(new HttpConnectTimeoutException("connect timed out")),
                failing(new HttpTimeoutException("timed out")),
                failing(new SSLHandshakeException("bad certificate")),
                failing(new IOException("Connection reset")),
                failing(new TimeoutException()),
                failing(new ExecutionException(new ConnectException("refused"))),
                failing(new RuntimeException(new CompletionException(new TimeoutException("late")))),
                status(500), status(502), status(503), status(504));
    }

    @ParameterizedTest
    @MethodSource("retryableFailures")
    @DisplayName("AC-7：連線錯誤、逾時、5xx 都在 2 秒後重試")
    void networkAndServerErrorsAreRetried(TelegramFixture.Http failure) {
        respondTo("M1", failure);
        send(1);
        f.drain();
        assertEquals(seconds(0, 2), f.times());
        assertEquals(1, f.warns().size());
        assertEquals(0, f.errors().size());
    }

    @Test
    @DisplayName("AC-8：用 retry_after 等的那次不算一般重試間隔")
    void retryAfterDoesNotUseUpARegularDelay() {
        respondTo("M1", status(503), status(429, RATE_LIMITED_7), status(503));
        send(1);
        f.drain();
        assertEquals(seconds(0, 2, 9, 14), f.times());
    }

    static Stream<TelegramFixture.Http> permanentFailures() {
        return Stream.of(status(400), status(401), status(403), status(404), status(302), status(101),
                failing(new IllegalArgumentException("bad url")), failing(new IllegalStateException("broken")),
                // Error 與沒有回應也不能讓送出執行緒停掉
                call -> {
                    throw new StackOverflowError();
                },
                call -> null);
    }

    @ParameterizedTest
    @MethodSource("permanentFailures")
    @DisplayName("AC-9：其他失敗只嘗試 1 次就放棄，下一則照常送出")
    void otherFailuresAreGivenUpImmediately(TelegramFixture.Http failure) {
        respondTo("M1", failure, failure);
        send(2);
        f.drain();
        assertEquals(seconds(0), f.times("M1"));
        assertEquals(seconds(1), f.times("M2"));
        assertEquals(0, f.warns().size());
        assertEquals(1, f.errors().size());
    }

    @Test
    @DisplayName("AC-10：30 分鐘期限（剛好等於期限仍嘗試、過了期限仍嘗試一次）")
    void messagesAreGivenUpAfterTheDeadline() {
        f.http = call -> {
            if (call.t() == 1012) {
                f.api.sendMessage("M4");
            }
            return response("M4".equals(call.text()) ? 200 : 503);
        };
        send(3);
        f.drain();

        List<Double> first = new ArrayList<>(seconds(0, 2, 7, 22));
        for (double t = 52; t <= 1792; t += 60) {
            first.add(t);
        }
        assertEquals(34, first.size());
        assertEquals(first, f.times("M1"));
        assertEquals(seconds(1793, 1795, 1800), f.times("M2"));
        assertEquals(seconds(1801), f.times("M3"));
        assertEquals(seconds(1802), f.times("M4"));
        // M1 33 行、M2 2 行
        assertEquals(35, f.warns().size());
        List<String> errors = f.errors();
        assertEquals(3, errors.size());
        assertTrue(errors.get(0).endsWith("\nM1") && errors.get(0).contains("嘗試次數 34，"));
        assertTrue(errors.get(1).endsWith("\nM2") && errors.get(1).contains("嘗試次數 3，"));
        assertTrue(errors.get(2).endsWith("\nM3") && errors.get(2).contains("嘗試次數 1，"));
    }

    @Test
    @DisplayName("AC-11：retry_after 超過期限就立刻放棄，下一段等 retry_after 過了才送")
    void retryAfterBeyondTheDeadlineBlocksTheNextMessage() {
        respondTo("M1", status(429, retryAfter(3600)));
        send(2);
        f.drain();
        assertEquals(List.of("M1", "M2"), f.texts());
        assertEquals(seconds(0, 3600), f.times());
        assertEquals(0, f.warns().size());
        assertEquals(1, f.errors().size());
        // t=0 就放棄，不是等到期限才放棄
        assertEquals(f.clock.instant().minusSeconds(3600), f.givenUpAt.get(0));

        use(new TelegramFixture());
        respondTo("M1", status(429, retryAfter(1800)));
        send(1);
        f.drain();
        assertEquals(seconds(0, 1800), f.times());
        assertEquals(0, f.errors().size());
    }

    @Test
    @DisplayName("AC-12：retry-timeout、send-interval 生效，負數當作 0")
    void settingsAreUsed() {
        for (Duration timeout : List.of(Duration.ZERO, Duration.ofMinutes(-5))) {
            use(new TelegramFixture(timeout, Duration.ofSeconds(1)));
            respondTo("M1", status(503));
            send(2);
            f.drain();
            assertEquals(seconds(0), f.times("M1"));
            assertEquals(seconds(1), f.times("M2"));
            assertEquals(1, f.errors().size());
        }

        use(new TelegramFixture(Duration.ofMinutes(30), Duration.ofSeconds(3)));
        respondTo("M1", status(503));
        send(2);
        f.drain();
        assertEquals(seconds(0, 3), f.times("M1"));
        assertEquals(seconds(6), f.times("M2"));

        use(new TelegramFixture(Duration.ofMinutes(30), Duration.ofSeconds(-3)));
        send(3);
        f.drain();
        assertEquals(seconds(0, 0, 0), f.times());
        assertEquals(List.of(), f.sleeps);
    }

    // ---- log 與 token ----

    @Test
    @DisplayName("AC-14：放棄寫一筆 ERROR，含原因、嘗試次數、全文；stderr 沒有輸出")
    void givingUpLogsTheWholeMessage(CapturedOutput output) {
        String text = "🔴 賣出訊號｜強度 ★★★ 強\n持股停損 AAA（盤中）\n現價 90.00";
        respondTo(text, status(400,
                "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: chat not found\"}"));
        f.api.sendMessage(text);
        f.drain();

        assertEquals(1, f.errors().size());
        String error = f.errors().get(0);
        assertTrue(error.contains("400"));
        assertTrue(error.contains("chat not found"));
        assertTrue(error.contains("嘗試次數 1，"));
        assertTrue(error.contains(text));
        assertEquals("", output.getErr());
    }

    @Test
    @DisplayName("AC-14：每次重試寫一行 WARN，含原因、第幾次嘗試、幾秒後重試")
    void retryingLogsOneLine() {
        respondTo("M1", status(503, "<html>\r\n  <body>Service\r\nUnavailable</body></html>"));
        send(1);
        f.drain();

        assertEquals(1, f.warns().size());
        String warn = f.warns().get(0);
        assertTrue(warn.contains("503"));
        assertTrue(warn.contains("Unavailable"));
        assertTrue(warn.contains("第 1 次嘗試"));
        assertTrue(warn.contains("2 秒"));
        assertEquals(1, warn.lines().count());
    }

    @Test
    @DisplayName("需求 A.6：回應內容最多 500 字；例外寫類別名稱、訊息與 cause")
    void reasonsAreShortAndComplete() {
        respondTo("M1", status(400, "x".repeat(2000)));
        send(1);
        f.drain();
        assertTrue(f.errors().get(0).contains("x".repeat(500)));
        assertFalse(f.errors().get(0).contains("x".repeat(501)));

        respondTo("M2", failing(new IllegalStateException("outer", new IllegalArgumentException("inner"))));
        f.api.sendMessage("M2");
        f.drain();
        assertTrue(f.errors().get(1).contains("java.lang.IllegalStateException: outer"));
        assertTrue(f.errors().get(1).contains("java.lang.IllegalArgumentException: inner"));
    }

    private void assertTokenHidden(CapturedOutput output) {
        for (String all : List.of(f.allLogs(), output.getAll())) {
            assertFalse(all.contains(TOKEN), "token");
            assertFalse(all.contains(ENCODED_TOKEN), "encoded token");
            assertFalse(all.contains("123456"), "part of the token");
            assertFalse(all.contains("TEST-token"), "part of the token");
            assertTrue(all.contains("***"));
        }
    }

    static Stream<TelegramFixture.Http> failuresWithToken() {
        // token 從第 490 字開始，剛好跨過 500 字的截短位置
        String acrossTheLimit = "x".repeat(490 - BOT_URL.length()) + TOKEN_URL;
        return Stream.of(
                failing(new IOException("cannot reach " + TOKEN_URL)),
                failing(new IOException("failed", new RuntimeException(TOKEN_URL))),
                failing(new IOException(new RuntimeException(TOKEN_URL))),
                failing(new IllegalStateException(BOT_URL + ENCODED_TOKEN)),
                failing(new IllegalStateException(BOT_URL + ENCODED_TOKEN.replace("%3A", "%3a"))),
                status(502, "<a href=\"" + TOKEN_URL + "\">"),
                status(400, "<a href=\"" + TOKEN_URL + "\">"),
                status(502, acrossTheLimit),
                status(400, acrossTheLimit));
    }

    @ParameterizedTest
    @MethodSource("failuresWithToken")
    @DisplayName("AC-15：失敗原因裡的 token（含 URL 編碼）都換成 ***，WARN 與 ERROR 都一樣")
    void tokenInFailuresIsMasked(TelegramFixture.Http failure, CapturedOutput output) {
        f.http = failure;
        send(1);
        f.drain();
        assertEquals(1, f.errors().size());
        Stream.concat(f.warns().stream(), f.errors().stream()).forEach(line -> assertTrue(line.contains("***"), line));
        assertTokenHidden(output);
    }

    @Test
    @DisplayName("AC-15：訊息全文裡的 token 在 ERROR 與關閉時的 WARN 都遮蔽，送給 Telegram 的內容不變")
    void tokenInMessagesIsMaskedOnlyInLogs(CapturedOutput output) {
        String text = "網址 " + TOKEN_URL;
        String masked = "網址 " + BOT_URL + "***/sendMessage";
        f.http = status(400);
        f.api.sendMessage(text);
        f.drain();
        assertEquals(List.of(text), f.texts());
        assertTrue(f.errors().get(0).endsWith("\n" + masked));

        f.api.sendMessage(text);
        f.api.shutdown();
        f.api.sendMessage(text);
        assertEquals(2, f.warns().size());
        f.warns().forEach(warn -> assertTrue(warn.endsWith("\n" + masked)));
        assertTokenHidden(output);
    }

    @Test
    @DisplayName("AC-15：token 讓網址格式錯誤時直接放棄，log 看不到 token")
    void tokenInInvalidUrlIsMasked(CapturedOutput output) {
        f.token("123 456:TEST");
        send(1);
        f.drain();
        assertEquals(List.of(), f.calls);
        assertEquals(1, f.errors().size());
        assertTrue(f.errors().get(0).contains("IllegalArgumentException"));
        assertTrue(f.errors().get(0).contains("***"));
        assertFalse(f.allLogs().contains("123 456:TEST"));
        assertFalse(output.getAll().contains("123 456:TEST"));
    }

    @Test
    @DisplayName("AC-15：token 是空字串時不做替換")
    void emptyTokenMasksNothing() {
        f.token("");
        f.http = status(400, "Bad Request");
        f.api.sendMessage("現價 90.00");
        f.drain();
        assertTrue(f.errors().get(0).endsWith("\n現價 90.00"));
        assertFalse(f.errors().get(0).contains("***"));
    }

    @Test
    void tokenMaskHandlesEveryEncodedForm() {
        assertEquals("a***b***c", TokenMask.mask("12:ab_c", "a12:ab_cb12%3aab%5Fcc"));
        assertEquals("***", TokenMask.mask("1 2", "1+2"));
        assertEquals("***", TokenMask.mask("1:2", "1%253A2"));
        assertEquals("abc", TokenMask.mask("", "abc"));
        assertEquals("abc", TokenMask.mask(null, "abc"));
        assertEquals("$0\\", TokenMask.mask("t", "$0\\"));
    }

    // ---- 關閉與停用 ----

    /** 關閉後 5 秒內返回，執行緒已結束，之後沒有 HTTP，也沒有 ERROR。 */
    private void shutdownAndCheck(Thread sender) {
        int calls = f.calls.size();
        assertTimeout(Duration.ofSeconds(5), () -> f.api.shutdown());
        assertFalse(sender.isAlive());
        assertEquals(calls, f.calls.size());
        assertEquals(0, f.errors().size());
    }

    private String shutdownWarning(int segments) {
        List<String> warns = f.warns().stream().filter(warn -> warn.startsWith("Telegram 關閉")).toList();
        assertEquals(1, warns.size());
        assertTrue(warns.get(0).lines().findFirst().orElseThrow().contains(segments + " 段"));
        return warns.get(0);
    }

    private void assertListsMessages(String warn, int n) {
        messages(n).forEach(text -> assertTrue(warn.lines().anyMatch(text::equals), text));
    }

    /** 等待時卡住，直到被中斷。 */
    private static TelegramFixture blockedWhileSleeping(CountDownLatch sleeping, AtomicReference<Thread> sender) {
        return TelegramFixture.threaded(duration -> {
            sender.set(Thread.currentThread());
            sleeping.countDown();
            new CountDownLatch(1).await();
        });
    }

    private CountDownLatch blockHttp() {
        CountDownLatch sending = new CountDownLatch(1);
        f.http = call -> {
            sending.countDown();
            new CountDownLatch(1).await();
            return response(200);
        };
        return sending;
    }

    @Test
    @DisplayName("AC-16：等重試時關閉，三段全文都寫進 WARN；關閉後的訊息不送、寫 WARN")
    void closingWhileWaitingForARetry() throws Exception {
        CountDownLatch sleeping = new CountDownLatch(1);
        AtomicReference<Thread> sender = new AtomicReference<>();
        use(blockedWhileSleeping(sleeping, sender));
        f.http = status(503);
        send(3);
        assertTrue(sleeping.await(5, TimeUnit.SECONDS));

        shutdownAndCheck(sender.get());
        assertListsMessages(shutdownWarning(3), 3);

        String late = "M4\n" + "a".repeat(5000);
        f.api.sendMessage(late);
        assertEquals(1, f.calls.size());
        assertTrue(f.warns().get(f.warns().size() - 1).endsWith("\n" + late));
    }

    @Test
    @DisplayName("AC-16：HTTP 卡住時關閉")
    void closingWhileSending() throws Exception {
        use(TelegramFixture.threaded());
        CountDownLatch sending = blockHttp();
        send(3);
        assertTrue(sending.await(5, TimeUnit.SECONDS));

        shutdownAndCheck(f.calls.get(0).thread());
        assertListsMessages(shutdownWarning(3), 3);
    }

    @Test
    @DisplayName("AC-16：已經送出的段不列")
    void closingInTheMiddleOfALongMessage() throws Exception {
        CountDownLatch sleeping = new CountDownLatch(1);
        AtomicReference<Thread> sender = new AtomicReference<>();
        use(blockedWhileSleeping(sleeping, sender));
        f.api.sendMessage(threeSegments("📋 每日簡報"));
        assertTrue(sleeping.await(5, TimeUnit.SECONDS));

        shutdownAndCheck(sender.get());
        assertEquals(List.of("（1/3）"), sentLastLines());
        String warn = shutdownWarning(2);
        assertFalse(warn.contains("（1/3）"));
        assertTrue(warn.contains("b".repeat(3000) + "\n（2/3）"));
        assertTrue(warn.contains("c".repeat(3000) + "\n（3/3）"));
    }

    @Test
    @DisplayName("AC-16：佇列是空的就不寫 WARN")
    void closingAnEmptyQueueLogsNothing() throws Exception {
        use(TelegramFixture.threaded());
        send(1);
        // 送完 M1、回到等新訊息
        while (f.calls.isEmpty() || f.calls.get(0).thread().getState() != Thread.State.WAITING) {
            Thread.sleep(5);
        }
        shutdownAndCheck(f.calls.get(0).thread());
        assertEquals(List.of(), f.warns());

        // 從來沒送過訊息；重複關閉也沒關係
        use(new TelegramFixture());
        f.api.shutdown();
        f.api.shutdown();
        assertEquals(List.of(), f.events);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-17：Spring context 關閉時自動收尾；設定值傳得進去")
    void springContextClosesTheQueue(boolean enabled) {
        assertTimeout(Duration.ofSeconds(5), () -> {
            AtomicReference<TelegramApi> api = new AtomicReference<>();
            new ApplicationContextRunner()
                    .withInitializer(context -> context.getBeanFactory()
                            .setConversionService(ApplicationConversionService.getSharedInstance()))
                    .withBean(Clock.class, () -> f.clock)
                    .withBean(TelegramApi.class)
                    .withPropertyValues("telegram.enabled=" + enabled, "telegram.token=t", "telegram.chat-id=42",
                            "telegram.url=https://example.invalid/bot%s", "telegram.retry-timeout=45m",
                            "telegram.send-interval=250ms")
                    .run(context -> {
                        api.set(context.getBean(TelegramApi.class));
                        Object queue = ReflectionTestUtils.getField(api.get(), "queue");
                        assertNotNull(queue);
                        assertEquals(Duration.ofMinutes(45), ReflectionTestUtils.getField(queue, "retryTimeout"));
                        assertEquals(Duration.ofMillis(250), ReflectionTestUtils.getField(queue, "sendInterval"));
                    });
            assertEquals(List.of(), f.events);
            // 已經收尾：不送，只寫 WARN（停用時只寫 debug）
            api.get().sendMessage("M1");
            assertEquals(enabled ? 1 : 0, f.warns().size());
            assertEquals(enabled ? 0 : 1, f.logs(Level.DEBUG).size());
        });
    }

    @Test
    @DisplayName("AC-17：context 關閉時有訊息卡在送出中，也會在 5 秒內結束並寫 WARN；送出執行緒是 daemon")
    void springContextClosesWhileSending() throws Exception {
        use(TelegramFixture.threaded());
        CountDownLatch sending = blockHttp();
        assertTimeout(Duration.ofSeconds(5), () -> new ApplicationContextRunner()
                .withBean(TelegramApi.class, () -> f.api)
                .withPropertyValues("telegram.token=t", "telegram.chat-id=42",
                        "telegram.url=https://example.invalid/bot%s")
                .run(context -> {
                    context.getBean(TelegramApi.class).sendMessage("M1");
                    assertTrue(sending.await(5, TimeUnit.SECONDS));
                }));
        assertTrue(f.calls.get(0).thread().isDaemon());
        assertFalse(f.calls.get(0).thread().isAlive());
        assertListsMessages(shutdownWarning(1), 1);
    }

    @Test
    @DisplayName("AC-18：telegram.enabled=false 不送、不進佇列，每次呼叫一行 debug，關閉時沒有 WARN")
    void disabledNeverQueuesAnything() {
        ReflectionTestUtils.setField(f.api, "enabled", false);
        f.api.sendMessage("a".repeat(5000));
        f.api.sendSilentMessage("M2");
        Collection<?> queued = (Collection<?>) ReflectionTestUtils.getField(f.queue, "queue");
        assertNotNull(queued);
        assertTrue(queued.isEmpty());
        f.drain();
        f.api.shutdown();

        assertEquals(List.of(), f.calls);
        assertEquals(2, f.logs(Level.DEBUG).size());
        assertEquals(2, f.events.size());
    }

    // ---- 長訊息 ----

    @Test
    @DisplayName("AC-24：是否靜音看整則訊息，各段一致")
    void everySegmentRingsOrIsSilentTogether() {
        String buy = threeSegments("🟢 買進訊號｜強度 ★★☆ 中");
        f.api.sendMessage(buy);
        f.drain();
        assertEquals(3, f.calls.size());
        assertTrue(f.calls.stream().noneMatch(TelegramFixture.Call::hasSilentField));
        assertEquals("🟢 買進訊號｜強度 ★★☆ 中", f.texts().get(0).lines().findFirst().orElseThrow());

        f.calls.clear();
        f.api.sendMessage("🔔 收盤訊號｜12/01（一）\n" + "a".repeat(3000) + "\n\n🔴 賣出訊號\n" + "b".repeat(3000)
                + "\n\n" + "c".repeat(3000));
        f.drain();
        assertEquals(3, f.calls.size());
        assertTrue(f.calls.stream().noneMatch(TelegramFixture.Call::hasSilentField));

        String briefing = threeSegments("📋 每日簡報｜12/01（一）");
        f.calls.clear();
        f.api.sendMessage(briefing);
        f.api.sendSilentMessage(buy);
        f.drain();
        assertEquals(6, f.calls.size());
        assertTrue(f.calls.stream().allMatch(TelegramFixture.Call::silent));

        ReflectionTestUtils.setField(f.api, "silentNonSignal", false);
        f.calls.clear();
        f.api.sendMessage(briefing);
        f.drain();
        assertEquals(3, f.calls.size());
        assertTrue(f.calls.stream().noneMatch(TelegramFixture.Call::hasSilentField));
    }

    @Test
    @DisplayName("AC-25：同一則的各段連續送出，中間不插入其他執行緒的訊息")
    void segmentsAreSentBackToBack() {
        f.http = call -> {
            if (lastLine(call.text()).equals("（1/3）")) {
                Thread other = new Thread(() -> f.api.sendMessage("M2"));
                other.start();
                other.join();
            }
            return response(200);
        };
        f.api.sendMessage(threeSegments("📋 每日簡報"));
        f.drain();
        assertEquals(List.of("（1/3）", "（2/3）", "（3/3）", "M2"), sentLastLines());
        assertEquals(seconds(0, 1, 2, 3), f.times());
    }

    @Test
    @DisplayName("AC-25：某一段放棄，後面的段與訊息照常送出")
    void givingUpOneSegmentDoesNotStopTheRest() {
        f.http = call -> response(lastLine(call.text()).equals("（2/3）") ? 400 : 200);
        f.api.sendMessage(threeSegments("📋 每日簡報"));
        f.api.sendMessage("M2");
        f.drain();
        assertEquals(List.of("（1/3）", "（2/3）", "（3/3）", "M2"), sentLastLines());
        assertEquals(1, f.errors().size());
        assertTrue(f.errors().get(0).endsWith("\n" + f.texts().get(1)));
    }

    @Test
    @DisplayName("AC-25：每段各自重試")
    void eachSegmentIsRetriedOnItsOwn() {
        AtomicInteger attempts = new AtomicInteger();
        f.http = call -> response(
                lastLine(call.text()).equals("（2/3）") && attempts.getAndIncrement() == 0 ? 503 : 200);
        f.api.sendMessage(threeSegments("📋 每日簡報"));
        f.api.sendMessage("M2");
        f.drain();
        assertEquals(seconds(0, 1, 3, 4, 5), f.times());
        assertEquals(List.of("（1/3）", "（2/3）", "（2/3）", "（3/3）", "M2"), sentLastLines());
    }

    @Test
    @DisplayName("AC-25：各段共用進佇列時間")
    void segmentsShareTheDeadline() {
        f.http = status(503);
        f.api.sendMessage(threeSegments("📋 每日簡報"));
        f.drain();
        assertEquals(34, Collections.frequency(sentLastLines(), "（1/3）"));
        assertEquals(3, Collections.frequency(sentLastLines(), "（2/3）"));
        assertEquals(1, Collections.frequency(sentLastLines(), "（3/3）"));
        assertEquals(3, f.errors().size());
    }

    @Test
    @DisplayName("AC-26：null 與空字串不對呼叫端丟例外，下一則照常送出")
    void nullAndEmptyMessagesAreHarmless() {
        f.http = call -> response(call.text() == null || call.text().isEmpty() ? 400 : 200);
        f.api.sendMessage(null);
        f.api.sendMessage("");
        f.api.sendSilentMessage(null);
        f.api.sendMessage("M1");
        f.drain();
        assertEquals(Arrays.asList(null, "", null, "M1"), f.texts());
        assertFalse(new JSONObject(f.calls.get(0).body()).has("text"));
    }

    @Test
    @DisplayName("需求 A.1：進佇列失敗也不會丟給呼叫端，全文寫進 ERROR")
    void callersNeverSeeExceptions() {
        TelegramApi api = new TelegramApi(new TelegramQueue(f.clock, f::sleep, task -> {
            throw new IllegalStateException("no thread for " + TOKEN);
        }, Duration.ofMinutes(30), Duration.ofSeconds(1)));
        ReflectionTestUtils.setField(api, "token", TOKEN);
        api.sendMessage("M1\n第二行");
        assertEquals(1, f.errors().size());
        assertTrue(f.errors().get(0).endsWith("\nM1\n第二行"));
        assertFalse(f.allLogs().contains(TOKEN));
    }
}
