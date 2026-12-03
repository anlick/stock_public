# 系統健康：報價中斷通知、請求總上限、log 寫入檔案

## 背景與目的

- Yahoo 是非官方端點。全部抓不到時只有 log，手機上看起來像「今天很安靜」，停損停利其實沒在檢查。
- `YahooChartApi`、`FinnhubApi` 的 10 秒逾時不含讀取回應內容。內容卡住時，排程執行緒會一直等，連「失敗」都不會發生。
- log 只有主控台，關掉視窗就沒了。Telegram 放棄的訊息全文也只在 log。
- `Scheduler.java` 的盤中告警用 `System.out.println`，不會進 log 檔。

## 需求

### A. 報價中斷通知

**名詞**（Yahoo 與 Finnhub 各算各的，互不影響）

| 名詞 | 定義 |
|---|---|
| 報價結果 | `YahooChartApi.getQuote` / `FinnhubApi.getQuote` **真的送出 HTTP** 後的成功或失敗。時間用結果回來當下的 `Clock`，不用呼叫端傳入的 `now`（一輪可能跑好幾分鐘）。45 秒快取命中不算成功也不算失敗 |
| 失敗 | 非 200、連線錯誤、逾時（含 30 秒總上限）、無法解析。Yahoo 沒有 `result` 或 `currentTradingPeriod`、Finnhub 沒有有效的 `c`，都算無法解析 |
| 成功 | 失敗以外的回應。Yahoo 時段是 `CLOSED` 或還沒有成交、Finnhub `c` = 0 都算成功 |
| 都不算 | 執行緒被中斷（程式關閉） |
| 監控時段 | Yahoo：交易日美東 04:00（含）～20:00（不含）。Finnhub：交易日，且 `MarketHoursService.isRegularSession` 為 true。交易日用 `TradingCalendar` 判斷 |
| 一輪 | 連續失敗中的 1 分鐘格：第一次失敗是第 1 輪；某次失敗距離這一輪的開始 ≥ 60 秒，就是下一輪的開始。和排程跑完一遍清單無關（Q1 已定案） |
| 停頓 | 同一來源在監控時段內，相鄰兩次請求結束的時間相隔超過 3 分鐘（電腦睡眠、收盤、休市）。這裡連日 K 請求也算請求，避免啟動時逐檔補日 K 逾時被誤認為睡眠。恢復的那次成功不管在不在時段內，都算最後一次 |

**規則**

1. 只有監控時段內的失敗才計入。時段外的失敗當作沒發生。
2. 任何一檔成功就重新計算。成功不限時段（Q2 已定案）。
3. **中斷通知**：從連續失敗的第一次失敗起，滿 N 分鐘（Yahoo 5、Finnhub 10）而且至少 5 輪，在達標的那次失敗結果當下推播一則。
4. **再提醒**：還沒恢復，距離上一則通知 ≥ 60 分鐘，而且目前這段連續失敗已達規則 3 的門檻 → 再推播一則，標題改成「仍中斷」。
5. **停頓**：停頓後的第一次結果是失敗時，連續失敗從這一次重新起算（起點與輪數都重來）。已經通知過的中斷仍然算同一次，開始時間不變。
6. **恢復通知**：發過中斷通知後的第一次成功，當下推播一則，監控時段外也一樣（Q2 已定案）。沒有發過就不發。
7. **中斷長度** = 現在 − 開始時間 − 這次中斷期間所有停頓的時間，無條件捨去到分鐘。未滿 60 分鐘寫 `N 分鐘`，其他寫 `H 小時 M 分鐘`。
8. 用 `TelegramApi.sendMessage` 送出，照現有規則靜音。不進 `SignalLog`、不觸發模擬交易、不看 `muted-symbols.txt`。
9. 判斷只看既有請求的結果，不新增任何對 Yahoo、Finnhub 的呼叫。監控本身出錯不能影響報價與呼叫端。
10. 狀態只放記憶體，重啟後重新計算。

**訊息**（換行沿用其他訊息的做法；時間格式 `MM/dd HH:mm`）

