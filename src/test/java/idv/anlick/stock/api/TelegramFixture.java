package idv.anlick.stock.api;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import org.json.JSONObject;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import javax.net.ssl.SSLSession;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.ThreadFactory;

/**
 * Telegram 送出的假環境：假時鐘、假等待（把時鐘往前推，不真的睡）、假 HTTP，並記下每一次嘗試與所有等級的 log。
 * 預設不開送出執行緒，由測試呼叫 {@link #drain()} 在同一個執行緒把佇列跑完；{@link #threaded()} 才開真的執行緒。
 */
final class TelegramFixture implements AutoCloseable {

    static final String TOKEN = "123456:TEST-token_abc";
    private static final Instant START = Instant.parse("2026-12-01T14:30:00Z");

    /** 一次嘗試：t 是從測試開始起算的秒數。 */
    record Call(double t, String text, String body, String uri, Thread thread) {
        boolean silent() {
            return new JSONObject(body).optBoolean("disable_notification", false);
        }

        boolean hasSilentField() {
            return new JSONObject(body).has("disable_notification");
        }
    }

    /** 假的 HTTP：回傳狀態與內容，或丟例外。 */
    interface Http {
        HttpResponse<String> respond(Call call) throws Exception;
    }

    private final Object timeLock = new Object();
    private Instant now = START;

    final Clock clock = new Clock() {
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
            synchronized (timeLock) {
                return now;
            }
        }
    };

    final List<Call> calls = new CopyOnWriteArrayList<>();
    final List<Duration> sleeps = new CopyOnWriteArrayList<>();
    final List<ILoggingEvent> events = new CopyOnWriteArrayList<>();
    /** 每一筆 ERROR 寫下時的（假）時間。 */
    final List<Instant> givenUpAt = new CopyOnWriteArrayList<>();
    final TelegramQueue queue;
    final TelegramApi api;

    /** 預設立刻回 200。 */
    volatile Http http = call -> response(200, "{\"ok\":true}");

    private final Logger logger = (Logger) LoggerFactory.getLogger("idv.anlick.stock.api");
    private final Level originalLevel = logger.getLevel();
    private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            events.add(event);
            if (event.getLevel() == Level.ERROR) {
                givenUpAt.add(clock.instant());
            }
        }
    };

    TelegramFixture() {
        this(Duration.ofMinutes(30), Duration.ofSeconds(1));
    }

    TelegramFixture(Duration retryTimeout, Duration sendInterval) {
        this(retryTimeout, sendInterval, null, noThread());
    }

    private TelegramFixture(Duration retryTimeout, Duration sendInterval, TelegramQueue.Sleeper sleeper,
                            ThreadFactory threads) {
        queue = new TelegramQueue(clock, sleeper != null ? sleeper : this::sleep, threads, retryTimeout, sendInterval);
        api = new TelegramApi(queue) {
            @Override
            HttpResponse<String> send(HttpRequest request) throws Exception {
                String body = bodyOf(request);
                Call call = new Call(seconds(), new JSONObject(body).optString("text", null), body,
                        request.uri().toString(), Thread.currentThread());
                calls.add(call);
                return http.respond(call);
            }
        };
        ReflectionTestUtils.setField(api, "url", "https://example.invalid/bot%s/sendMessage");
        ReflectionTestUtils.setField(api, "chatId", "42");
        ReflectionTestUtils.setField(api, "silentNonSignal", true);
        token(TOKEN);
        logger.setLevel(Level.ALL);
        appender.setContext(logger.getLoggerContext());
        appender.start();
        logger.addAppender(appender);
    }

    /** 開真的送出執行緒，等待仍然是假的。 */
    static TelegramFixture threaded() {
        return new TelegramFixture(Duration.ofMinutes(30), Duration.ofSeconds(1), null, Thread::new);
    }

    static TelegramFixture threaded(TelegramQueue.Sleeper sleeper) {
        return new TelegramFixture(Duration.ofMinutes(30), Duration.ofSeconds(1), sleeper, Thread::new);
    }

    /** 不會真的啟動的執行緒，讓測試自己呼叫 drain()。 */
    static ThreadFactory noThread() {
        return task -> new Thread(task) {
            @Override
            public void start() {
                // 不啟動
            }
        };
    }

    void token(String token) {
        ReflectionTestUtils.setField(api, "token", token);
    }

    void drain() {
        queue.drain();
    }

    void sleep(Duration duration) {
        sleeps.add(duration);
        advance(duration);
    }

    void advance(Duration duration) {
        synchronized (timeLock) {
            now = now.plus(duration);
        }
    }

    /** 把時鐘撥到 t 秒。 */
    void at(double t) {
        synchronized (timeLock) {
            now = START.plusMillis(Math.round(t * 1000));
        }
    }

    double seconds() {
        return Duration.between(START, clock.instant()).toMillis() / 1000.0;
    }

    /** 某一段（以內容比對）每次嘗試的時間。 */
    List<Double> times(String text) {
        return calls.stream().filter(call -> text.equals(call.text())).map(Call::t).toList();
    }

    List<Double> times() {
        return calls.stream().map(Call::t).toList();
    }

    List<String> texts() {
        return calls.stream().map(Call::text).toList();
    }

    List<String> logs(Level level) {
        return events.stream().filter(event -> event.getLevel() == level)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    List<String> warns() {
        return logs(Level.WARN);
    }

    List<String> errors() {
        return logs(Level.ERROR);
    }

    /** 所有等級的 log，包括附帶的例外與 cause。 */
    String allLogs() {
        StringBuilder all = new StringBuilder();
        for (ILoggingEvent event : events) {
            all.append(event.getFormattedMessage()).append('\n');
            for (IThrowableProxy e = event.getThrowableProxy(); e != null; e = e.getCause()) {
                all.append(e.getClassName()).append(": ").append(e.getMessage()).append('\n');
            }
        }
        return all.toString();
    }

    @Override
    public void close() {
        queue.close();
        logger.detachAppender(appender);
        logger.setLevel(originalLevel);
    }

    static HttpResponse<String> response(int status) {
        return response(status, "");
    }

    static HttpResponse<String> response(int status, String body) {
        return new StubResponse(status, body);
    }

    private static String bodyOf(HttpRequest request) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                body.writeBytes(bytes);
            }

            @Override
            public void onError(Throwable throwable) {
                throw new IllegalStateException(throwable);
            }

            @Override
            public void onComplete() {
                // 同步完成
            }
        });
        return body.toString(StandardCharsets.UTF_8);
    }

    private record StubResponse(int statusCode, String body) implements HttpResponse<String> {
        @Override
        public HttpRequest request() {
            return null;
        }

        @Override
        public Optional<HttpResponse<String>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(Map.of(), (name, value) -> true);
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return null;
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
