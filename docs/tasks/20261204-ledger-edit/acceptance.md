# 驗收：美股帳本改用 SQLite 階段 2b「網頁記帳」

## 驗收方式

- SD 讀了 `spec.md`、`dev-notes.md`、`qa-report.md`（第 1 輪 PASS，沒有必修，有三項建議）。
- SD 另外打開下列實作對照規格：
  - `LocalOnlyFilter`：白名單、Origin、Content-Type、防內嵌標頭。
  - `LedgerWebController`：寫入介面、非預期例外的 503。
  - `EncodedSlashCustomizer`。
  - `LedgerEditor`：`edit`、`checkOversold`、刪除股票的持股判斷、`recordDailyAssets`。
  - `LedgerBackup`。
  - `LedgerImporter`：`checkTarget`、`moveIntoPlace`、`describe`、`refuse`。
  - `LedgerApi`：持股與股票清單一一對應。
  - `AfterCloseReportScheduler.writeLedgerSnapshot`。
  - `application.yml` 的五個新參數。
  - `reports/portfolio-now.html` 的兩處 `fetch`。
  - `TRADING_GUIDE.md` §2.6、§2.8、§2.12、§2.13、§9，以及 `README.md` 的相關段落。
- SD 沒有重跑測試，也沒有跑 git。下列結果都依 QA 的紀錄：
  - `mvn test` 結束碼 0：649 個，失敗 0、錯誤 0、略過 2。略過的是既有、依環境條件略過的測試。
  - `git status` 和 dev-notes 的改動清單相同，沒有個人檔案或資料庫被加入。
- 補充驗測（啟動主程式）沒有做：主程式會發真的 Telegram，主 session 請 DEV、QA 都不做。這一項不是 AC，之後由使用者決定。
- DEV 在 scratchpad 用 VS Code 內附的 Electron 當 Node，跑過網頁的語法檢查與假 DOM 的表單流程。過程不連網，檔案沒有進 repo，也不是測試的一部分。

測試類別簡寫：
- 寫入與安全：ES = `LedgerEditSecurityTest`、ET = `LedgerEditTest`
- 備份、匯入：BT = `LedgerBackupTest`、IW = `LedgerImportWebEditsTest`、RT = `LedgerImportRunnerTest`
- 排程：DA = `LedgerDailyAssetSchedulerTest`、SN = `AfterCloseLedgerSnapshotTest`
- 網頁：WP = `PortfolioWebPageTest`

## 驗收條件

### 寫入介面的安全
- AC-1：✅ `LocalOnlyFilter.sameOrigin`：Origin 要等於 `http://` 加上 Host，在開資料庫之前就檢查。ES `origin` 測了規格列的 8 種被拒情況，以及同源的 127.0.0.1。
- AC-2：✅ 媒體類型不是 `application/json` 時，filter 回 415。controller 開啟重複鍵與多餘內容的檢查；`LedgerEditor.parse` 擋不認得的鍵、計算欄與 `seq`；解析錯誤不回傳解析器的訊息。測試：ES `jsonOnly`。
- AC-3：✅ 白名單用原始 URI 完全比對三個網址；寫入網址只收 POST。每個回應都在 filter 的第一步加上 `X-Frame-Options: DENY` 與 `frame-ancestors 'none'`，所以 403、404 也有。
  - `EncodedSlashCustomizer` 讓 `%2F` 交給 filter，由 filter 回 404。SD 同意 QA 的判斷：這不會降低安全性。
  - 測試：ES `urlsMethodsAndFraming`；2a 的 `LedgerWebServerTest` 照樣通過。
- AC-4：✅ `unexpected` 回固定訊息，log 只寫類別名稱，由 `LedgerProblemLog` 去重。`GET` 與寫入都適用，組 JSON 的例外也接住了（2a 驗收留下的第 1 項）。測試：ES `unexpectedExceptions`。

