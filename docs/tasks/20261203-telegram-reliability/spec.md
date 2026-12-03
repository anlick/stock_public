# Telegram 通知可靠性：失敗重試、依序送出、長訊息分段

## 背景與目的

`TelegramApi` 現在的做法會漏訊息：

- `post` 遇到 429、5xx、逾時或斷線時，只印到 stderr，不重試，訊息永久遺失。
- `PortfolioSignalEvaluator` 在送出前就標記「今天已通知」，所以停損提醒失敗一次，當天不會再提醒。
- `sendMessage` 是 `@Async`，多則訊息同時送，順序不保證，也容易觸發 429。
- Telegram 單則上限 4096 字，超過會回 400。每日簡報是整則送出，50 檔光是波動度和便宜價就約 3,240 字，財報季可能超過。

這個需求讓訊息依序送出、失敗會重試、太長會分段。**呼叫端不用改。**

## 需求

### 0. 共同定義

| 名詞 | 定義 |
|---|---|
| 訊息 | 呼叫一次 `sendMessage` 或 `sendSilentMessage` 的內容 |
| 段 | 實際送給 Telegram 的一則。沒超過上限的訊息就是一段 |
| 嘗試 | 送出一次 HTTP 請求（含重試）。每一段至少嘗試一次 |
| 進佇列時間 | 呼叫 `sendMessage` / `sendSilentMessage` 當下的時間。同一則訊息的各段都用這個時間 |
| 期限 | 進佇列時間 + `telegram.retry-timeout`（30 分鐘） |
| 一般重試間隔 | 2、5、15、30、60 秒，之後每次都是 60 秒 |
| 標記 | `（1/3）` 這種文字，全形括號、半形數字與斜線，前後沒有空白 |

### A. 依序送出與重試

1. **佇列**
   - 所有訊息（響鈴與靜音）進同一個佇列，由單一執行緒依進入順序送出。
   - 進佇列在呼叫端的執行緒完成，所以同一個執行緒呼叫的先後就是送出的先後。`sendMessage`、`sendSilentMessage` 要拿掉 `@Async`。
   - 呼叫端不會被送出、等待或重試卡住，也不會收到任何例外（以前 `@Async` 會擋掉例外，拿掉後仍要擋）。
2. **送出間隔**：兩次嘗試至少間隔 `telegram.send-interval`（1 秒）。
   - 從「上一次嘗試結束」算到「下一次嘗試開始」，重試與分段也算。
   - 距離上一次嘗試已經超過間隔時，立刻送出，不多等。
3. **結果分類**

| 結果 | 處理 |
|---|---|
| HTTP 2xx | 成功 |
| 連線錯誤、逾時：`IOException` 及其子類別、`java.util.concurrent.TimeoutException`。包在 `ExecutionException` 等外層例外裡時，要看裡面的原因 | 重試，等一般重試間隔 |
| HTTP 5xx | 重試，等一般重試間隔 |
| HTTP 429 | 重試，等回應 JSON 的 `parameters.retry_after` 秒 |
| 429 以外的 4xx（例如 400、401、403） | 放棄，繼續下一段 |
| 其他：1xx、3xx，或其他例外（例如網址格式錯誤的 `IllegalArgumentException`） | 不重試，直接放棄並寫 ERROR，繼續下一段（Q2 已定案） |

   - `retry_after` 要是大於 0 的整數才算有值。沒有這個欄位、0、負數、不是數字、回應不是 JSON，都改用一般重試間隔。數值過大不能丟例外。
   - 一般重試間隔的順序依「這一段已經用過幾次一般間隔」決定，用 `retry_after` 等待的那次不算。
   - 重試等待比送出間隔短時，等送出間隔。
   - 任何一段發生任何例外，都不能讓送出執行緒停掉。
