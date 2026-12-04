# QA 報告：階段 2b 網頁記帳

## 第 1 輪（PASS）

### AC 檢查

工作位置確認：branch `sqlite-ledger`，路徑 `G:\ws_2026\stock\.claude\worktrees\sqlite-ledger`。沒有修改任何檔案，也沒有啟動主程式。

- AC-1：PASS｜`LocalOnlyFilter.java:68`（`sameOrigin`，行 102-107）在開資料庫前比對 Origin。測試 `web/LedgerEditSecurityTest#origin`（行 79-110）涵蓋沒有 Origin、null、evil、`.evil.example`、別的埠、https、127 對 localhost、Host evil 共 8 種，都回 403、`dump()` 相同、回應不含網頁與帳本資料。127.0.0.1 配 127.0.0.1 回 200。
- AC-2：PASS｜`LocalOnlyFilter.java:73`（`json()`）與 `LedgerEditor.parse`（行 186-258）。測試 `LedgerEditSecurityTest#jsonOnly`（行 114-146）涵蓋 text/plain、form、multipart、沒有 Content-Type 都是 415，`abc`、`[]`、缺 revision、多一個 foo、row 有 realized、row 有 seq 都是 400，資料庫不變，charset=UTF-8 回 200。
- AC-3：PASS｜`LedgerEditSecurityTest#urlsMethodsAndFraming`（行 150-196）涵蓋 GET/PUT/PATCH/DELETE 405、`POST /` 與 `POST /api/ledger` 405、`/edit/`、`/edit%2f..`、`/api/ledger/x` 404、OPTIONS 沒有 `access-control-allow*`、各種回應都有 `X-Frame-Options: DENY` 與 `frame-ancestors 'none'`。2a 的 `LedgerWebServerTest`、`LedgerApiTest#readOnly` 在全部測試中通過。
- AC-4：PASS｜`LedgerEditSecurityTest#unexpectedExceptions`（行 207-248）。GET 與寫入都回 503，body 等於固定訊息，不含 AAA 與 123.45，資料庫不變，WARN 只有一行且含 `IllegalStateException`。實作在 `LedgerWebController.java:148-151`，log 只記類別名稱。
- AC-5：PASS｜`web/LedgerEditTest#addTransaction`（行 132-168）。seq 4、14 筆、均價 10.69756875、realized 137.345875、cash 8597.838、CCC 的 warning、holdings 沒有 CCC 都有 assert。
- AC-6：PASS｜`#updatePastTransaction`（行 172-206），含手續費仍是 0.6、其他欄位不變、改日期後的位置與 BBB 的 20.559。
- AC-7：PASS｜`#oversold`（行 210-251），涵蓋 409 與 `oversold` 內容、`allowOversell` 後的數字、改備註不擋、seq 13 移到買進之前被擋、delete seq 4 不擋。實作是 `LedgerEditor.checkOversold`（行 511-553），比較前後各 Ticker 的超賣列數。
- AC-8：PASS｜`#transactionChecks`（行 255-286）。14 種輸入都是 400 且訊息含欄位名，另外測了 seq 99 與 SPLIT 的修改。
- AC-9：PASS｜`#stockList`（行 290-329），每次寫入後都檢查 `holdingsMatchStocks`。
- AC-10：PASS｜`#settings`（行 333-383）。
- AC-11：PASS｜`#dailyAssets`（行 387-419）。
- AC-12：PASS｜`#monthlyAssets`（行 423-459）。
- AC-13：PASS｜`#typesAndPartialUpdates`（行 463-492）。
- AC-14：PASS｜`#revision`（行 496-521）。409 conflict 為 true，現價與快照寫入後 revision 仍是 1。
- AC-15：PASS｜`#versions`（行 525-572）涵蓋版本 1、2 升到 3、版本 4 回 503 且位元組不變、資料庫不存在時沒有建立資料夾與備份資料夾。`#waitsForTheWriteLock`（行 575-603）涵蓋等鎖。`PortfolioPriceLedgerTest#upgradesVersion1` 的版本號改成 3。
- AC-16：PASS｜`LedgerEditTest#logIsClean`（`@AfterEach`，行 75-88）檢查禁用字串，並檢查成功寫入的 INFO 行數等於 `server.saved`。實作 `LedgerEditor.java:180-182` 只記 table、action、seq、revision。
- AC-17：PASS｜`#readApi`（行 607-636），涵蓋有無旗標時 `workbookNewer` 與「重新匯入」警告的差別。
- AC-18：PASS｜`service/ledger/LedgerImportWebEditsTest`（`refusesWhenTheWebHasEdits`、`refusesWhenTheWebEditsDuringTheImport`、`refusesUnknownVersions`、`replacesVersion2`）與 `task/LedgerImportRunnerTest#refusesWebEditedDatabases`（結束碼 1、含 `2026-12-04 09:00:30` 與「移到別的資料夾」）。實作 `LedgerImporter.checkTarget`（行 103-112，開始前）與 `moveIntoPlace`（行 129-153，換檔前再檢查），`refuse` 在行 250-263。
- AC-19：PASS｜`LedgerImportWebEditsTest#newDatabaseIsVersion3`、`#carriesHoldingsSnapshots`。實作 `LedgerStore.create`（行 144-170）與 `LedgerImporter.java:137-143`。
- AC-20：PASS｜`web/LedgerBackupTest`：`oncePerTaipeiDay`（20261204-090030 與 20261205-000000）、`keepsThirty`（20261101 被刪，readme.txt 與不符格式的檔案保留）、`backupFailureStopsTheWrite`（503、「無法備份」、資料庫不變）、`pricesAndSnapshotsAreNotBackedUp`。實作 `LedgerBackup.java:64-92`，使用 `VACUUM INTO` 加 `.part` 再改名。
- AC-21：PASS｜`task/LedgerDailyAssetSchedulerTest`。已確認 `recordsOnce` 的 9877.849、316091.168、備註「自動記錄」、備份檔 `20261205-051000`，以及 log 沒有金額；`keepsTheManualRow`、`needsWebEdits`、`skipsStalePrices`（WARN 一行）、`skipsUnknownTotals`、`skipsClosedDays`、`leavesOtherDatabasesAlone`、`swallowsUnexpectedExceptions`、`settings` 也都存在。實作 `LedgerEditor.recordDailyAssets`（行 704-758）；不改 `web_edited_at`，只加 revision。`application.yml` 的五個參數與規格相同。
- AC-22：PASS｜`task/AfterCloseLedgerSnapshotTest`。`assertSameRows` 逐欄比對 22 欄（誤差 1e-9），並涵蓋同日取代、休市、資料庫不存在、版本 4、版本 2 升級、Excel 失敗與資料庫失敗互不影響。實作 `AfterCloseReportScheduler.java:124-149`。
- AC-23：PASS｜`PortfolioWebPageTest#onlyPostsToTheEditApi` 與其他既有測試；`http(s)://` 限制沒有放寬。網頁裡只有 `http://localhost:8080/` 的連結與 SVG 的命名空間字串。
- AC-24：PASS｜我讀了 `reports/portfolio-now.html` 行 1293-1602，逐項對照第 10 節：
  - 可編輯的表：只有 Transactions、Settings（設定與股票）、Daily Assets、Performance 有按鈕（`apiView`，行 1295-1327）。Holdings、Cash Flow、現價、總覽沒有按鈕；「有效匯率」沒有 seq，所以沒有按鈕。表單欄位只來自 `EDIT_TABLES`（行 1407-1421），沒有算出來的欄位。
  - 只送改過的欄位：`submit` 比對 `initial`（行 1574）。
  - 型別：`jsonValue`（行 1437-1448）數字欄送數字，空白送 null；percent 除以 100；`any` 用 `PLAIN_NUMBER` 決定送數字或字串，所以 `00123` 送字串。
  - 手續費預設值：`autoFee`（行 1542-1547），使用者碰過手續費欄就不再帶入。
  - 刪除確認：`removeRow` 加 `describe`，寫出日期、類型、Ticker 與 seq。第一次記帳確認：`save` 開頭（行 1476），取消就不送。
  - 回應處理：200 顯示已儲存與 warnings 後重新讀取（行 1488-1492）。409 `oversold` 確認後加 `allowOversell` 重送，其他 409、400、503、連不上只顯示訊息。409 `conflict` 重新讀取並保留表單，由 `afterConflict` 決定能否再按儲存。
  - 自動更新不蓋表單：表單在 `<dialog id="editor">`，在 `#view` 外面，`render()` 不碰它。
  - 頁首：「最後一次網頁記帳」與 `#dual` 的雙邊提醒（行 1335-1336），文字與規格一致。
  - `file:`：只有 `SERVED` 才進 `startServed`，離線檢視沒有編輯入口。
  - 動態內容都用 `h()`（`createElement` 加 `append`、`setAttribute`），沒有 `innerHTML`。
  - 寫入的 `fetch` 字串符合 10.3。
  - 這項是我讀程式碼的判斷，沒有實際跑瀏覽器。
