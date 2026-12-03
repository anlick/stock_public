# 驗收：Telegram 通知可靠性：失敗重試、依序送出、長訊息分段

驗收方式：讀 `spec.md`、`dev-notes.md`、`qa-report.md`，再打開 dev-notes 列出的所有檔案，逐條核對程式與測試斷言，並查 `target/surefire-reports`。SD 沒有執行測試、git 或假伺服器；依靠 QA 結果的地方會寫明。

下面的測試沒寫類別時，都是 `TelegramDeliveryTest`。

**依序與不卡呼叫端**
- AC-1：✅ `TelegramQueue#awaitTurn`、`#remainingGap` 從上一次嘗試結束起算。`#messagesAreSentInOrderWithAnInterval`（t = 0～4，M6 在 t=10）、`#theIntervalStartsWhenTheAttemptEnds`（t = 0、4）。
- AC-2：✅ `submit` 只進佇列。`#callersNeverWaitForHttp` 檢查 2 秒內返回、放行後的順序，以及類別和每個方法都沒有 `@Async`。
- AC-3：✅ `#concurrentCallersKeepTheirOwnOrder`：200 段、各執行緒順序、同時最多 1 個 HTTP。

**重試**
- AC-4：✅ `#rateLimitWaitsForRetryAfter`（0、7、M2 在 8，兩次內容相同，WARN 1、ERROR 0）。
- AC-5：✅ `TelegramQueue#retryAfter` 只接受大於 0 的整數。`#rateLimitWithoutRetryAfterUsesTheRegularDelay`（11 種內容，包含規格的 6 種）、`#rateLimitWithoutBodyUsesTheRegularDelay`。
- AC-6：✅ `#regularDelaysGrow`，時間與 log 數和規格相同。
- AC-7：✅ `#networkAndServerErrorsAreRetried`，規格的 11 種都有，另加一種包兩層的逾時。
- AC-8：✅ `#retryAfterDoesNotUseUpARegularDelay`（0、2、9、14）。
- AC-9：✅ `#otherFailuresAreGivenUpImmediately`，規格的 7 種都有，另加 101、`Error`、沒有回應。
- AC-10：✅ `#messagesAreGivenUpAfterTheDeadline`：M1 34 次、M2 3 次（1800 剛好等於期限仍嘗試）、M3 1 次、M4 在 1802 成功；WARN 33 + 2 行，ERROR 3 筆。
- AC-11：✅ `#retryAfterBeyondTheDeadlineBlocksTheNextMessage`：3600 → t=0 放棄、M2 在 3600；1800 → 在 1800 重試。
- AC-12：✅ `#settingsAreUsed`，也檢查負數當作 0。
- AC-13：✅ `TelegramApi#send` 用 `sendAsync(...).get(30 秒)`，連線與請求逾時仍是 10 秒，最後取消連線。手動驗證依 QA 的結果：第 1 次請求 0.2 秒、約 30.2 秒判為 `TimeoutException`、32.2 秒重試成功。

**log 與 token**
- AC-14：✅ `#givingUpLogsTheWholeMessage`（含 stderr 是空的）、`#retryingLogsOneLine`。
- AC-15：✅ `TokenMask` 先遮蔽，`TelegramQueue#body` 再截短；沒有把例外物件交給 logger。`#tokenInFailuresIsMasked`（含 cause、URL 編碼、跨過 500 字）、`#tokenInMessagesIsMaskedOnlyInLogs`、`#tokenInInvalidUrlIsMasked`、`#emptyTokenMasksNothing`。測試連半截 token 都會檢查。

**關閉與停用**
- AC-16：✅ `TelegramQueue#close`。`#closingWhileWaitingForARetry`（含關閉後的訊息）、`#closingWhileSending`、`#closingInTheMiddleOfALongMessage`、`#closingAnEmptyQueueLogsNothing`。
- AC-17：✅ `#springContextClosesTheQueue`（true / false 各一次）、`#springContextClosesWhileSending`（含 `isDaemon`）。兩個 Runner 與兩個 profile 的 yml 沒有修改，依 git status 與 QA。
- AC-18：✅ `#disabledNeverQueuesAnything`。