4. **期限**
   - 每次失敗後算出下一次嘗試的時間。在期限以內（含剛好等於期限）就等待並重試；超過期限就**立刻放棄**，不用等到期限。
   - 輪到某一段時已經過了期限，仍然嘗試一次。
   - 決定要重試後，等待結束時一定會嘗試，不再檢查一次期限（電腦睡眠醒來後仍會試一次）。
   - 因 429 放棄，而且有 `retry_after` 時，下一段要等 `retry_after` 過了才送；沒有值時只等送出間隔。
5. **一次嘗試有時間上限**
   - 連線與請求逾時維持 10 秒。
   - 另外，從開始送到讀完回應內容最多 30 秒，超過算逾時（可重試）。`HttpRequest.timeout` 不包含讀回應內容的時間，現在只有一個執行緒，卡住一次就會卡住全部訊息。
6. **log**
   - 每次重試寫一行 WARN：原因、第幾次嘗試、幾秒後重試。
   - 放棄時寫一筆 ERROR：原因、嘗試次數、**這一段的全文**（含標記，保留換行）。
   - 「原因」是狀態碼加回應內容（最多 500 字），或例外的類別名稱加訊息。
   - `TelegramApi` 不再使用 `System.err` 和 `printStackTrace`。
7. **遮蔽 token**
   - 任何等級的 log、stdout、stderr 都不能出現 bot token，包括 URL 編碼後的樣子（例如 `:` 變成 `%3A`）。出現的地方換成 `***`。
   - 範圍包括例外訊息、例外的 cause、回應內容、訊息全文。不要把例外物件直接交給 logger，因為堆疊會印出沒遮蔽的訊息。
   - 先遮蔽，再截短。
   - token 是空字串時不做替換。Java 的 `"abc".replace("", "***")` 會在每個字之間插入 `***`。
   - 只遮 log，送給 Telegram 的內容不變。
8. **重複**：逾時後重試可能讓同一段收到兩次，可以接受。寧可重複，不可漏掉。
9. **關閉**
   - 程式正常關閉時停止送出，不嘗試把佇列送完，5 秒內結束。
   - 還沒送出的段寫 WARN log：一行寫出段數，並列出每一段的全文。正在送、正在等重試的那一段也算還沒送出；已經送出的段不列。
   - 佇列是空的就不寫 WARN。
   - 關閉之後才進來的訊息：不送，寫 WARN 與全文，不丟例外。
   - 送出執行緒是 daemon，不能讓回測、簡報匯出這類一次性模式無法結束。

### B. 長訊息分段

1. 訊息的 `String.length()` > 4096 才分段，適用所有訊息。每一段含標記 ≤ 4096。沒超過的訊息內容完全不變，不加標記。
2. 每一段 = 內容 + `\n` + 標記。換行固定用 `\n`，不用 `System.lineSeparator()`。總段數 9 以下時，標記和換行共 6 字，所以每段內容最多 4,090 字。
3. 從前面開始，每一段依下面的順序找切點，都取「切點前的內容不超過可用長度」之中最靠後的一個：
   1. 空行（沒有字，或只有空白的行）。
   2. 換行。
   3. 都沒有時，從行中切。

   只要找得到空行切點就用它，就算下一個區塊本身一段也放不下。所以第 1 段可能只有標題，這是接受的結果，不另外填滿（Q3 已定案）。
4. 換行要同時認得 `\r\n` 和 `\n`，不能切在 `\r` 和 `\n` 中間。Windows 上的訊息用的是 `\r\n`。
5. 在空行或換行切時，只去掉切點上的換行與空行，其他內容不變。行首的全形空白縮排要保留，不能對整段 `strip()`。
6. 從行中切時不能切壞 emoji：代理對、變體選擇符（`⚠️`）、膚色、ZWJ 組合（`👨‍👩‍👧`）、國旗都要完整留在同一段。Java 17 的 `BreakIterator` 不認得後面幾種，可以用正規表示式的 `\X`。單一字元本身就超過一段時，退回只保護代理對，不能無限迴圈。
7. 每一段扣掉標記後，至少要有一個非空白字元。尾端只剩空白時直接去掉；去掉後只剩一段，就不加標記。
8. 同一則的各段連續送出，中間不插入其他訊息。每段各自重試；某一段放棄，不影響後面的段，後面的標記也不變。
9. 是否靜音用「分段前的整則訊息」判斷，各段一致。`sendSilentMessage` 的每一段都靜音。

