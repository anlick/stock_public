package idv.anlick.stock.api;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TelegramApiTest {

    private static final String SIGNAL = "🟢 買進訊號｜強度 ★★☆ 中\n觀察買點 GLW（盤中）｜突破 20 日高點";
    private static final String CLOSE = "🔔 收盤訊號｜12/01（一）\n\n🔴 賣出訊號\n・CCC ★★★ 強｜↘ 跌破 50 日均線";
    private static final String INFO = "🌅 盤前上漲 AAA +4.50%（越過 1×ATR（4.1%） 門檻）";

    @Test
    void onlyNonSignalMessagesAreSilent() {
        assertFalse(TelegramApi.isSilent(SIGNAL, true));
        assertFalse(TelegramApi.isSilent(CLOSE, true));
        assertTrue(TelegramApi.isSilent(INFO, true));

        // 關閉設定時全部正常響鈴
        assertFalse(TelegramApi.isSilent(INFO, false));
    }

    @Test
    void paperTradingMessagesAreAlwaysSilent() {
        // AC-42：🧪 訊息一律靜音，silent-non-signal=false 時也一樣
        TelegramApi api = spy(new TelegramApi());
        ReflectionTestUtils.setField(api, "silentNonSignal", false);
        doNothing().when(api).post(anyString(), anyBoolean());
        String paper = "🧪 模擬買進 NKE 80 股 @ $37.32（第一組）";

        api.sendSilentMessage(paper);
        api.sendMessage(INFO);

        verify(api).post(paper, true);
        verify(api).post(INFO, false);
        assertTrue(new JSONObject(TelegramApi.body("42", paper, true)).getBoolean("disable_notification"));
    }

    @Test
    void silentBodyDisablesNotification() {
        JSONObject silent = new JSONObject(TelegramApi.body("42", INFO, true));
        assertEquals("42", silent.getString("chat_id"));
        assertEquals(INFO, silent.getString("text"));
        assertTrue(silent.getBoolean("disable_notification"));

        assertFalse(new JSONObject(TelegramApi.body("42", SIGNAL, false)).has("disable_notification"));
    }

    @Test
    void disabledSendsNoHttpRequest() throws Exception {
        // 回測 AC-2：telegram.enabled=false 時不送出任何 HTTP 請求
        TelegramApi api = spy(new TelegramApi());
        ReflectionTestUtils.setField(api, "url", "https://example.invalid/bot%s/sendMessage");
        ReflectionTestUtils.setField(api, "token", "t");
        ReflectionTestUtils.setField(api, "chatId", "42");
        doReturn(null).when(api).send(any());
        ReflectionTestUtils.setField(api, "enabled", false);

        api.sendMessage(SIGNAL);
        api.sendSilentMessage(INFO);

        verify(api, never()).send(any());

        // 預設（沒設）是 true：照常送出
        // 假時鐘與假等待，不開送出執行緒；drain() 把佇列送完
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T14:30:00Z"));
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(invocation -> now.get());
        TelegramQueue queue = new TelegramQueue(clock, wait -> now.updateAndGet(time -> time.plus(wait)),
                TelegramFixture.noThread(), Duration.ofMinutes(30), Duration.ofSeconds(1));
        TelegramApi enabled = spy(new TelegramApi(queue));
        ReflectionTestUtils.setField(enabled, "url", "https://example.invalid/bot%s/sendMessage");
        ReflectionTestUtils.setField(enabled, "token", "t");
        ReflectionTestUtils.setField(enabled, "chatId", "42");
        @SuppressWarnings("unchecked")
        HttpResponse<String> ok = mock(HttpResponse.class);
        when(ok.statusCode()).thenReturn(200);
        doReturn(ok).when(enabled).send(any());

        enabled.sendMessage(SIGNAL);
        enabled.sendSilentMessage(INFO);
        queue.drain();

        verify(enabled, times(2)).send(any());
    }
}
