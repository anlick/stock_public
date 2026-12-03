package idv.anlick.stock.api;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Telegram 的送出佇列：所有訊息由同一個執行緒依進入順序送出，失敗時依規則重試。
 *
 * <ul>
 *   <li>兩次嘗試至少間隔 send-interval；每則訊息從進佇列起最多重試 retry-timeout。</li>
 *   <li>連線錯誤、逾時、5xx、429 會重試，其他失敗直接放棄；放棄時把全文寫進 ERROR log。</li>
 *   <li>一則訊息的所有段都送出後，寫一行 INFO（只有第一行）。</li>
 *   <li>關閉時不送完，還沒送出的全文寫進 WARN log。</li>
 *   <li>寫進 log 的內容都先經過 {@code mask}，而且不把例外物件交給 logger（堆疊會印出沒遮蔽的訊息）。</li>
 * </ul>
 */
final class TelegramQueue {

    private static final Logger log = LoggerFactory.getLogger(TelegramQueue.class);

    /** 一般重試間隔，用完後一直用最後一個。 */
    private static final List<Duration> RETRY_DELAYS = List.of(Duration.ofSeconds(2), Duration.ofSeconds(5),
            Duration.ofSeconds(15), Duration.ofSeconds(30), Duration.ofSeconds(60));
    /** retry_after 再大也只當作這麼多秒（約 68 年），避免時間計算溢位。 */
    private static final BigInteger MAX_RETRY_AFTER_SECONDS = BigInteger.valueOf(Integer.MAX_VALUE);
    /** log 裡的回應內容最多幾個字。 */
    private static final int MAX_BODY_LENGTH = 500;
    /** 送出成功的 log 裡，訊息第一行最多幾個字。 */
    private static final int MAX_FIRST_LINE_LENGTH = 200;
    /** 例外的 cause 最多往裡面看幾層（避免 cause 互相指來指去）。 */
    private static final int MAX_CAUSES = 10;
    private static final Pattern LINE_BREAK = Pattern.compile("\\R");
    /** 關閉時最多等送出執行緒多久。 */
    private static final Duration CLOSE_WAIT = Duration.ofSeconds(3);

    /** 等待（測試注入假的，把時鐘往前推）。 */
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    /** 送出一段（一次嘗試）。 */
    interface Sender {
        HttpResponse<String> send(String text) throws Exception;
    }

    private record Segment(String text, Instant enqueuedAt, Sender sender, UnaryOperator<String> mask,
                           Message message) {
        String maskedText() {
            return mask.apply(String.valueOf(text));
        }
    }

    /** 一則訊息（可能有很多段）的送出進度；進佇列後只有送出執行緒使用。 */
    private static final class Message {
        private final String text;
        private final int segments;
        private final UnaryOperator<String> mask;
        private int sent;
        private int attempts;

        Message(String text, int segments, UnaryOperator<String> mask) {
            this.text = text;
            this.segments = segments;
            this.mask = mask;
        }

        void segmentSent(int segmentAttempts) {
            sent++;
            attempts += segmentAttempts;
        }

        /** 有任何一段放棄時，sent 不會等於 segments。 */
        boolean allSent() {
            return sent == segments;
        }

        /** 第一個有字的行；先遮蔽再截短，才不會留下半截 token。 */
        String firstLine() {
            String line = mask.apply(LINE_BREAK.splitAsStream(text)
                    .filter(candidate -> !candidate.chars().allMatch(c -> MessageSplitter.isBlank((char) c)))
                    .findFirst().orElse(""));
            return line.codePointCount(0, line.length()) <= MAX_FIRST_LINE_LENGTH ? line
                    : line.substring(0, line.offsetByCodePoints(0, MAX_FIRST_LINE_LENGTH));
        }
    }

    private enum Result { SENT, RETRY, GIVE_UP }

    /** @param retryAfter 429 指定的等待時間；沒有時為 null */
    private record Outcome(Result result, Duration retryAfter, String reason) {
    }

    private final Clock clock;
    private final Sleeper sleeper;
    private final ThreadFactory threads;
    private final Duration retryTimeout;
    private final Duration sendInterval;

    private final Object lock = new Object();
    /** 還沒送出的段；正在送或等重試的那一段也留在最前面，送出或放棄後才移除。由 lock 保護。 */
    private final Deque<Segment> queue = new ArrayDeque<>();
    /** 第一則訊息進來時才建立。由 lock 保護。 */
    private Thread thread;
    private volatile boolean closed;

    /** 上一次嘗試結束的時間；還沒有嘗試過時為 null。只有送出執行緒使用。 */
    private Instant lastAttemptEnd;
    /** 上一次嘗試結束後，至少隔多久才能做下一次。只有送出執行緒使用。 */
    private Duration gap = Duration.ZERO;