### C. 必須維持

- `sendMessage(String)`、`sendSilentMessage(String)` 的簽章與靜音規則不變。
- `telegram.enabled=false` 時不送 HTTP、不進佇列，只寫一行 debug log。
- 訊號紀錄、模擬交易的時機和內容不變：呼叫 `sendMessage` 之後馬上處理，不等 Telegram 送達。
- 所有呼叫端（`task/`）都不改。

### D. 設定

`application.yml` 的 `telegram` 底下新增兩個參數，附中文註解：

| 參數 | 值 | 意思 |
|---|---|---|
| `telegram.retry-timeout` | `30m` | 每則訊息從進佇列起最多重試多久。`0s` = 每段只嘗試一次 |
| `telegram.send-interval` | `1s` | 兩次嘗試的最短間隔 |

負數當作 0。重試間隔、4096、逾時秒數寫成常數。

### E. 文件（TRADING_GUIDE.md）

- §2.0 新增一小節，寫出：
  - 依序送出，至少間隔 1 秒；前一則在重試時，後面的訊息會跟著晚到。
  - 哪些失敗會重試、間隔、30 分鐘上限；哪些不重試。
  - 逾時後重試可能收到兩次。
  - 重試後才到的訊息會遲到，價格可能已經變了，下單前先看現價。
  - 放棄的訊息不會補送，全文在 ERROR log。持股賣點與觀察買點當天也不會再提醒，因為已經標記「今天已通知」。
  - 程式關閉時還沒送出的訊息不會補送，全文在 WARN log。
  - 訊號紀錄與模擬交易在訊號產生時就處理，不管 Telegram 有沒有送達，所以漏掉的訊號也能在 `signal-log.xlsx` 找到。
  - 超過 4096 字會分段，最後一行是（1/3）。各段一起響鈴或一起靜音，「🟢 買進訊號」的標頭不會在每一段重複。
- §8「程式要開著才會推送」附近補一條：Telegram 連不上超過 30 分鐘的訊息會放棄，不會補送。
- §9 補 `telegram.retry-timeout`、`telegram.send-interval` 兩列。

## 範圍外

- 佇列存檔、重啟後補送。
- 最終放棄後，撤銷 `PortfolioSignalEvaluator` 的「今天已通知」標記。
- 收盤工作補跑、Yahoo 失效通知、log 寫入檔案。
- 精簡每日簡報的內容。
- 訊息加註「延遲送達」、合併重複的告警、依重要性插隊。
- 佇列長度上限。
- 其他類別的 `System.out` / `System.err`（`Scheduler` 的 `System.out.println`、`demo/FinnhubDemo`）與 Finnhub 金鑰的遮蔽。

## 驗收條件

**共同前提**
- 全部離線。用可推進的假時鐘與假等待：等待時把時鐘往前推，不真的睡。`t` 是從第一則進佇列起算的秒數。
- 沒有特別寫時：HTTP 立刻回應（0 秒）、`retry-timeout` = 30m、`send-interval` = 1s、回應 200、M1～Mn 都在 t=0 依序進佇列。
- 「放棄」都表示：該段不再嘗試，而且剛好有一筆 ERROR。

**依序與不卡呼叫端**
- AC-1：M1～M5 → 送出順序 M1～M5，嘗試時間 t = 0、1、2、3、4。M6 在 t=10 進佇列 → t=10 立刻送出。
  - 每次 HTTP 花 3 秒時，M1、M2 的嘗試開始時間是 t = 0、4。
- AC-2：HTTP 卡住不回應時，連續呼叫 `sendMessage`、`sendSilentMessage`、`sendMessage` → 三次呼叫都在 2 秒內（實際時間）返回，不丟例外。放行後依呼叫順序送出 3 段。
  - `TelegramApi` 沒有 `@Async`。