```
⚠️ 報價中斷｜Yahoo
開始：美東 12/03 10:00／台北 12/03 23:00（已 5 分鐘）
全部代號都抓不到報價，這些提醒目前沒有檢查：
・持股賣點（停損、停利、跌破 20 日低點）、觀察買點、持股財報提醒
・盤前盤後警示、盤前盤後買入 / 賣出告警、時段摘要
・🧪 模擬交易的成交與出場
停損停利請自己看券商報價，恢復時會再通知
```

```
⚠️ 報價中斷｜Finnhub
開始：美東 12/03 10:00／台北 12/03 23:00（已 10 分鐘）
全部代號都抓不到現價，這些提醒目前沒有檢查：
・盤中買入 / 賣出告警（portfolio.xlsx）
・portfolio-now-prices.csv 的現價也不會更新
你設的價位請自己看券商報價，恢復時會再通知
```

再提醒只把第一行改成 `⚠️ 報價仍中斷｜Yahoo`（或 Finnhub），並更新「已 …」。

```
✅ 報價恢復｜Yahoo
開始：美東 12/03 10:00／台北 12/03 23:00
恢復：美東 12/03 11:30／台北 12/04 00:30
長度：1 小時 30 分鐘
中斷期間的訊號沒有檢查，碰到又彈回的價位不會補發，請自己看這段期間的價格
```

有停頓時，「已 …」與「長度」的時間後面加上 `，不含電腦睡眠或沒有檢查的時間`，例如 `（已 15 分鐘，不含電腦睡眠或沒有檢查的時間）`。

### B. 請求總上限

- Yahoo 與 Finnhub 的**每一種**請求（報價、日 K、歷史日 K、財報），從送出到讀完內容最多 30 秒（常數）。超過就取消連線，當作逾時失敗。
- `connect-timeout`、`request-timeout` 的 10 秒不變。
- 失敗的 log 至少要有例外類別名稱（`TimeoutException` 的訊息是 null）。

### C. log 檔

1. 主程式的 log 同時寫主控台與 `logs/stock.log`，UTF-8。每天（電腦時區的午夜）或滿 10 MB 換檔，保留 30 天，總量上限 500 MB。用 Spring Boot 內建的 `logging.*` 設定，舊檔沿用預設檔名與 `.gz` 壓縮。
2. 路徑：`logging.file.name: ${STOCK_LOG_FILE:G:/ws_2026/stock/logs/stock.log}`。環境變數不能叫 `LOG_FILE`，那是 Spring Boot / Logback 內部用的名稱。`.gitignore` 加 `/logs/`。
3. 回測與簡報匯出只寫主控台、不寫檔（Q3 已定案），就算設了 `STOCK_LOG_FILE` 也一樣。
4. `Scheduler.java` 的 `System.out.println` 改成 INFO log，保留訊息全文。
5. Telegram 每則訊息的**所有段**都送出後，寫一行 INFO：`Telegram 已送出：<第一行>（N 段，嘗試 M 次）`。
   - 第一行 = 原文第一個有字的行，先遮蔽 token，再截到 200 字。M 是各段嘗試次數的總和。
   - 有任何一段放棄，或程式關閉而沒送完，就不寫這一行（已有 ERROR / WARN）。
6. log（主控台與檔案）不能出現 bot token 與 `FINNHUB_API_KEY`，包含例外訊息、cause 裡的網址與 URL 編碼後的樣子，原位置換成 `***`。`FinnhubApi` 不把例外物件直接交給 logger。
7. 跑測試不能產生或寫入 `logs/`。

### D. 設定（附中文註解）

| 參數 | 值 | 意思 |
|---|---|---|
| `stock.quote-outage.enabled` | `true` | false = 不發中斷與恢復通知 |
| `stock.quote-outage.yahoo-minutes` | `5` | Yahoo 連續失敗幾分鐘才通知；小於 1 當作 1 |
| `stock.quote-outage.finnhub-minutes` | `10` | Finnhub，同上 |
| `logging.file.name` | 見 C.2 | log 檔位置 |
| `logging.charset.file` | `UTF-8` | |
| `logging.logback.rollingpolicy.max-file-size` / `max-history` / `total-size-cap` | `10MB` / `30` / `500MB` | |

- 5 輪、60 分鐘、3 分鐘停頓、30 秒、200 字寫成常數。
- `application-backtest.yml`、`application-briefing-export.yml`：`logging.file.name: ""`、`stock.quote-outage.enabled: false`。

### E. 文件