    TelegramQueue(Clock clock, Duration retryTimeout, Duration sendInterval) {
        this(clock, duration -> TimeUnit.NANOSECONDS.sleep(duration.toNanos()),
                task -> new Thread(task, "telegram-sender"), retryTimeout, sendInterval);
    }

    TelegramQueue(Clock clock, Sleeper sleeper, ThreadFactory threads, Duration retryTimeout, Duration sendInterval) {
        this.clock = clock;
        this.sleeper = sleeper;
        this.threads = threads;
        this.retryTimeout = notNegative(retryTimeout);
        this.sendInterval = notNegative(sendInterval);
    }

    private static Duration notNegative(Duration duration) {
        return duration.isNegative() ? Duration.ZERO : duration;
    }

    /**
     * 分段後進佇列，立刻返回。同一則的各段連續排在一起，共用進佇列時間。
     *
     * @param sender 送出一段
     * @param mask   遮蔽 token，寫 log 之前使用
     */
    void submit(String text, Sender sender, UnaryOperator<String> mask) {
        Instant enqueuedAt = clock.instant();
        List<String> segments = MessageSplitter.split(text);
        if (segments.isEmpty()) {
            log.debug("Telegram message has only whitespace; nothing to send");
            return;
        }
        synchronized (lock) {
            if (!closed) {
                startThread();
                Message message = new Message(text, segments.size(), mask);
                segments.forEach(segment -> queue.addLast(new Segment(segment, enqueuedAt, sender, mask, message)));
                lock.notifyAll();
                return;
            }
        }
        log.warn("Telegram 已經關閉，這則訊息沒有送出，也不會補送，全文：\n{}", mask.apply(String.valueOf(text)));
    }

    private void startThread() {
        if (thread == null) {
            Thread created = threads.newThread(this::run);
            // 不能讓回測、簡報匯出這類一次性模式無法結束
            created.setDaemon(true);
            created.start();
            thread = created;
        }
    }