- AC-3：8 個執行緒各送 25 則 → 共 200 段，每則剛好一次。同一個執行緒的訊息維持原順序，同時進行的 HTTP 最多 1 個。

**重試**
- AC-4：M1 第一次回 429，內容 `{"ok":false,"error_code":429,"description":"Too Many Requests: retry after 7","parameters":{"retry_after":7}}`，第二次 200 → M1 的嘗試時間 t = 0、7，兩次的請求內容相同。M2 在 t=8 送出。WARN 1 行、ERROR 0 筆。
- AC-5：M1 第一次回 429，內容分別是空字串、`<html>`、`{}`、`retry_after` 為 0、-1、`"abc"` → 每種都在 t=2 重試成功。
- AC-6：M1 連續 3 次 `ConnectException` 後 200，M2、M3 排在後面 → M1 的嘗試時間 t = 0、2、7、22（等待 2、5、15 秒），M2 在 t=23，M3 在 t=24。WARN 3 行、ERROR 0 筆。
- AC-7：第一次失敗分別是 `ConnectException`、`HttpConnectTimeoutException`、`HttpTimeoutException`、`SSLHandshakeException`、`IOException("Connection reset")`、`java.util.concurrent.TimeoutException`、包著 `ConnectException` 的 `ExecutionException`、500、502、503、504 → 每種都在 t=2 重試成功，ERROR 0 筆。
- AC-8：M1 依序回 503、429（`retry_after` 7）、503、200 → 嘗試時間 t = 0、2、9、14。
- AC-9：M1 分別得到 400、401、403、404、302、`IllegalArgumentException`、`IllegalStateException` → 每種都只嘗試 1 次就放棄，WARN 0 行，M2 在 t=1 照常送出（302 與兩種例外是 Q2 的決定）。
- AC-10：M1、M2、M3 一直回 503，M4 在 M1 重試到 t=1012 時進佇列、回 200 →

| 訊息 | 嘗試時間 t | 嘗試次數 | 結果 |
|---|---|---|---|
| M1 | 0、2、7、22、52，之後每 60 秒一次，到 1792 | 34 | t=1792 放棄（下一次是 1852，超過 1800）。WARN 33 行 |
| M2 | 1793、1795、1800 | 3 | 放棄（1800 剛好等於期限，仍嘗試；下一次是 1815） |
| M3 | 1801 | 1 | 放棄（過了期限仍嘗試一次） |
| M4 | 1802 | 1 | 成功 |

- AC-11：M1 回 429（`retry_after` 3600）→ 嘗試 1 次，t=0 放棄。M2 在 t=3600 才送出（已過期限仍嘗試），回 200 → 成功，期間沒有其他 HTTP。
  - `retry_after` 是 1800 → M1 在 t=1800 重試，不放棄。
- AC-12：設定生效：
  - `retry-timeout` = 0s，M1 回 503 → 嘗試 1 次就放棄，M2 在 t=1 送出。
  - `send-interval` = 3s，M1 第一次 503、第二次 200 → M1 在 t = 0、3，M2 在 t=6。
- AC-13：一次嘗試的 30 秒上限：由 QA 讀程式碼確認，並用本機（127.0.0.1）假伺服器手動驗證一次：只回 200 標頭、不回完內容 → 約 30 秒（≤ 35 秒）後判為逾時並重試。不放進單元測試。

**log 與 token**
- AC-14：M1 = `🔴 賣出訊號｜強度 ★★★ 強\n持股停損 AAA（盤中）\n現價 90.00`，回 400，內容 `{"ok":false,"error_code":400,"description":"Bad Request: chat not found"}` → ERROR 剛好 1 筆，包含 `400`、`chat not found`、嘗試次數 1、M1 的完整三行。stderr 沒有任何輸出（log 除外）。
  - M1 先 503 再 200 → WARN 包含 `503`、第 1 次嘗試、2 秒。