- TRADING_GUIDE.md
  - §1：表格補「報價中斷 / 報價恢復」，靜音說明補這兩種訊息。
  - §2.0「不標示買賣的訊息」：補這兩種訊息。
  - §8 限制：
    - 程式當掉、電腦關機不會通知；重啟後重新計算，重啟前的中斷不發恢復通知。
    - 整個網路斷線時 Telegram 也送不出去，中斷通知會遲到；超過 30 分鐘會放棄，只收到恢復通知。
    - 只偵測「全部失敗」：單一代號失敗、資料過期但格式正確都不會通知。清單只有一檔時，那一檔抓不到就等於全部失敗。
    - 3 分鐘以內的睡眠會算進中斷時間；報價輪詢間隔調到 3 分鐘以上，就不會有中斷通知。
  - §9：補 D 的參數與環境變數 `STOCK_LOG_FILE`。
- README.md
  - §5：環境變數表與範例補 `STOCK_LOG_FILE`。
  - §8：補 log 檔位置（含舊檔 `.gz`、回測與簡報匯出不寫檔），以及 log 檔路徑不存在或無法寫入時的症狀（由 DEV 實際試一次再寫）與處理。

### F. 必須維持

- 既有警示的門檻、時機、內容不變。Yahoo 45 秒快取不變。
- 既有 416 個測試一個字都不改，全部通過。

## 範圍外

- 程式當掉或電腦關機的通知。
- 單一代號抓不到報價的通知。
- 備援報價來源、資料過期但格式正確的偵測。
- 收盤工作補跑。
- 回測與簡報匯出的 log 檔。

## 驗收條件

**共同前提**：離線，用可推進的 `Clock`，不真的等待。t 從 2026-12-03（四，交易日）美東 10:00 起算。沒特別寫時，每 60 秒一次失敗結果，設定是預設值。

**報價中斷**
- AC-1（門檻，Yahoo）：
  - 失敗在 t = 0、60、120、180、240、299 秒 → 0 則；t = 300 → 1 則；之後每 60 秒失敗到 t = 3840 → 仍是 1 則。
  - 失敗在 t = 0、150、300、450 秒（4 輪）→ 0 則；t = 600（第 5 輪）→ 1 則。
  - 逾時很慢：從 t = 10 起每 10 秒一檔失敗 → t = 300 時 0 則，t = 310 時 1 則。
- AC-2（重新計算）：失敗 t = 0～240 秒，t = 270 有一檔成功，t = 300 起又失敗 → t = 540 時 0 則，t = 600 時 1 則，開始時間是美東 10:05。
  - 失敗 4 分鐘後成功 → 中斷與恢復通知都是 0 則。
- AC-3（再提醒與恢復）：持續失敗 → t = 5 分鐘第 1 則，t = 65 分鐘第 2 則（`⚠️ 報價仍中斷｜Yahoo`、已 1 小時 5 分鐘）。t = 90 分鐘成功 → 1 則恢復，內容和需求 A 的範例逐字相同。之後再成功 → 沒有新訊息。
- AC-4（睡眠 3 小時）：
  - 沒通知過：失敗 t = 0～3 分鐘，下一次失敗在 t = 183 分鐘 → 0 則；繼續失敗到 t = 188 分鐘 → 1 則，開始是美東 13:03、已 5 分鐘。
  - 通知過：失敗 t = 0～10 分鐘（1 則），下一次失敗在 t = 190 分鐘 → 沒有新訊息；t = 195 分鐘 → 「仍中斷」1 則，開始美東 10:00、已 15 分鐘；t = 196 分鐘成功 → 恢復 1 則，恢復美東 13:16、長度 16 分鐘。兩則都有「不含電腦睡眠…」。
  - 通知過，醒來第一次就成功（t = 190 分鐘）→ 立刻 1 則恢復，長度 10 分鐘。
  - 不是睡眠：報價失敗在 t = 0、60 秒，t = 70～360 秒只有日 K 請求每 10 秒失敗一次，之後報價失敗在 t = 370、430、490 秒 → t = 490 時 1 則，開始美東 10:00。
