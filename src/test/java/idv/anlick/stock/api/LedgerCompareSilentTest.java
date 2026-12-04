package idv.anlick.stock.api;

import idv.anlick.stock.service.ledger.LedgerComparison;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 每日比對的兩種 📒 訊息不是買賣訊號：silent-non-signal=true 時靜音送出（規格階段 4 第 3.2 節、AC-9）。 */
class LedgerCompareSilentTest {

    @Test
    @DisplayName("AC-9：不一致與可以切換的訊息在 silent-non-signal=true 時靜音，false 時照常響鈴")
    void compareMessagesAreSilent() {
        String mismatch = LedgerComparison.mismatchMessage(LocalDate.of(2026, 12, 7),
                List.of("AAA 持有股數：xlsx 90、網頁 100"), true, Instant.parse("2026-12-03T01:15:30Z"), 0, 10);
        String ready = LedgerComparison.readyMessage(10);
        for (String text : List.of(mismatch, ready)) {
            assertTrue(TelegramApi.isSilent(text, true), text);
            assertFalse(TelegramApi.isSilent(text, false), text);
        }
    }
}