### 寫入規則
- AC-5～AC-13：✅ 依 QA 逐條核對的紀錄，每條都有對應的 ET 方法，數字和規格的預期值相同。
  - 方法：`addTransaction`、`updatePastTransaction`、`oversold`、`transactionChecks`、`stockList`、`settings`、`dailyAssets`、`monthlyAssets`、`typesAndPartialUpdates`。
  - SD 另外確認了兩件事：
    - `checkOversold` 比較的是寫入前後各 Ticker 的超賣列數，和 Q25 相同。
    - 刪除股票或改代號時，持股判斷用 `SHARE_EPSILON`，和 3.2 相同。
- AC-9 的一一對應（2a 驗收留下的第 2 項）：✅ 兩層保證：
  - 寫入規則擋下空白或重複的 Ticker。
  - `LedgerApi.holdings` 遇到筆數或 Ticker 對不上時丟出例外，回應走 AC-4 的 503。
  - ET `stockList` 在每一次寫入後都檢查 `holdingsMatchStocks`。
- AC-14：✅ 測試：ET `revision`。其中確認了現價寫入與快照寫入不會改 `revision`。
- AC-15：✅ 測試：ET `versions`、`waitsForTheWriteLock`。`PortfolioPriceLedgerTest#upgradesVersion1` 的版本號改成 3。
- AC-16：✅ 成功寫入的 INFO 只有資料表、動作、seq、revision。ET `logIsClean` 用 `@AfterEach` 套用在每個寫入測試。
- AC-17：✅ 測試：ET `readApi`。有網頁記帳旗標時，`workbookNewer` 是 false，也不再提醒重新匯入。

### 匯入工具
- AC-18：✅ 檢查兩次：
  - `checkTarget` 在讀活頁簿之前。
  - `moveIntoPlace` 在確認舊資料庫沒有在使用之後，再檢查一次。
  - 有網頁記帳旗標的訊息優先於「資料庫已存在」。版本 ≥ 4 會停止；讀不到旗標也停止，不會猜。
  - 測試：IW 四個方法；RT `refusesWebEditedDatabases`（結束碼 1）。
- AC-19：✅ 匯入直接建立版本 3。換檔前把舊資料庫的快照寫進新資料庫，`prices` 不帶過去。測試：IW `newDatabaseIsVersion3`、`carriesHoldingsSnapshots`。

### 備份、自動記錄、持股快照
- AC-20：✅ `LedgerBackup`：
  - 用 `VACUUM INTO` 先寫成 `.part`，完成後才改名。
  - 只把符合檔名格式的檔案當成備份，也只刪這些檔案。
  - 備份失敗時丟出 503 用的例外，這次不寫入。
  - 測試：BT 四個方法。
- AC-21：✅ `recordDailyAssets` 的流程：
  - 先在交易外判斷要不要記；要記時先備份，再在寫入交易裡重新判斷一次，才新增那一列。
  - 新增時只把 `revision` 加 1，不改 `web_edited_at`。
  - 測試：DA 十個方法。
- AC-22：✅ `writeLedgerSnapshot` 用和 Excel 同一份 `holdingsSheets` 的「持股」列，Excel 與資料庫各自接住例外，之後照常呼叫 `signalLog.updateReturns`。測試：SN 十個方法；既有的 `AfterCloseReportSchedulerTest`、`ReportExporterTest` 不變並通過。

### 網頁
- AC-23：✅ 網頁兩處 `fetch` 的第一個參數都是 `'/api/` 開頭；`method: 'POST'` 只出現在 `fetch('/api/ledger/edit'` 裡。CSP 與 `http(s)://` 的限制沒有放寬。測試：WP `onlyPostsToTheEditApi` 與既有的方法。
- AC-24：✅ 依 QA 逐項讀程式碼的紀錄（10.1～10.3）。
  - 瀏覽器的實際行為沒有離線測試。DEV 的假 DOM 流程只是補充，合併後請使用者實際用一次（spec「合併後請使用者確認」）。

### 測試與文件
- AC-25：✅ 新測試都離線，沒有啟動主程式。既有測試的修改都在允許範圍內（依 QA 看過 diff 的紀錄）：
  - 版本號：2 改 3；「不認得的版本」從 3 改 4，因為 3 現在是正確版本。
  - 建構子改變。
  - `method:` 的規則。
  - 測試輔助類別多了兩個方法。
  - `mvn test` 結束碼依 QA 的紀錄。