- AC-25：PASS｜全部測試離線（`@TempDir`、固定 Clock、隨機埠或 MockMvc）。我看過既有測試的 diff，改動都在允許範圍內，沒有放寬斷言：
  - 版本號 2 改 3：`LedgerDatabaseTest`、`LedgerImporterTest`、`PortfolioPriceLedgerTest#upgradesVersion1`。後者多了一行 `assertEquals(List.of(), after.remove("holdings_snapshots"))`，是升級必然多出的空表，其餘比對沒變。
  - 不認得版本 3 改 4：`LedgerImporterTest`、`PortfolioPriceLedgerTest`、`LedgerApiTest#unknownFiles`，屬於版本號調整。
  - 建構子：`LedgerApiTest`、`LedgerWebServerTest`。
  - `method:` 規則：`PortfolioWebPageTest`，只從禁用清單拿掉 `method:`，另新增 `onlyPostsToTheEditApi`。
  - `LedgerTestDatabases` 是輔助類別，新增 `toVersion2`、`webEdited`，`toVersion1` 改成先降到版本 2。
  - `LedgerImportRunnerTest` 只新增一個測試。
  - `mvn test` 結束碼 0。
- AC-26：PASS｜`TRADING_GUIDE.md` §2.13（行 937 起，含 §2.13 的超賣、conflict、雙邊記帳、自動記錄、備份與還原、內嵌防護）、§2.12、§2.8、§2.6、§9（行 1228-1233 的五個參數，預設值與 `application.yml` 一致，環境變數 `LEDGER_BACKUP_DIR` 在行 1279）。`README.md` 第 4、5、6 節已更新，「目前只能看」的舊說法已移除。