    private void run() {
        while (!closed) {
            drain();
            synchronized (lock) {
                while (queue.isEmpty() && !closed) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        // 只有 close() 會中斷，迴圈條件會結束
                    }
                }
            }
        }
    }

    /** 依序送出，直到佇列空了或程式關閉。只能由一個執行緒呼叫（正式環境是送出執行緒）。 */
    void drain() {
        Segment segment;
        while ((segment = head()) != null && deliver(segment)) {
            boolean removed;
            synchronized (lock) {
                // close() 等不到這個執行緒時，可能已經清空佇列（也已經寫了「沒有送出」的 WARN）
                removed = queue.peekFirst() == segment;
                if (removed) {
                    queue.removeFirst();
                }
            }
            Message message = segment.message();
            if (removed && message.allSent()) {
                log.info("Telegram 已送出：{}（{} 段，嘗試 {} 次）", message.firstLine(), message.segments,
                        message.attempts);
            }
        }
    }

    private Segment head() {
        synchronized (lock) {
            return closed ? null : queue.peekFirst();
        }
    }

    /** 送出一段，直到成功或放棄；程式關閉而沒送出時為 false。不丟任何例外。 */
    private boolean deliver(Segment segment) {
        int attempts = 0;
        int regularRetries = 0;
        try {
            while (awaitTurn()) {
                attempts++;
                Outcome outcome = attempt(segment);
                lastAttemptEnd = clock.instant();
                gap = sendInterval;
                if (outcome.result() == Result.SENT) {
                    segment.message().segmentSent(attempts);
                    return true;
                }
                if (closed) {
                    return false;
                }
                if (outcome.result() == Result.RETRY) {
                    Duration delay = outcome.retryAfter() != null ? outcome.retryAfter()
                            : RETRY_DELAYS.get(Math.min(regularRetries++, RETRY_DELAYS.size() - 1));
                    Duration wait = delay.compareTo(sendInterval) > 0 ? delay : sendInterval;
                    Duration nextAttempt = Duration.between(segment.enqueuedAt(), lastAttemptEnd).plus(wait);
                    boolean retry = nextAttempt.compareTo(retryTimeout) <= 0;
                    if (retry || outcome.retryAfter() != null) {
                        // 因 429 放棄時，下一段也要等 retry_after 過了才送
                        gap = wait;
                    }
                    if (retry) {
                        log.warn("Telegram 送出失敗，第 {} 次嘗試，{} 秒後重試：{}", attempts, seconds(wait),
                                outcome.reason());
                        continue;
                    }
                }
                logGivenUp(segment, attempts, outcome.reason());
                return true;
            }
            return false;
        } catch (Throwable e) {
            // 不應該發生；放棄這一段，不能讓送出執行緒停掉
            logGivenUp(segment, attempts, reason(e, segment.mask()));
            return true;
        }
    }

    /** 等到可以做下一次嘗試；程式關閉時為 false。 */
    private boolean awaitTurn() {
        while (!closed) {
            Duration wait = remainingGap();
            if (wait.isZero()) {
                break;
            }
            try {
                sleeper.sleep(wait);
                break;
            } catch (InterruptedException e) {
                // close() 會先設 closed 再中斷；其他中斷就等完剩下的時間
            }
        }
        // 清掉殘留的中斷狀態，下一次嘗試才不會立刻失敗。要在讀 closed 之前做，才不會漏掉 close() 的中斷
        Thread.interrupted();
        return !closed;
    }

    /** 還要等多久：最多就是 gap（系統時鐘往回調時不會等更久）。 */
    private Duration remainingGap() {
        if (lastAttemptEnd == null) {
            return Duration.ZERO;
        }
        Duration elapsed = notNegative(Duration.between(lastAttemptEnd, clock.instant()));
        return notNegative(gap.minus(elapsed));
    }

    /** 嘗試一次並分類結果。不丟任何例外。 */
    private static Outcome attempt(Segment segment) {
        try {
            HttpResponse<String> response = segment.sender().send(segment.text());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return new Outcome(Result.SENT, null, null);
            }
            return new Outcome(status == 429 || (status >= 500 && status < 600) ? Result.RETRY : Result.GIVE_UP,
                    status == 429 ? retryAfter(response.body()) : null,
                    "HTTP " + status + " " + body(response.body(), segment.mask()));
        } catch (Throwable e) {
            return new Outcome(isNetworkError(e) ? Result.RETRY : Result.GIVE_UP, null, reason(e, segment.mask()));
        }
    }

    /** 連線錯誤或逾時；包在外層例外（ExecutionException 等）裡時看裡面的原因。 */
    private static boolean isNetworkError(Throwable e) {
        Throwable cause = e;
        for (int i = 0; cause != null && i <= MAX_CAUSES; i++) {
            if (cause instanceof IOException || cause instanceof TimeoutException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /** 回應 JSON 的 parameters.retry_after；不是大於 0 的整數時為 null。 */
    private static Duration retryAfter(String body) {
        try {
            JSONObject parameters = new JSONObject(body).optJSONObject("parameters");
            Object value = parameters == null ? null : parameters.opt("retry_after");
            if (value instanceof Integer || value instanceof Long || value instanceof BigInteger) {
                BigInteger seconds = new BigInteger(value.toString());
                if (seconds.signum() > 0) {
                    return Duration.ofSeconds(seconds.min(MAX_RETRY_AFTER_SECONDS).longValue());
                }
            }
        } catch (RuntimeException e) {
            // 不是 JSON：改用一般重試間隔
        }
        return null;
    }

    /** 先遮蔽再截短，才不會留下半截 token。 */
    private static String body(String body, UnaryOperator<String> mask) {
        if (body == null) {
            return "";
        }
        String masked = oneLine(mask.apply(body));
        return masked.length() <= MAX_BODY_LENGTH ? masked : masked.substring(0, MAX_BODY_LENGTH);
    }

    /** 例外的類別名稱加訊息，包含 cause（外層訊息已經寫過的就不重複）。 */
    static String reason(Throwable e, UnaryOperator<String> mask) {
        StringBuilder reason = new StringBuilder(e.toString());
        Throwable cause = e.getCause();
        for (int i = 0; cause != null && i < MAX_CAUSES; i++) {
            if (reason.indexOf(cause.toString()) < 0) {
                reason.append("；原因：").append(cause);
            }
            cause = cause.getCause();
        }
        return oneLine(mask.apply(reason.toString()));
    }

    private static String oneLine(String text) {
        return text.replaceAll("\\R\\s*", " ");
    }

    private static String seconds(Duration duration) {
        return new BigDecimal(duration.toMillis()).movePointLeft(3).stripTrailingZeros().toPlainString();
    }

    private static void logGivenUp(Segment segment, int attempts, String reason) {
        log.error("Telegram 訊息放棄，不會補送，嘗試次數 {}，原因：{}，全文：\n{}", attempts, reason,
                segment.maskedText());
    }

    /**
     * 停止送出，不把佇列送完。還沒送出的段（包括正在送、正在等重試的那一段）寫進一筆 WARN。
     * 可以重複呼叫；最多等送出執行緒 {@link #CLOSE_WAIT}。
     */
    void close() {
        Thread worker;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            worker = thread;
            lock.notifyAll();
        }
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(CLOSE_WAIT.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        List<Segment> unsent;
        synchronized (lock) {
            unsent = List.copyOf(queue);
            queue.clear();
        }
        if (!unsent.isEmpty()) {
            log.warn("Telegram 關閉，還有 {} 段沒有送出，也不會補送，全文：\n{}", unsent.size(),
                    unsent.stream().map(Segment::maskedText).collect(Collectors.joining("\n----\n")));
        }
    }
}