**分段**
- AC-19：✅ `MessageSplitterTest#messagesWithinTheLimitAreUnchanged`、`#oneCharacterOverTheLimitMakesTwoSegments`。
- AC-20：✅ `MessageSplitterTest#blankLinesComeFirst`（兩種換行各一次）、`#theLastBlankLineThatFitsIsUsed`、`#blankLineIsUsedEvenWhenTheNextBlockDoesNotFit`（標題、78 行、22 行）。
- AC-21：✅ `MessageSplitterTest#newlinesComeSecondAndIndentationIsKept`。
- AC-22：✅ `MessageSplitterTest#emojiStayInOneSegment`（5 種）、`#oneHugeCharacterEndsAndOnlyProtectsSurrogatePairs`。
- AC-23：✅ `MessageSplitterTest#longMessagesKeepEverythingInOrder`、`#trailingWhitespaceNeverMakesASegment`、`#randomMessagesKeepTheCommonProperties`（300 組）。
- AC-24：✅ `TelegramApi#sendMessage` 在分段前用整則判斷。`#everySegmentRingsOrIsSilentTogether`，表格 5 列都有。
- AC-25：✅ `#segmentsAreSentBackToBack`、`#givingUpOneSegmentDoesNotStopTheRest`、`#eachSegmentIsRetriedOnItsOwn`、`#segmentsShareTheDeadline`（34、3、1）。

**維持與交付**
- AC-26：✅ `#nullAndEmptyMessagesAreHarmless`、`#callersNeverSeeExceptions`。
- AC-27：✅ git status 裡 `task/`、`service/` 只有 `ReportExporter`、`ExcelReportWriter`，兩個都列在 MA20 任務的 dev-notes；QA 比對 sha256 和開工前相同。`@EnableAsync` 還在。
- AC-28：✅ `application.yml` 的 `telegram` 底下有兩個參數與註解，`refresh-delay-ms: 60000` 仍在。「其他行不變」依 QA 的 diff。
- AC-29：✅ 在 `src/main/java` 搜尋，只剩 `demo/FinnhubDemo.java`。
- AC-30：✅ `TRADING_GUIDE.md` 的 MA20 段落（§2.8、§2.9）仍在。「只有新增行、其他檔案沒變」依 QA 的快照比對。
- AC-31：✅ 測試報告各類別加總 416 個（既有 316 + 新增 100），0 失敗、0 錯誤、0 略過。三個 Telegram 測試類別合計約 2.7 秒。`TelegramApiTest#disabledSendsNoHttpRequest` 的 0 次與 2 次檢查都保留；正式程式沒有同步送出的模式。結束碼 0、其他既有測試沒改，依 QA。
- AC-32：✅ 見下一條。
- TRADING_GUIDE.md 同步：✅
  - §2.0「訊息怎麼送達：依序、重試、分段」：需求 E 的 8 項都有。
  - §8：「Telegram 連不上超過 30 分鐘的訊息會放棄，不會補送」。
  - §9：`telegram.retry-timeout`、`telegram.send-interval` 兩列，說明與實作一致。

## 設計取捨的判斷

| DEV 的取捨 | 判斷 |
|---|---|
| 設定用建構子注入 | 符合。規格已預期 `PaperTradingSchedulerTest` 的限制，那個測試通過 |
| `drain()` 是正式迴圈主體 | 符合 AC-31。測試只是換成自己呼叫，`submit` 永遠只進佇列 |
| 送出後才從佇列移除 | 符合 A.9（正在送、正在等重試的也算還沒送出） |
| 期限用「經過多久」比較 | 符合 A.4，AC-10、AC-11 的邊界都有測 |
| `retry_after` 最多當作約 68 年 | 符合規格文字，但規格有缺口，見下一節 |
| 原因多寫 cause、壓成一行 | 符合 A.6、A.7。cause 有遮蔽；訊息全文仍保留換行 |
| log 用中文 | 可以，沒有規定語言 |
| 關閉時寫一筆 WARN，各段用 `----` 分開 | 符合 A.9 |
| 關閉中才收到失敗的段列在 WARN，不寫 ERROR | 符合 A.9 |
| 10 段以上依標記實際長度計算 | 符合 B.1、B.2 |
| 規格沒寫到的分段邊界（去尾端空白、去開頭大片空白、整則空白不送） | 符合 B.7，不會掉任何非空白內容 |
| `null`、空字串照舊送出並留下 ERROR | 符合 AC-26 |
| 每次嘗試建立新的 `HttpClient` | 可以，和原本相同 |

