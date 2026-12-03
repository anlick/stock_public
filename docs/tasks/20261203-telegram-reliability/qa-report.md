## 第 1 輪（PASS）

## AC 檢查

驗證方式：讀 spec.md、dev-notes.md 與全部新增與修改的正式程式（TelegramApi、TelegramQueue、MessageSplitter、TokenMask），對照開工前快照，自己重跑全部測試，另外用臨時程式獨立驗證 AC-13 和分段數字。

- AC-1：PASS｜`TelegramDeliveryTest#messagesAreSentInOrderWithAnInterval`、`#theIntervalStartsWhenTheAttemptEnds`。實作 `TelegramQueue#awaitTurn`、`#remainingGap` 從上一次嘗試結束起算間隔。
- AC-2：PASS｜`#callersNeverWaitForHttp`。`src/main/java` 只剩 `DailyBriefingScheduler:123` 有 `@Async`，`TelegramApi` 沒有。測試只檢查類別上有沒有 `@Async`，沒檢查方法（見建議）。
- AC-3：PASS｜`#concurrentCallersKeepTheirOwnOrder`
- AC-4：PASS｜`#rateLimitWaitsForRetryAfter`。實作 `TelegramQueue.java:191-199`，429 之後 gap = retry_after，所以 M2 在 t=8 送出。
- AC-5：PASS｜`#rateLimitWithoutRetryAfterUsesTheRegularDelay`（參數化）、`#rateLimitWithoutBodyUsesTheRegularDelay`、`#hugeRetryAfterDoesNotBreakTheQueue`。`retryAfter()` 只接受大於 0 的整數，並用 BigInteger 上限處理過大的值。
- AC-6：PASS｜`#regularDelaysGrow`
- AC-7：PASS｜`#networkAndServerErrorsAreRetried`（參數化，包含 `ExecutionException` 包 `ConnectException`）。`isNetworkError` 會往 cause 鏈看。
- AC-8：PASS｜`#retryAfterDoesNotUseUpARegularDelay`。`regularRetries` 只有在用一般間隔時才遞增。
- AC-9：PASS｜`#otherFailuresAreGivenUpImmediately`
- AC-10：PASS｜`#messagesAreGivenUpAfterTheDeadline`。期限比較是「經過時間 + 等待 ≤ retryTimeout」，剛好等於期限仍重試，超過就立刻放棄。
- AC-11：PASS｜`#retryAfterBeyondTheDeadlineBlocksTheNextMessage`
- AC-12：PASS｜`#settingsAreUsed`。負數用 `notNegative` 當 0。
- AC-13：PASS｜獨立手動驗證，見下方。
- AC-14：PASS｜`#givingUpLogsTheWholeMessage`、`#retryingLogsOneLine`、`#reasonsAreShortAndComplete`。`output.getErr()` 是空字串（`TelegramDeliveryTest.java:457`）。
- AC-15：PASS｜`#tokenInFailuresIsMasked`、`#tokenInMessagesIsMaskedOnlyInLogs`、`#tokenInInvalidUrlIsMasked`、`#emptyTokenMasksNothing`、`#tokenMaskHandlesEveryEncodedForm`。有跨 500 字截短位置的案例（測試第 503 行）。`TokenMask` 在空字串或 null token 時原樣傳回。程式裡沒有把例外物件直接交給 logger。
- AC-16：PASS｜`#closingWhileWaitingForARetry`、`#closingWhileSending`、`#closingInTheMiddleOfALongMessage`、`#closingAnEmptyQueueLogsNothing`。實作 `TelegramQueue#close`，先設 closed、再中斷、最多 join 3 秒，所以符合 5 秒內；段從佇列移除是在送出之後，所以「正在送」的那段也會列在 WARN。
- AC-17：PASS｜`#springContextClosesTheQueue`（true、false 各一次）、`#springContextClosesWhileSending`（含 `isDaemon`）。`BacktestRunner`、`BriefingExportRunner` 和兩個 profile yml 都不在 `git diff` 裡。
- AC-18：PASS｜`#disabledNeverQueuesAnything`
- AC-19：PASS｜`MessageSplitterTest#messagesWithinTheLimitAreUnchanged`、`#oneCharacterOverTheLimitMakesTwoSegments`。我另外自己跑過：4096 字是 1 段；4097 字是 4096 字 + 13 字，內容 `a×7+"\n（2/2）"` 完全相同。
- AC-20：PASS｜`#blankLinesComeFirst`、`#theLastBlankLineThatFitsIsUsed`、`#blankLineIsUsedEvenWhenTheNextBlockDoesNotFit`。我自己跑過 Q3 的案例，得到 3 段，第 1 段正好是標題一行，第 2 段是 78 行；4,090 字 A + `\n\n` + 10 字 B 是 2 段，第 1 段 4096 字。
- AC-21：PASS｜`#newlinesComeSecondAndIndentationIsKept`。我自己跑過：2 段，第 2 段第一個字是全形空白，標記前是 `\n`。
- AC-22：PASS｜`#emojiStayInOneSegment`、`#emojiThatFitsStaysInTheFirstSegment`、`#oneHugeCharacterEndsAndOnlyProtectsSurrogatePairs`。我自己跑過 5 種 emoji：都是 2 段，第 1 段長度 4095，E 完整在第 2 段開頭；`e`+5000 個 U+0301 能結束，2 段（4096、917）。
- AC-23：PASS｜`#longMessagesKeepEverythingInOrder`、`#tenOrMoreSegmentsLeaveRoomForLongerMarkers`、`#randomMessagesKeepTheCommonProperties` 等。我自己用約 5 萬字的隨機訊息跑過：14 段，每段 ≤ 4096，標記依序正確，串接後內容一致；4,000 個 `a` + 200 個 `\n` 是 1 段、沒有標記。
- AC-24：PASS｜`#everySegmentRingsOrIsSilentTogether`。靜音判斷用分段前的整則原文（`TelegramApi.sendMessage` 的 `isSilent(text, ...)`）。
- AC-25：PASS｜`#segmentsAreSentBackToBack`、`#givingUpOneSegmentDoesNotStopTheRest`、`#eachSegmentIsRetriedOnItsOwn`、`#segmentsShareTheDeadline`。各段共用 `enqueuedAt`。
- AC-26：PASS｜`#nullAndEmptyMessagesAreHarmless`、`#callersNeverSeeExceptions`。`postSafely` 擋住所有 Throwable。
- AC-27：PASS｜`git status` 沒有新增 `task/`、`service/`、`model/` 的改動。`ExcelReportWriter.java`、`ReportExporter.java` 是 MA20 任務開工前就有的改動，sha256 和開工前快照相同。`@EnableAsync` 還在 `SpringBootApplication.java:7`。
- AC-28：PASS｜`diff 快照 application.yml 現在的 application.yml` 只多 5 行（2 行註解 + `retry-timeout: 30m` + 1 行註解 + `send-interval: 1s`），都在 `telegram` 底下；`refresh-delay-ms: 60000` 沒動。也沒有新增「`@Value` 預設值要等於 yml」的測試。
- AC-29：PASS｜`src/main/java` 搜尋 `System.err|printStackTrace`，只有 `demo/FinnhubDemo.java:15,34`。
- AC-30：PASS｜`sha256sum -c` 比對快照：除了 `TRADING_GUIDE.md` 和 `application.yml` 之外，其他有改動或未追蹤的檔案雜湊全部相同，包含 `paper-trading-settings.xlsx` 和 MA20 的 docs 與測試。`TRADING_GUIDE.md` 對快照副本 diff，只有新增行（4 個 hunk，沒有刪除或改寫）。
- AC-31：PASS｜自己重跑 `mvn -q -B test`，結束碼 0；`target/surefire-reports` 加總 416 個測試、0 失敗、0 錯誤、0 略過。其中 `TelegramApiTest` 4 個、`TelegramDeliveryTest` 77 個、`MessageSplitterTest` 23 個，這三個類別合計約 2.7 秒，沒有連外網。`TelegramApiTest` 只改 `disabledSendsNoHttpRequest`（假時鐘、假等待、`queue.drain()`），兩個次數檢查（0 次與 2 次）都保留。正式程式沒有「沒啟動執行緒就在呼叫端同步送出」的模式：`submit` 只進佇列，`drain()` 是執行緒迴圈本體。
- AC-32：PASS｜`TRADING_GUIDE.md` §2.0 新增「訊息怎麼送達：依序、重試、分段」，內容涵蓋依序與 1 秒間隔、重試與不重試的類別、30 分鐘上限、重複收到、遲到、放棄不補送且「今天已通知」、關閉不補送、訊號紀錄不受影響、分段與標頭不重複；§8 新增一條；§9 新增兩列。