- AC-5（時段，各連續失敗 30 分鐘）：
  - Yahoo：2026-12-25（休市）10:00、12-05（六）10:00、12-03 20:00、12-03 03:30～03:59 → 各 0 則。12-03 19:56 開始 → 0 則。12-03 03:50 開始 → 04:05 才 1 則，開始是 04:00。
  - Finnhub：12-03 09:00 開始 → 09:40 才 1 則，開始是 09:30。12-03 16:00 開始 → 0 則。12-25 10:00，而且當天沒有 Yahoo 時段資料 → 0 則。
  - 時段外恢復（Q2）：Finnhub 在 12-03 15:40 開始每 60 秒失敗到 18:00，18:00 那次改為成功 → 15:50 中斷 1 則，18:00 當下恢復 1 則（恢復美東 18:00、長度 19 分鐘、有「不含電腦睡眠…」）。16:00 之後沒有中斷或再提醒。
- AC-6（分開計算）：兩個來源都持續失敗 → Yahoo 在 t = 5 分鐘、Finnhub 在 t = 10 分鐘各 1 則（t = 9 分 59 秒時 Finnhub 0 則）。Yahoo 在 t = 7 分鐘恢復，不影響 Finnhub 的計算。
- AC-7（分類，經過 `getQuote` 與假 HTTP）：
  - 失敗：404、429、500、`ConnectException`、`HttpTimeoutException`、`TimeoutException`、內容 `<html>`、`{}`；Yahoo 沒有 `currentTradingPeriod`；Finnhub 的 `c` 是 null。
  - 成功：Yahoo `CLOSED`、Yahoo 盤前還沒成交、Finnhub `c` = 0。
  - 都不算：`InterruptedException`。
- AC-8（呼叫次數與快取）：10 檔呼叫一輪 → HTTP 10 次；30 秒後再一輪 → 0 次。`enabled` 是 true 或 false，次數都相同。
  - A 在 t = 0 成功（進快取），B 在 t = 10 秒失敗，t = 40 秒 A 命中快取 → B 的連續失敗仍從 t = 10 秒起算。
- AC-9（訊息性質）：Yahoo、Finnhub 的中斷通知和需求 A 的範例逐字相同。請求內容有 `disable_notification: true`；`silent-non-signal=false` 時沒有這個欄位。`SignalLog`、模擬交易、`MuteList` 都沒有被呼叫。
  - `enabled=false` → 0 則。`yahoo-minutes=2` → t = 240 秒（第 5 輪）1 則。`yahoo-minutes=0` 當作 1，不丟例外。
- AC-10（並行與隔離）：3 個執行緒同時回報達標的失敗 → 剛好 1 則。送訊息時丟例外 → `getQuote` 照常回傳，不丟例外。

**請求總上限**
- AC-11（QA 手動，127.0.0.1 假伺服器只回 200 標頭與部分內容）：Yahoo 的 `getQuote`、`getDailyBars`，Finnhub 的 `getQuote`、`getEarnings` → 各在 30～35 秒內回傳空結果，log 看得出是逾時，連線已取消。另外讀程式碼確認 `getDailyBarsBetween` 走同一條路。不放進單元測試。

**log**
- AC-12（設定檔，單元測試）：`application.yml` 有 D 的值，兩個一次性 profile 的 `logging.file.name` 是空字串、`stock.quote-outage.enabled` 是 false。`.gitignore` 有 `/logs/`。既有設定值不變（包括 `refresh-delay-ms: 60000`）。
- AC-13（QA 手動，假金鑰、關掉排程與 Telegram、`STOCK_LOG_FILE` 指到暫存資料夾）：主程式啟動 → 主控台與該檔都有 log，中文與 emoji 用 UTF-8 讀得正確。同一個環境變數下，以 `backtest`、`briefing-export` profile 啟動 → 沒有建立或寫入任何 log 檔。
- AC-14（`Scheduler`）：觸發一則 `portfolio.xlsx` 告警 → 1 筆 INFO 含訊息全文。`src/main/java` 的 `System.out` 只剩 `demo/FinnhubDemo.java`。Telegram 內容與冷卻不變。
- AC-15（Telegram INFO）：
  - `🔴 賣出訊號｜強度 ★★★ 強\n持股停損 AAA`，先 503 再 200 → 1 行 INFO `Telegram 已送出：🔴 賣出訊號｜強度 ★★★ 強（1 段，嘗試 2 次）`，不含 `持股停損`。
  - 3 段都成功 → 只有 1 行，`（3 段，嘗試 3 次）`。(2/3) 回 400 → 0 行。
  - 第一行 5,000 個 `a` → log 只有前 200 個。第一行含 bot token → 顯示 `***`。
