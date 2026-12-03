# 開發紀錄：Telegram 通知可靠性：失敗重試、依序送出、長訊息分段

## 改動檔案

- `src/main/java/idv/anlick/stock/api/TelegramApi.java`：
  - 拿掉兩個 `@Async`。`sendMessage` / `sendSilentMessage` 仍以整則原文呼叫 `post`，外面包一層，任何例外都只寫 ERROR，不丟給呼叫端。
  - `post` 改成進 `TelegramQueue`；`enabled=false` 的行為不變。
  - `send` 加上 30 秒總上限（`sendAsync().get(30 秒)`，逾時或中斷時取消連線）。
  - 新增 `@Autowired` 建構子（`Clock`、`retry-timeout`、`send-interval`）。`new TelegramApi()` 保留。
  - 新增 `@PreDestroy shutdown()`。
- `src/main/java/idv/anlick/stock/api/TelegramQueue.java`（新增）：佇列、送出執行緒、間隔、結果分類、重試與期限、log、關閉。
- `src/main/java/idv/anlick/stock/api/MessageSplitter.java`（新增）：長訊息分段，純函式。
- `src/main/java/idv/anlick/stock/api/TokenMask.java`（新增）：把 token（含 URL 編碼）換成 `***`。
- `src/main/resources/application.yml`：`telegram` 底下新增 `retry-timeout: 30m`、`send-interval: 1s` 與註解。
- `TRADING_GUIDE.md`：§2.0 新增「訊息怎麼送達：依序、重試、分段」，§8 一條，§9 兩列。只有新增，沒有改到既有的行。
- `src/test/java/idv/anlick/stock/api/TelegramApiTest.java`：只改 `disabledSendsNoHttpRequest` 後半段，注入假時鐘、假等待的佇列，並用 `queue.drain()` 等送完。兩個次數檢查不變。
- `src/test/java/idv/anlick/stock/api/TelegramDeliveryTest.java`（新增，77 個）、`MessageSplitterTest.java`（新增，23 個）、`TelegramFixture.java`（新增，假時鐘、假等待、假 HTTP、log 擷取）。

## AC 對照

測試類別沒寫時都是 `TelegramDeliveryTest`。

- AC-1：`TelegramQueue#awaitTurn`、`#remainingGap` ｜ 測試：`#messagesAreSentInOrderWithAnInterval`、`#theIntervalStartsWhenTheAttemptEnds`
- AC-2：`TelegramQueue#submit` ｜ 測試：`#callersNeverWaitForHttp`（也檢查沒有 `@Async`）
- AC-3：`TelegramQueue#run`、`#drain` ｜ 測試：`#concurrentCallersKeepTheirOwnOrder`
- AC-4：`TelegramQueue#deliver`、`#retryAfter` ｜ 測試：`#rateLimitWaitsForRetryAfter`
- AC-5：`TelegramQueue#retryAfter` ｜ 測試：`#rateLimitWithoutRetryAfterUsesTheRegularDelay`、`#rateLimitWithoutBodyUsesTheRegularDelay`；數值過大：`#hugeRetryAfterDoesNotBreakTheQueue`
- AC-6：`TelegramQueue#deliver` ｜ 測試：`#regularDelaysGrow`
- AC-7：`TelegramQueue#attempt`、`#isNetworkError` ｜ 測試：`#networkAndServerErrorsAreRetried`
- AC-8：`TelegramQueue#deliver` ｜ 測試：`#retryAfterDoesNotUseUpARegularDelay`
- AC-9：`TelegramQueue#attempt` ｜ 測試：`#otherFailuresAreGivenUpImmediately`
- AC-10：`TelegramQueue#deliver` ｜ 測試：`#messagesAreGivenUpAfterTheDeadline`
- AC-11：`TelegramQueue#deliver` ｜ 測試：`#retryAfterBeyondTheDeadlineBlocksTheNextMessage`
- AC-12：`TelegramQueue` 建構子 ｜ 測試：`#settingsAreUsed`
- AC-13：`TelegramApi#send` ｜ 由 QA 手動驗證。DEV 先用 127.0.0.1 假伺服器跑過一次，結果見「測試結果」。
- AC-14：`TelegramQueue#deliver`、`#logGivenUp` ｜ 測試：`#givingUpLogsTheWholeMessage`、`#retryingLogsOneLine`、`#reasonsAreShortAndComplete`
- AC-15：`TokenMask`、`TelegramQueue#body`、`#reason` ｜ 測試：`#tokenInFailuresIsMasked`、`#tokenInMessagesIsMaskedOnlyInLogs`、`#tokenInInvalidUrlIsMasked`、`#emptyTokenMasksNothing`、`#tokenMaskHandlesEveryEncodedForm`
- AC-16：`TelegramQueue#close` ｜ 測試：`#closingWhileWaitingForARetry`（含關閉後的訊息）、`#closingWhileSending`、`#closingInTheMiddleOfALongMessage`、`#closingAnEmptyQueueLogsNothing`
- AC-17：`TelegramApi#shutdown`、`TelegramQueue#startThread` ｜ 測試：`#springContextClosesTheQueue`（true / false 各一次）、`#springContextClosesWhileSending`（也檢查 daemon）。兩個 Runner 與兩個 profile 的 yml 沒有修改。
- AC-18：`TelegramApi#post` ｜ 測試：`#disabledNeverQueuesAnything`
- AC-19：`MessageSplitter#split` ｜ 測試：`MessageSplitterTest#messagesWithinTheLimitAreUnchanged`、`#oneCharacterOverTheLimitMakesTwoSegments`
- AC-20：`MessageSplitter#lineCut` ｜ 測試：`MessageSplitterTest#blankLinesComeFirst`（`\r\n`、`\n` 各一次）、`#theLastBlankLineThatFitsIsUsed`、`#blankLineIsUsedEvenWhenTheNextBlockDoesNotFit`
- AC-21：`MessageSplitter#lineCut`、`#skipLineBreaks` ｜ 測試：`MessageSplitterTest#newlinesComeSecondAndIndentationIsKept`
- AC-22：`MessageSplitter#inlineCut` ｜ 測試：`MessageSplitterTest#emojiStayInOneSegment`、`#emojiThatFitsStaysInTheFirstSegment`、`#oneHugeCharacterEndsAndOnlyProtectsSurrogatePairs`
- AC-23：`MessageSplitter#contents`、`#tailEnd` ｜ 測試：`MessageSplitterTest#longMessagesKeepEverythingInOrder`、`#tenOrMoreSegmentsLeaveRoomForLongerMarkers`、`#trailingWhitespaceNeverMakesASegment`、`#leadingWhitespaceNeverMakesASegment`、`#randomMessagesKeepTheCommonProperties`
- AC-24：`TelegramApi#sendMessage`（分段前就決定）｜ 測試：`#everySegmentRingsOrIsSilentTogether`
- AC-25：`TelegramQueue#submit`、`#deliver` ｜ 測試：`#segmentsAreSentBackToBack`、`#givingUpOneSegmentDoesNotStopTheRest`、`#eachSegmentIsRetriedOnItsOwn`、`#segmentsShareTheDeadline`
- AC-26：`TelegramApi#postSafely` ｜ 測試：`#nullAndEmptyMessagesAreHarmless`、`#callersNeverSeeExceptions`
- AC-27：這次沒有修改 `task/`、`service/`、`model/` 的正式程式碼；`@EnableAsync` 保留。
- AC-28：`application.yml` 和開工前快照相比只多 5 行，都在 `telegram` 底下；`refresh-delay-ms: 60000` 保留。
- AC-29：`src/main/java` 只剩 `demo/FinnhubDemo.java`。
- AC-30：除了這次要改的 `TRADING_GUIDE.md`、`application.yml`，快照裡其他檔案的 sha256 都相同；這兩個檔案的差異只有新增行。
- AC-31：見「測試結果」。
- AC-32：`TRADING_GUIDE.md` §2.0、§8、§9。
- 影響範圍「一次等待不超過應等的秒數」：`TelegramQueue#remainingGap` ｜ 測試：`#clockMovingBackwardsDoesNotLengthenTheWait`

