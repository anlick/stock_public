package idv.anlick.stock.api;

import ch.qos.logback.classic.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;

import static idv.anlick.stock.api.TelegramFixture.TOKEN;
import static idv.anlick.stock.api.TelegramFixture.response;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Telegram 送出成功的 INFO（規格 AC-15）。 */
@Timeout(20)
class TelegramSentLogTest {

    private final TelegramFixture f = new TelegramFixture();

    @AfterEach
    void close() {
        f.close();
    }

    /** 送出一則並跑完佇列，傳回到目前為止的 INFO。 */
    private List<String> send(String text) {
        f.api.sendMessage(text);
        f.drain();
        return f.logs(Level.INFO);
    }

    @Test
    @DisplayName("AC-15：只寫第一行、段數與嘗試次數")
    void logsTheFirstLineAndAttempts() {
        f.http = call -> response(f.calls.size() == 1 ? 503 : 200);
        assertEquals(List.of("Telegram 已送出：🔴 賣出訊號｜強度 ★★★ 強（1 段，嘗試 2 次）"),
                send("🔴 賣出訊號｜強度 ★★★ 強\n持股停損 AAA"));
        assertFalse(f.allLogs().contains("持股停損"));
    }

    @Test
    @DisplayName("AC-15：3 段都成功只有一行；各段的嘗試次數加總")
    void oneLinePerMessage() {
        String text = "標題\n" + ("a".repeat(99) + "\n").repeat(100);
        assertEquals(List.of("Telegram 已送出：標題（3 段，嘗試 3 次）"), send(text));

        f.events.clear();
        f.calls.clear();
        // 第一段、第三段各失敗一次
        f.http = call -> response(f.calls.size() == 1 || f.calls.size() == 4 ? 500 : 200);
        assertEquals(List.of("Telegram 已送出：標題（3 段，嘗試 5 次）"), send(text));
    }

    @Test
    @DisplayName("AC-15：任何一段放棄就沒有這一行，下一則不受影響")
    void noLineWhenASegmentIsGivenUp() {
        for (String marker : List.of("（1/3）", "（2/3）", "（3/3）")) {
            f.events.clear();
            f.http = call -> response(call.text().contains(marker) ? 400 : 200);
            assertEquals(List.of(), send("a".repeat(10_000)), marker);
            assertEquals(1, f.errors().size(), marker);
        }
        assertEquals(List.of("Telegram 已送出：M2（1 段，嘗試 1 次）"), send("M2"));
    }

    @Test
    @DisplayName("AC-15：程式關閉而沒送完就沒有這一行")
    void noLineWhenClosedBeforeEverySegmentIsSent() {
        f.http = call -> {
            if (f.calls.size() == 2) {
                f.queue.close();
            }
            return response(200);
        };
        assertEquals(List.of(), send("a".repeat(10_000)));
        assertEquals(1, f.warns().size());
    }

    @Test
    @DisplayName("AC-15：關閉時已經寫了「沒有送出」，就不再寫已送出")
    void noLineAfterTheShutdownWarning() {
        f.http = call -> {
            f.queue.close();
            return response(200);
        };
        assertEquals(List.of(), send("M1"));
        assertEquals(1, f.warns().size());
    }

    @Test
    @DisplayName("AC-15：第一行最多 200 字，而且先遮蔽再截短")
    void firstLineIsMaskedAndShortened() {
        assertEquals(List.of("Telegram 已送出：" + "a".repeat(200) + "（2 段，嘗試 2 次）"), send("a".repeat(5000)));

        f.events.clear();
        assertEquals(List.of("Telegram 已送出：token ***（1 段，嘗試 1 次）"), send("token " + TOKEN));

        // token 跨過第 200 字也不會留下半截
        f.events.clear();
        assertEquals(List.of("Telegram 已送出：" + "a".repeat(195) + "***b（1 段，嘗試 1 次）"),
                send("a".repeat(195) + TOKEN + "b"));
        assertFalse(f.allLogs().contains("123456"));

        // emoji 不會切成半個
        f.events.clear();
        assertEquals(List.of("Telegram 已送出：" + "🧪".repeat(200) + "（1 段，嘗試 1 次）"), send("🧪".repeat(201)));
    }

    @Test
    @DisplayName("AC-15：第一行是第一個有字的行")
    void blankLinesAreSkipped() {
        assertEquals(List.of("Telegram 已送出：標題（1 段，嘗試 1 次）"), send("\r\n 　 \r\n標題\r\n內容"));
    }
}
