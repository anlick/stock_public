package idv.anlick.stock.api;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    void silentBodyDisablesNotification() {
        JSONObject silent = new JSONObject(TelegramApi.body("42", INFO, true));
        assertEquals("42", silent.getString("chat_id"));
        assertEquals(INFO, silent.getString("text"));
        assertTrue(silent.getBoolean("disable_notification"));

        assertFalse(new JSONObject(TelegramApi.body("42", SIGNAL, false)).has("disable_notification"));
    }
}