### 測試結果

全部測試只跑一次：結束碼 0。surefire 報表加總是 649 個、失敗 0、錯誤 0、略過 2，與 DEV 回報一致。

`git status` 的改動檔案與 dev-notes 沒有出入，沒有漏列。沒有 `.~lock`、`.db`、xlsx 或 `reports/` 的新檔被加入。`reports/portfolio-now.html` 本來就是已追蹤的檔案。

### 其他發現

安全性與洩漏檢查：

- `EncodedSlashCustomizer` 沒有降低安全性。它只讓 Tomcat 對 `%2F` 不再回 400，原樣交給 filter。filter 用 `getRequestURI()`（原始、未解碼）對三個網址做完全比對，`%2f`、`;`、`..`、結尾 `/` 都不在白名單內，一律 404。Host 檢查在白名單之前，所有回應都帶防內嵌標頭。Spring 的靜態資源 handler 也到不了，因為 filter 先擋掉。
- 跨站請求擋得住：
  - Origin 必須等於 `http://` 加 Host，沒有 Origin 或 `null` 都是 403。
  - 只收 `application/json`，瀏覽器的跨站表單與 `text/plain` 都是 415。
  - 沒有 CORS，所以跨站的 JSON 請求需要預檢，預檢會失敗。
  - Host 只接受 localhost 與 127.0.0.1，擋 DNS rebinding。
  - 這些檢查都在開資料庫之前。
- 錯誤回應與 log：
  - 403、415、405、404 是固定短訊息。
  - JSON 解析錯誤不回傳解析器訊息。
  - 非預期例外是固定訊息，log 只記類別。
  - 成功寫入的 INFO 只有 table、action、seq、revision。
  - 驗證失敗不記 log。
  - 400 與 409 的訊息含使用者自己輸入的值，只回給本機瀏覽器，規格允許。
  - 503 與 WARN 的訊息含路徑與 SQLite 原因，不含金額。
- 對外連線：網頁沒有載入外部資源。CSP 是 `connect-src 'self'`，`form-action 'none'`。檔案裡只有 `http://localhost:8080/` 的連結與 SVG 命名空間字串。

[建議]（不影響驗收）：

- `LedgerEditor.edit` 在驗證之前就呼叫 `backup.backupIfNeeded()`（行 178）。當天第一個請求即使是 400 或 409，也會先建備份；備份失敗時，本來該回 400 的請求會變成 503。內容仍是「寫入前的資料庫」，不影響正確性，只是多一份提早建立的備份。
- 自動記錄用 `shares() == 0` 判斷「持有中」（`LedgerEditor.java:745`），其他地方用 `SHARE_EPSILON`（1e-8）。出現極小的浮點殘值時，可能把已清倉的股票當成持有中而略過。
- 網頁的 `<dialog>` 按 Esc 會直接關掉並丟掉輸入的內容。這是可用性問題，不是 AC。

沒有 [必修] 項目。

補充驗測（啟動主程式）依主 session 的指示這一輪沒有做。

RESULT: PASS