- AC-15：token = `123456:TEST-token_abc`，擷取所有等級的 log（包括附帶的例外與 cause）、stdout、stderr。下列情況都看不到 `123456:TEST-token_abc` 和 `123456%3ATEST-token_abc`，原本的位置是 `***`：
  - `IOException` 的訊息含完整網址，重試到放棄（WARN 與 ERROR）。
  - 例外的 cause 訊息含完整網址。
  - 502 與 400 的回應內容含網址；網址剛好跨過 500 字的截短位置時，也不能留下半截 token。
  - 訊息全文含網址：放棄的 ERROR、關閉時的 WARN 都遮蔽，但送給 Telegram 的 `text` 不變。
  - 例外訊息含 URL 編碼後的 token。
  - token 改成 `123 456:TEST`（建立網址時就丟 `IllegalArgumentException`）→ 放棄，log 看不到 `123 456:TEST`。
  - token 是空字串 → ERROR 的訊息全文和原文相同，沒有多出 `***`。

**關閉與停用**
- AC-16：M1 正在等重試，M2、M3 在佇列 → 關閉後 5 秒內（實際時間）返回，執行緒已結束，之後沒有 HTTP。WARN 寫出 3 段與 M1、M2、M3 的全文。
  - M1 正在送（HTTP 卡住）時關閉 → 同樣的結果。
  - 一則 3 段的訊息已送出第 1 段時關閉 → WARN 是 2 段，只列（2/3）、（3/3）。
  - 佇列是空的 → 不寫 WARN。
  - 關閉後呼叫 `sendMessage` → 沒有 HTTP、不丟例外，WARN 含全文。
- AC-17：一次性模式：送出執行緒 `isDaemon()` = true。用 Spring context 建立 `TelegramApi` 後關閉，`telegram.enabled` 為 true 和 false 各一次 → 5 秒內結束，確認關閉時會自動呼叫收尾。`BacktestRunner`、`BriefingExportRunner`、`application-backtest.yml`、`application-briefing-export.yml` 都沒有修改。
- AC-18：`telegram.enabled=false`，呼叫 `sendMessage`、`sendSilentMessage` 各一次（其中一則 5,000 字）→ HTTP 0 次、佇列 0 段、debug log 共 2 行，關閉時沒有 WARN。

**分段**
- AC-19：長度邊界（單行 `a`）：
  - 4096 字 → 1 段，`text` 和原文完全相同。內容含 `\r\n` 的 4096 字訊息也一樣。
  - 4097 字 → 2 段：4,090 個 `a` + `\n（1/2）`（共 4096 字）、7 個 `a` + `\n（2/2）`（共 13 字）。
- AC-20：空行優先：
  - A（3,000 字，內有多個換行、沒有空行）+ `\r\n\r\n` + B（2,000 字，同樣條件）→ 2 段，內容剛好是 A 和 B。
  - A（4,090 字單行）+ `\n\n` + B（10 字）→ 2 段，第 1 段共 4096 字，內容剛好是 A。
  - 上面兩種都改用另一種換行（`\n` ↔ `\r\n`）→ 各段內容相同。
  - 下一個區塊本身放不下（Q3 的決定）：`🔔 收盤訊號｜12/01（一）` + `\r\n\r\n` + 100 行、每行 50 字、用 `\r\n` 連接、中間沒有空行 → 3 段，內容分別是標題那一行、78 行、22 行。
- AC-21：換行其次：100 行、每行 50 字、用 `\r\n` 連接、沒有空行（共 5,198 字），每行以全形空白開頭 → 2 段，分別是 78 行和 22 行。沒有一行被切開，第 2 段的第一個字是全形空白，第 1 段的標記前面不是 `\r\n\n` 或單獨的 `\r`。
- AC-22：emoji：4,089 個 `a` + E + 100 個 `b`（單行），E 分別是 `🟢`、`⚠️`、`👍🏽`、`🇺🇸`、`👨‍👩‍👧` → 2 段，第 1 段內容是 4,089 個 `a`，E 完整在第 2 段開頭。
  - `e` 後面接 5,000 個 U+0301（單一組合字元）→ 能結束，每段 ≤ 4096。