- AC-16（金鑰遮蔽）：key = `TEST key/123`。`getQuote` 與 `getEarnings` 各自遇到「訊息含完整網址」與「cause 含完整網址」的 `IOException`，以及端點格式錯誤造成的 `IllegalArgumentException`（訊息含網址）→ 所有等級的 log（含附帶例外）、stdout、stderr 都沒有 `TEST key/123`、`TEST+key%2F123`、`TEST%20key%2F123`，原位置是 `***`。回傳仍是 empty。

**交付**
- AC-17：`mvn test` 結束碼 0，既有 416 個測試沒有修改而且通過，新測試涵蓋 AC-1～AC-10、AC-12、AC-14～AC-16。測試前後 `logs/` 都不存在（原本就有時，檔案內容與修改時間不變）。
- AC-18：TRADING_GUIDE.md 與 README.md 依需求 E 更新，逐項都有。

## 影響範圍

- **類別**（拆法是建議，DEV 可以調整）：
  - 新增 `service/QuoteOutageMonitor`：記錄結果、判斷、組訊息、送出。要能同時被多個排程執行緒呼叫。
  - `api/YahooChartApi`、`api/FinnhubApi`：回報結果、30 秒總上限（做法同 `TelegramApi.send`，可以抽成共用）、Finnhub 金鑰遮蔽（沿用 `TokenMask`、`TelegramQueue.reason`）。HTTP 送出抽成可以在測試替換的方法。
  - `api/TelegramQueue`：成功送出的 INFO。`task/Scheduler`：改用 log。
- **測試上的限制**：
  - 既有建構子不能變：`StockPriceRefreshScheduler`（3 個參數）、`ExtendedHoursAlertScheduler`（11 個參數）、`TelegramQueue` 的 5 參數建構子。所以回報結果放在 API 類別，不放在排程。
  - `YahooChartApi`、`FinnhubApi` 的新依賴用建構子注入，不用 `@Autowired` / `@Value` 欄位。`PaperTradingSchedulerTest` 會把 mock 放進 Spring context，欄位會被處理而失敗。
- **設定**：`application.yml`、`application-backtest.yml`、`application-briefing-export.yml`、`.gitignore`。
- **訊息與報表**：新增報價中斷、仍中斷、恢復三種訊息。Excel 沒有變化。
- **文件**：TRADING_GUIDE.md §1、§2.0、§8、§9；README.md §5、§8。

## 待確認問題

全部已定案（2026-12-03，使用者的回覆由主 session 轉達）。下面保留問題與決定，供日後查考。

- Q1：「至少失敗 5 輪」的「一輪」怎麼算？
  - (a) 1 分鐘內有失敗、沒有任何成功，就算一輪。
  - (b) 排程把清單全部抓過一遍才算一輪。
  - 差別在「每檔都等到逾時」的情況：25 檔 × 10 秒，一遍約 4 分鐘，5 遍加上間隔要 25 分鐘左右才通知；50 檔約 45 分鐘。(a) 仍然是 5 分鐘。一般的快速失敗兩者相同。
  - 決定：照建議，採 (a)。見需求 A 的名詞表、AC-1。
- Q2：已經通知中斷後，在監控時段外恢復（例如 Finnhub 在美東 16:05 恢復、Yahoo 在休市日第一次抓到），要當下就發恢復通知嗎？
  - 決定：照建議，當下就發。訊息是靜音的，恢復時間也才準。中斷通知與再提醒仍只在監控時段內發。見需求 A 規則 2、6，AC-5。
- Q3：回測與簡報匯出要不要有自己的 log 檔？
  - 決定：照建議，不要，維持只寫主控台。見需求 C.3，AC-12、AC-13。

## 變更紀錄
- 2026-12-03 初版
- 2026-12-03 使用者確認規格（「照建議，開始實作」，由主 session 轉達）：Q1～Q3 照 SD 建議定案，同步到需求 A、C.3 與 AC-5。AC 仍是 18 條，AC-5 多一個「時段外恢復」的案例。規格定稿，交給 DEV 實作。