### AC-13 獨立驗證

- 臨時程式：`C:/Users/anlic/AppData/Local/Temp/claude/039d8c005e8af6e1/e365a37a-7a98-4700-a5d2-72b911ab93e0/scratchpad/qa13/Qa13.java`。
- 做法：127.0.0.1 假伺服器，第一次只回 200 標頭（Content-Length 100）和 1 個字、連線保持不放；第二次完整回 200。用真的 `TelegramApi`（系統時鐘）和假 token，沒有連真的 Telegram，也沒有讀 `.env.local`。
- 結果：伺服器 t=0.2 秒收到第 1 個請求；TelegramQueue 的 WARN `第 1 次嘗試，2 秒後重試：java.util.concurrent.TimeoutException` 出現在約 t=30.2 秒；第 2 個請求在 t=32.2 秒，成功。逾時約 30 秒，符合「≤ 35 秒」，也確實是重試。
- 程式碼：`TelegramApi#send` 用 `client.sendAsync(...).get(30, SECONDS)`，並在 finally 呼叫 `cancel(true)`。連線與請求逾時維持 10 秒。
- 我前一次編譯失敗時誤跑到 DEV 留在 `scratchpad/ac13/out` 的舊類別，結果也是 30.3 秒逾時，後來改用新目錄 `qa13/` 重編，數字一致。