- AC-23：共同性質：約 50,000 字、含空行、換行與長行的訊息（空行裡沒有空白）→
  - 總段數 N ≥ 10，每段 ≤ 4096。
  - 每段最後一行依序是（1/N）到（N/N）。
  - 各段去掉標記行後串接，再去掉所有 `\r`、`\n`，和原文去掉所有 `\r`、`\n` 後相同。
  - 第 1 段的第一行等於原文的第一行。
  - 4,000 個 `a` + 200 個 `\n` → 1 段，沒有標記。
- AC-24：響鈴與靜音（看每一段的 `disable_notification`）：

| 訊息（都超過 4096 字） | 呼叫 | 預期 |
|---|---|---|
| 第一行 `🟢 買進訊號｜強度 ★★☆ 中` | `sendMessage` | 每段都沒有這個欄位（響鈴），第 1 段的第一行不變 |
| `🔔 收盤訊號…`，`🔴 賣出訊號` 在中間某一行 | `sendMessage` | 每段都響鈴 |
| `📋 每日簡報｜…`，沒有訊號行 | `sendMessage` | 每段都是 true（靜音） |
| 同上，`silent-non-signal=false` | `sendMessage` | 每段都響鈴 |
| 第一行 `🟢 買進訊號…` | `sendSilentMessage` | 每段都是 true（靜音） |

- AC-25：連續與各自重試：M1 有 3 段，M2 有 1 段 →
  - 都成功：順序（1/3）、（2/3）、（3/3）、M2，t = 0、1、2、3。M2 從另一個執行緒在送（1/3）的期間進佇列，順序仍然相同。
  - （2/3）回 400：（3/3）和 M2 照常送出，ERROR 1 筆，包含（2/3）那一段的全文。
  - （2/3）先 503 再 200：t = 0、1、3、4、5。
  - 3 段都一直回 503：嘗試次數是 34、3、1（和 AC-10 的 M1、M2、M3 相同，各段共用進佇列時間）。

**維持與交付**
- AC-26：`sendMessage(null)`、`sendMessage("")` 不對呼叫端丟例外，下一則照常送出。
- AC-27：呼叫端與邏輯不變：這次任務沒有修改 `task/`、`service/`、`model/` 的正式程式碼，包括 `SignalLog`、`PaperTradingScheduler`、`PortfolioSignalEvaluator`。`@EnableAsync` 保留（`DailyBriefingScheduler` 還在用）。
- AC-28：`application.yml` 只在 `telegram` 底下新增 `retry-timeout: 30m`、`send-interval: 1s` 與註解，其他行不變，包括使用者自己改的 `refresh-delay-ms: 60000`。不新增「`@Value` 預設值要等於 yml」的測試。
- AC-29：在 `src/main/java` 搜尋 `System.err`、`printStackTrace` → 只剩 `demo/FinnhubDemo.java`。
- AC-30：開工前就存在、尚未提交的改動（MA20 綠色標示任務的檔案、`paper-trading-settings.xlsx`）都保留。`TRADING_GUIDE.md` 只新增這次的內容，MA20 任務寫的段落不變。
- AC-31：`mvn test` 結束碼 0。既有 316 個測試都在而且通過。
  - 只有 `TelegramApiTest#disabledSendsNoHttpRequest` 可以調整（Q1 已定案），而且只能改「怎麼等佇列送完」和注入假時鐘、假等待。`enabled=false` 送 0 次、預設送 2 次的檢查都保留。其他 315 個測試一個字都不改；`TelegramApiTest` 可以新增測試方法與 import。
  - 正式程式不能有「沒啟動執行緒就在呼叫端同步送出」這種只給測試用的模式。
  - 新測試涵蓋 AC-1～AC-12、AC-14～AC-26，不真的等待重試或間隔，不連外網，`TelegramApiTest` 和新測試類別合計 ≤ 15 秒。
