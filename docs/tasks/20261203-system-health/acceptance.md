# 驗收：系統健康（報價中斷通知、請求總上限、log 寫入檔案）

依據：spec.md、dev-notes.md、qa-report.md（第 1 輪，以「補驗與更正」為準），加上 SD 自己讀的程式碼、新增的 5 個測試類別、三個 yml、`.gitignore` 與文件段落。
SD 不能執行指令，所以沒有跑測試，也沒有看 `git diff`。「既有測試與設定沒有改」是依 QA 的結果與 git status。

## AC

- AC-1～AC-6：✅ `QuoteOutageMonitor`。SD 逐條比對 `QuoteOutageMonitorTest` 的輸入與預期值，和規格的秒數、時間、長度相同；三種訊息與規格範例逐字相同。
- AC-7、AC-8：✅ `YahooChartApi#getQuote`、`FinnhubApi#getQuote`。`QuoteApiTest` 涵蓋規格列的每一種失敗、成功與中斷，以及 10 次 / 0 次呼叫和快取案例。
- AC-9：✅ 靜音欄位在 `QuoteApiTest#messagesFollowTheSilentSetting`，設定在 `QuoteOutageMonitorTest#settings`。「沒有呼叫 `SignalLog` 等」用依賴檢查代替 mock，可以接受：類別只依賴 `MarketHoursService`、`TelegramApi`。
- AC-10：✅ `synchronized` 加 `catch Throwable`。3 個執行緒的測試重複 20 次，Yahoo 與 Finnhub 各測一次送訊息丟例外。
- AC-11：✅ `TimedHttp#send`。QA 實測 5 種請求各 30.01～30.03 秒，log 有 `TimeoutException`，連線已關閉。
- AC-12：✅ `LogFileSettingsTest`，SD 另外讀過三個 yml 與 `.gitignore`。
- AC-13：✅ QA 補驗：主程式的檔案以 UTF-8 嚴格解碼，中文與 emoji 正確；兩個一次性 profile 沒有建立檔案。
- AC-14：✅ `Scheduler.java:256`，`SchedulerLogTest`。SD 用 grep 確認 `System.out` 只剩 `FinnhubDemo.java`。
- AC-15：✅ `TelegramQueue`，`TelegramSentLogTest`（SD 逐行讀過，見下）。
- AC-16：✅ `FinnhubApi#reason`，`QuoteApiTest#finnhubKeyIsMasked`：3 種例外 × 2 種請求，檢查所有 log、stdout、stderr。
- AC-17：✅ QA 重跑 514 / 514，結束碼 0。SD 確認 `logs/` 不存在。
- AC-18：✅ SD 對過 TRADING_GUIDE.md 與 README.md 的新增文字，需求 E 逐項都有，內容與規格一致。
- TRADING_GUIDE.md 同步：✅ §1、§2.0、§8、§9。

## QA 的缺口

1. **AC-1～AC-10 沒有逐一重讀斷言**：已補上，SD 讀過全部斷言，沒有發現過寬或漏掉的案例。
2. **AC-13 沒跑完整流程**：可以接受。log 檔在啟動時依設定決定；`LogFileSettingsTest` 確認合併後的 `LogFile.get(environment)` 是 null，流程跑到哪裡都不會寫檔。
3. **AC-15 沒有逐行審查**：已補上，SD 讀過整個 `TelegramQueue`。
   - 任何一段放棄，`sent` 就到不了 `segments`，不會寫 INFO。
   - 關閉時已經清空佇列的段，也不會再寫「已送出」。
   - 遮蔽在截短之前。從程式碼看不出重試、間隔、關閉的行為有改變，既有的 `TelegramDeliveryTest`（77 個）也通過。
4. **AC-12 只看 diff 沒有刪除行**：可以接受。只新增行而且沒有重複的鍵，就不會改到既有值（Spring Boot 不接受重複的鍵）。測試也檢查了 `refresh-delay-ms`、逾時、輪詢間隔與靜音設定。
5. **AC-18 沒核對文字**：已補上，見 AC-18。
6. **換檔、`.gz`、清理、沒有寫入權限**：可以接受，但仍是**沒有驗證過**。前三項是 Spring Boot 內建行為，設定值已有測試；「沒有寫入權限」和 DEV 實際試過的「存取被拒」都是開檔失敗，推論合理。建議上線隔天看一次 `logs/` 有沒有 `.gz`。

## 文件的預設路徑

不用改。README.md §5 已經寫明預設路徑是 `G:/ws_2026/stock/...`，其他路徑參數也都寫成相對於專案根目錄（例如 `paper-trading-settings.xlsx`、`reports/backtest-cache`）。

## DEV 的解讀

全部接受：

- `getFirstTrade` 不算報價結果、端點格式錯誤不算失敗：和名詞表一致。前者的代價是清單只有一檔時，恢復通知可能晚幾分鐘。
- 財報請求算「請求」：停頓的定義是請求結束的間隔，和日 K 一致。
- 在鎖裡取時間與送訊息、送出時出錯也算通知過、移出佇列後才寫 INFO、200 字以 code point 計算、`FinnhubApi` 格式錯誤改回傳 empty：都沒有違反規格。最後一項是 AC-16 要求的。

## 備註（不影響判定）

- **工作目錄混有別的改動，提交前要分開**：`portfolio-now.html`、`PortfolioWebPageTest.java` 不在這個任務的範圍，dev-notes 也沒有列。README.md 第 141～153 行介紹這個網頁，也不屬於本任務。
  - `target/surefire-reports` 目前加總是 517，比 QA 的 514 多 3 個，正好是 `PortfolioWebPageTest`。QA 的結論只涵蓋 514 個。
  - 本次沒有驗收這些檔案。repo 是公開的，提交 `portfolio-now.html` 前要先確認裡面沒有個人資料。
- QA 第一版啟動時讀到真實觀察清單，並用假金鑰嘗試連線 Yahoo 與 Finnhub（都是 SSL 失敗），QA 已更正。以後手動啟動要先把端點與所有檔案路徑都指到假的位置。

RESULT: ACCEPT