## 測試結果

416 / 416 通過，0 失敗、0 錯誤、0 略過，結束碼 0。和 DEV 的數字一致（既有 316 + 新增 100）。

## 對 DEV 設計取捨的判斷

dev-notes.md 的「設計取捨」共列了 11 條，PM 說 8 項偏離，我把每一條都看了一遍，結論都是「符合規格或是規格沒寫到的合理補充」，沒有需要退回的：

- 設定用建構子注入、不用 `@Value` 欄位：符合。規格已預期 `PaperTradingSchedulerTest` 的限制，而且那個測試沒被修改、通過。
- `drain()` 是正式迴圈本體：符合 AC-31「不能有只給測試用的同步模式」。`submit` 只進佇列。
- 送出後才從佇列移除：符合 A.9「正在送、正在等重試的那一段也算還沒送出」。
- 期限用「經過多久」比較、`retry_after` 上限 Integer.MAX_VALUE 秒：符合「數值過大不能丟例外」。
- 原因多寫 cause：規格只要求類別名稱加訊息，多寫 cause 沒有違規，而且 cause 有過遮蔽（`TelegramQueue#reason`）。
- 原因壓成一行（換行改空白）：只影響「原因」，不影響「這一段的全文保留換行」，符合 A.6 的「WARN 一行」。
- log 用中文：規格沒指定語言，CLAUDE.md 只要求註解、文件、commit 訊息用繁體中文，不違規。
- 關閉時的 WARN 一筆、段與段用 `----` 隔開：符合 A.9「一行寫出段數，並列出每一段的全文」。
- 關閉中才收到失敗回應的段列在 WARN，不寫 ERROR：符合 A.9「正在送的那一段算還沒送出」。
- 10 段以上標記長度依實際位數：符合 B.2 的「總段數 9 以下時」暗示的行為，AC-23 有檢查。
- 規格沒寫到的分段邊界（整則結尾也當切點、去尾端空白後一段放得下就不加標記、開頭全空白去除、全空白時不送）：符合 B.7；我自己跑過沒有發現多出只有標記的段。
- `sendMessage(null)` 與 `""` 照舊送出（Telegram 回 400 後寫一筆 ERROR）：符合 AC-26「不丟例外、下一則照常送出」。
- 每次嘗試新建 `HttpClient`：和原本相同，沒有改動範圍外的行為。

## 其他發現

- [必修] 無。
- [建議] AC-2 的「`TelegramApi` 沒有 `@Async`」測試（`TelegramDeliveryTest.java:188`）只檢查類別上的註解，沒檢查 `sendMessage`、`sendSilentMessage` 兩個方法。我用 grep 確認正式程式沒有，所以不影響驗收；之後有人誤加回方法上的 `@Async`，測試不會抓到。
- [建議] `TRADING_GUIDE.md` §2.0 的失敗表只寫「其他 HTTP 錯誤、網址格式錯誤」，沒寫 1xx、3xx 與其他例外也不重試。不影響驗收，因為需求 E 沒有逐項要求，但使用者可能想知道。
- [建議] `TelegramApi#send` 每次嘗試都建新的 `HttpClient`，取消後不會主動關閉，Java 17 沒有 `close()`，這是原本就有的行為，不是這次引入的。

RESULT: PASS