## 設計取捨

- **設定用建構子注入，不用 `@Value` 欄位**：`PaperTradingSchedulerTest` 把 mock 放進 context 時，Spring 只處理欄位，不會呼叫建構子，所以那個測試不用改，`Duration` 也不會轉換失敗。
- **`drain()` 是正式環境的迴圈主體**：送出執行緒就是重複「`drain()`、等新訊息」。測試注入一個不會啟動的執行緒，再自己呼叫 `drain()`。`submit` 永遠只進佇列，沒有同步送出的模式。
- **送出後才從佇列移除**：關閉時佇列裡剩下的，剛好就是還沒送出的段，包括正在送、正在等重試的那一段。
- **期限用「經過多久」比較**，不算出絕對時間，設定值或 `retry_after` 很大時不會溢位。`retry_after` 最多當作 2,147,483,647 秒（約 68 年）。
- **原因多寫了 cause**：規格只要求例外的類別名稱加訊息。連線錯誤的外層訊息常是空的，只看外層查不出原因。cause 也經過遮蔽。
- **原因壓成一行**：回應內容常是多行 HTML，換行改成空白，WARN 才會是一行。訊息全文保留換行。
- **WARN / ERROR 用中文**：專案其他 log 是英文，這裡照規格的用詞，方便對照。
- **關閉時的 WARN 是一筆**：第一行寫段數，各段全文用 `----` 分開。
- **關閉中才收到失敗回應的段**，算「還沒送出」，列在 WARN，不另外寫 ERROR。
- **10 段以上的標記**：每段的可用長度依那一段標記的實際長度計算，例如（1/12）比（10/12）多 1 字。
- **規格沒寫到的分段邊界**：
  - 整則訊息的結尾也當作切點：最後一段結尾的換行與空行去掉，標記前不會有空行；最後一行自己的空白放得下就保留。
  - 去掉尾端空白後 ≤ 4096 字，就是一段，不加標記。
  - 開頭的空白多到一段只剩空白時，去掉這些空白。
  - 超過 4096 字又整則都是空白時，沒有東西可以送，只寫一行 debug。
- **`sendMessage(null)` / `""`** 照舊送出（Telegram 會回 400），會留下一筆 ERROR。
- **每次嘗試仍建立新的 `HttpClient`**：和原本相同，不會用到閒置後被伺服器關掉的連線。

## 測試結果

`mvn test` 結束碼 0，416 / 416 通過，0 略過（既有 316 個，新增 100 個）。`TelegramApiTest`、`TelegramDeliveryTest`、`MessageSplitterTest` 合計約 3 秒。

AC-13 手動檢查（127.0.0.1 假伺服器，只回 200 標頭與 1 個字）：第一次請求 0.3 秒，30.3 秒時連線被取消並寫 WARN（`TimeoutException`，2 秒後重試），第二次請求 32.3 秒。重試卡住時呼叫 `shutdown()`，0.005 秒返回，連線中斷，WARN 列出 2 段。

## 修正紀錄

（尚無）