- AC-26：✅ 見下一節。

## 文件同步

- TRADING_GUIDE.md 同步：✅
  - §2.6：持股仍讀 xlsx，網頁記的交易不影響提醒。
  - §2.8：持股快照也寫進資料庫，歷史不匯入。
  - §2.12：重新匯入在有網頁記帳之後會停止，訊息和程式一致；持股快照會帶到新資料庫。
  - §2.13：改名「用網頁看帳與記帳」，涵蓋：
    - 記帳、超賣確認、「資料已經被改過」、第一次記帳、雙邊記帳。
    - 自動記錄（含夏令時間）、備份與還原、只有本機能寫入。
  - §9：五個新參數與 `LEDGER_BACKUP_DIR`，預設值和 `application.yml` 一致。
- README.md：✅ 第 4 節網頁段落、第 5 節 `LEDGER_BACKUP_DIR`、第 6 節重新匯入被擋下，三處都更新了。
- CLAUDE.md：規格不要求修改。測試總數「298 個」已經過時，由主 session 問使用者，不在這次驗收範圍。

## 對 QA [建議] 的判斷

1. **備份在需要讀資料庫的檢查之前**：2b 不改，留到之後。
   - 實際順序：`parse` 的格式檢查在備份**之前**，格式錯誤的 400 不會備份。需要讀資料庫的檢查（重複、超賣、`revision`）在寫入交易裡，排在備份之後。
   - 符合規格第 7 節「每天第一次寫入帳本資料之前備份」：被拒的請求沒有改任何資料，所以這份備份仍是當天第一次寫入前的內容。
   - 變成 503 只會發生在備份本身失敗時。這時任何寫入都存不了，先修好備份才是正確的處理。
   - 要改成「通過檢查才備份」，得在寫入鎖裡備份，但 `VACUUM INTO` 不能在交易裡執行，改動會比問題大。
2. **自動記錄用 `shares() == 0`**：不是問題，不用改。
   - `LedgerCalculator` 寫入持股股數時已經用 `snap` 把絕對值小於 1e-8 的殘值歸零，所以 `== 0` 就等於用 `SHARE_EPSILON` 判斷。
   - 這和 `missingPrices`（`!= 0`）、市值的判斷一致。
   - 之後有人碰到這段時，可以補一行註解說明。
3. **`<dialog>` 按 Esc 會丟掉輸入**：不擋驗收，留到之後。
   - 規格 10.1 要求的是請求失敗時保留表單，Esc 是使用者自己取消，不在 AC 裡。
   - 合併後請使用者實際用用看。覺得容易誤按，再加「有改過就先確認」。這是小修，改網頁之後只要 QA 讀程式碼、重跑 WP。

## 留到後面

- 上面第 1、3 點的建議（使用者覺得有需要時）。
- 補充驗測（啟動主程式）：要不要做、什麼時候做，由使用者決定。條件見 spec「工作位置與啟動限制」與「補充驗測」：
  - 要用暫存資料庫，不碰正式資料庫。
  - 驗測完要停止主程式並告訴使用者。
- 合併後請使用者確認 spec 列的三項。特別注意：**第一次在網頁存檔之後，匯入工具就不能再覆蓋資料庫**。建議開始用網頁記帳的那天，先在 Calc 存檔、重新匯入一次。
- 階段 4：訊號、持股快照的持股、模擬交易改讀資料庫之後，雙邊記帳（C3）才結束。
- `CLAUDE.md` 的測試總數：由主 session 問使用者。

## 結論

26 條 AC 都有對應的實作，也都有測試或讀程式碼的紀錄。QA 判 PASS，沒有需要退回的實作問題，也沒有需求本身的問題。使用者已確認 C3、C4、Q3、Q6、Q9、Q25、Q26，Q27～Q31 沒有反對；確認紀錄與驗收時補記的 DEV 決定都已寫進 spec 的「待確認問題」與「變更紀錄」。

RESULT: ACCEPT