## retry_after 過大：要不要設上限（需要使用者決定，不影響驗收）

**現況**：Telegram 回 429 而且 `retry_after` 超過期限時，這一則立刻放棄，後面的訊息全部等到 `retry_after` 過了才送。數值再大也照等，最多約 68 年。

**判斷**：符合規格，不退回 DEV。
- A.4 寫「下一段要等 `retry_after` 過了才送」，AC-11 用 3600 秒驗證，使用者確認過這份規格。A.3 只要求數值過大不能丟例外。68 年只是防止溢位的上限。
- 提早送只會再收到 429，所以照 Telegram 指定的時間等，符合原意。

**規格的缺口**：規格沒有寫等待的上限，使用者也沒有被問過這一點。
- 可能性很低：要 Telegram 真的回一個異常大的數字。一個聊天室每秒最多一則，正常很難被限流這麼久。
- 發生時影響大：所有通知都停住，手機上看不出來。log 只有放棄那一則的 ERROR（原因裡有 429 與 `retry_after`），等待期間沒有其他 log。
- 發生時怎麼辦：重新啟動程式就會恢復。還沒送出的訊息不會補送，正常關閉時全文會寫進 WARN；買賣訊號在 `signal-log.xlsx`。

**選項**：
- A：維持現狀，完全照 Telegram 指定的時間等。
- B（SD 建議）：加上限 1 小時，超過就當作 3600 秒。異常數字最多停 1 小時。
  - 代價：真的被限流好幾個小時時，每小時會試送一則，而試送的那一則會放棄（要等的 1 小時超過 30 分鐘期限），全文在 ERROR log。
  - 改動小：一個常數、`hugeRetryAfterDoesNotBreakTheQueue` 的預期值、TRADING_GUIDE §2.0 一句。AC-11 不受影響。

不急，可以先用現在的版本。選 B 時另外開一個小需求。

## QA 的 3 個建議

1. **AC-2 的測試沒檢查方法上的 `@Async`**：不用處理，QA 看漏了。`TelegramDeliveryTest` 第 188 行檢查類別，第 189～191 行逐一檢查 `TelegramApi` 的每個方法。誤加回去時測試會失敗。
2. **§2.0 失敗表沒寫 1xx、3xx 與其他例外**：同意不影響驗收。「其他 HTTP 錯誤」已經包含 1xx、3xx；其他例外是程式內部錯誤，使用者看 ERROR log 就好。下次改 §2.0 時可以順手補「其他例外」。
3. **每次嘗試都建立新的 `HttpClient`，沒有主動關閉**：不處理。這是原本就有的做法，Java 17 沒有 `close()`，要等垃圾回收。重試最密也是 2 秒一次、之後 60 秒一次，不會累積太多。升級到 Java 21 以上時再改。

## 結論與備註

32 條 AC 都有對應的實作與驗證，QA 第 1 輪 PASS，文件已同步，沒有發現超出範圍的改動。

不影響驗收的備註：

- TRADING_GUIDE §2.10 寫模擬交易處理「實際送出」的買進訊號，這裡的意思是「沒有被靜音清單擋掉」，不是「Telegram 已送達」。§2.0 的新段落有說清楚。AC-30 要求既有段落不變，所以這次沒改，之後可以換個說法。
- 重新啟動程式後，新版本才生效。
- `CLAUDE.md` 寫的測試數「298 個」已經過時，現在是 416 個。不在這次範圍，可以另外更新。
- 提交時請分開：
  - MA20 綠色標示任務：`ExcelReportWriter`、`ReportExporter` 與對應測試、`docs/tasks/20261203-cheapzone-ma20-green/`，以及 `TRADING_GUIDE.md` 的 §2.8、§2.9。
  - 使用者自己的修改：`application.yml` 的 `refresh-delay-ms`、`paper-trading-settings.xlsx`。
  - `TRADING_GUIDE.md`、`application.yml` 同時有兩邊的改動，要挑行提交。

RESULT: ACCEPT