- AC-32：`TRADING_GUIDE.md` 的 §2.0、§8、§9 依需求 E 更新，逐項都有。

## 影響範圍

- **類別**（拆法只是建議，DEV 可以調整）：
  - `api/TelegramApi`：
    - 拿掉 `@Async`，`post` 改成「分段後進佇列」，加上關閉時的收尾（例如 `@PreDestroy`）。
    - `send(HttpRequest)` 加上 30 秒總上限。
  - 新增 `api/TelegramQueue`（送出執行緒、重試、關閉、遮蔽 token）：時鐘用注入的 `Clock`，等待用可替換的介面（做法同 `service/backtest/EarningsHistory.Sleeper`）。測試最好能不開執行緒，直接把佇列跑完。
  - 新增 `api/MessageSplitter`（純函式）。
- **測試上的限制**：
  - 既有測試直接使用 `new TelegramApi()`、`post(String, boolean)`、`send(HttpRequest)`、`body(...)`、`isSilent(...)`，而且用 `spy` 攔截 `post` 和 `send`。這些都要保留，`sendMessage` 仍以整則原文呼叫 `post`。
  - `PaperTradingSchedulerTest#disabledMeansNoBeanSoNothingIsReadWrittenOrSent` 把 `TelegramApi` 的 mock 放進 `ApplicationContextRunner`，Spring 仍會處理它的 `@Value` 與 `@Autowired` 欄位。那個 context 裡沒有 `telegram.*` 設定，字串也可能轉不成 `Duration`。新增的欄位不能讓這個測試失敗，這個測試也不能改。
  - 一次等待的長度不能超過該次應等的秒數，避免系統時鐘往回調時等太久。
- **設定**：`application.yml` 新增 `telegram.retry-timeout`、`telegram.send-interval`。
- **訊息與報表**：
  - 沒超過 4096 字的訊息不變。超過的分成多段，最後一行是標記。
  - Excel 沒有變化。
- **文件**：TRADING_GUIDE.md 的 §2.0、§8、§9。README.md 不用改。

## 待確認問題

全部已決定（2026-12-03，使用者的回覆由主 session 轉達）。下面保留問題與決定，供日後查考。

- Q1：`TelegramApiTest#disabledSendsNoHttpRequest` 的後半段假設 `sendMessage` 返回時 HTTP 已經送完，立刻檢查「送了 2 次」。改成佇列後這個假設不成立，和「呼叫端不會被卡住」衝突。可以調整這個測試嗎？
  - 決定：照建議，可以調整，但只改「怎麼等佇列送完」和注入假時鐘、假等待，兩個次數檢查都保留。其他 315 個測試不改，也不做只給測試用的同步模式。
  - 見 AC-31。
- Q2：需求沒提到的失敗（HTTP 1xx、3xx，以及網址格式錯誤這類不是網路問題的例外）要重試嗎？
  - 決定：照建議，不重試，直接放棄並寫 ERROR。這些多半是設定錯誤，重試也不會好，還會擋住後面的訊息。
  - 見需求 A.3、AC-9。
- Q3：某個區塊本身就超過 4096 字時（例如大跌日，收盤訊號的「🔴 賣出訊號」有 40 筆以上），照「優先在空行切」會讓第 1 段只剩標題 `🔔 收盤訊號｜12/01（一）`。可以接受嗎？
  - 決定：照建議，接受，照「優先在空行切」的原話做，不另外填滿第 1 段。
  - 見需求 B.3、AC-20。

## 變更紀錄
- 2026-12-03 初版
- 2026-12-03 使用者確認規格（「照建議，開始實作」，由主 session 轉達）：Q1～Q3 照 SD 建議定案，同步到需求 A.3、B.3 與 AC-9、AC-20、AC-31。AC 仍是 32 條，AC-20 多一個「下一個區塊本身放不下」的案例。規格定稿，交給 DEV 實作。
