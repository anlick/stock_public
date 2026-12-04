# 開發紀錄：美股帳本改用 SQLite 階段 2b「網頁記帳」

## 改動檔案

### 主程式
- `src/main/java/idv/anlick/stock/service/ledger/LedgerTable.java`：每個欄位加 JSON 的鍵（`Field.key`）與資料表的 API 名稱（`transactions`、`stocks`、`settings`、`dailyAssets`、`monthlyAssets`），寫入介面與 `GET` 共用。
- `src/main/java/idv/anlick/stock/service/ledger/LedgerStore.java`：資料庫版本 3（`holdings_snapshots` 表、`meta` 的 `revision`、`web_edited_at`）；版本 1、2 → 3 的升級；整個資料表重寫（seq 重新編號）；讀回 seq 與 meta；持股快照的讀寫。
- `src/main/java/idv/anlick/stock/service/ledger/LedgerDatabase.java`：各種寫入共用的 `write`（`BEGIN IMMEDIATE`、`busy_timeout` 5 秒、版本檢查與升級、rollback）；持股快照寫入（先刪同一天再寫）；`VACUUM INTO` 的單一檔案備份；資料庫不存在或版本不認得時不碰檔案。
- `src/main/java/idv/anlick/stock/service/ledger/LedgerBackup.java`（新）：每天（台北日期）第一次寫入帳本資料前備份、保留份數、只刪符合檔名格式的檔案；備份失敗丟出例外，這次不寫入。
- `src/main/java/idv/anlick/stock/service/ledger/LedgerEditor.java`（新）：寫入介面的解析與檢查（第 2、3 節）、位置（Q27）、超賣（Q25）、`revision` 比對與加 1、`web_edited_at`；每日總資產自動記錄（第 8 節）。
- `src/main/java/idv/anlick/stock/service/ledger/LedgerEditException.java`（新）：400 / 409 的訊息與額外欄位（`conflict`、`oversold`）。
- `src/main/java/idv/anlick/stock/service/ledger/LedgerApi.java`：`revision`、`feeRate`、`source.webEditedAt`、每一列的 `seq`、`monthlyAssets`；持股與股票清單一一對應的檢查；有網頁記帳旗標時 `workbookNewer` 是 false、不再提醒重新匯入。
- `src/main/java/idv/anlick/stock/service/ledger/LedgerImporter.java`：有網頁記帳旗標或版本不認得就停止（換檔前再檢查一次）；新資料庫是版本 3；舊資料庫的持股快照帶到新資料庫。
- `src/main/java/idv/anlick/stock/web/LocalOnlyFilter.java`：白名單多 `/api/ledger/edit`（原始 URI 完全比對）；寫入只收 POST、檢查 Origin 與 Content-Type（不開資料庫）；所有回應加 `X-Frame-Options: DENY` 與 `Content-Security-Policy: frame-ancestors 'none'`。
- `src/main/java/idv/anlick/stock/web/LedgerWebController.java`：`POST /api/ledger/edit`；非預期的例外回 503 固定訊息，log 只記類別（同一類別連續只記一次）。
- `src/main/java/idv/anlick/stock/web/EncodedSlashCustomizer.java`（新）：讓 Tomcat 把網址裡的 `%2F` 原樣交給 filter（由 filter 回 404，而不是 Tomcat 先回 400）。
- `src/main/java/idv/anlick/stock/task/LedgerDailyAssetScheduler.java`（新）：每日總資產自動記錄的排程（預設美東平日 16:10）。
- `src/main/java/idv/anlick/stock/task/AfterCloseReportScheduler.java`：建構子最後多一個 `LedgerDatabase`；「持股」工作表的列也寫進 `holdings_snapshots`，和 Excel 的失敗互不影響。
- `src/main/resources/application.yml`：`stock.ledger.backup-dir`、`backup-keep`、`daily-assets.enabled`、`.cron`、`.zone`。
- `reports/portfolio-now.html`：由主程式開啟時可以記帳（第 10 節，見下面「網頁」）。

### 測試
- 新增：`web/LedgerTestServer.java`（共同的測試伺服器與原始 HTTP 請求）、`web/LedgerEditSecurityTest.java`、`web/LedgerEditTest.java`、`web/LedgerBackupTest.java`、`service/ledger/LedgerImportWebEditsTest.java`、`task/LedgerDailyAssetSchedulerTest.java`、`task/AfterCloseLedgerSnapshotTest.java`。
- 修改（AC-25 允許的範圍）：
  - 版本號 2 → 3：`LedgerDatabaseTest`、`PortfolioPriceLedgerTest#upgradesVersion1`（升級後多一個空的 `holdings_snapshots` 表，比對前先拿掉並確認是空的）。
  - 「不認得的版本」從 3 改成 4（3 現在是正確版本）：`LedgerImporterTest`、`PortfolioPriceLedgerTest#leavesUnknownVersionsAlone`。
  - 建構子改變：`LedgerApiTest`（MockMvc 要多建 `LedgerEditor`）、`LedgerWebServerTest`（多註冊 `LedgerBackup`、`LedgerEditor` 與備份資料夾）。
  - `PortfolioWebPageTest`：`method:` 的規則改成 10.3（`onlyPostsToTheEditApi`）。
  - `LedgerTestDatabases`：多 `toVersion2`、`webEdited`，`toVersion1` 改成先降到版本 2。
  - `LedgerImportRunnerTest`：新增 `refusesWebEditedDatabases`（結束碼 1），既有的測試沒動。

### 文件
- `TRADING_GUIDE.md`：§2.6（持股仍讀 xlsx、網頁記的交易不影響訊號）、§2.8（持股快照也寫進資料庫）、§2.12（開頭說明、重新匯入被擋下、版本不認得、持股快照帶過去）、§2.13 改名「用網頁看帳與記帳」並改寫、§9（五個新參數與 `LEDGER_BACKUP_DIR`）。
- `README.md`：第 4 節網頁段落、第 5 節 `LEDGER_BACKUP_DIR`、第 6 節重新匯入被擋下。

## AC 對照
- AC-1：`LocalOnlyFilter`（Origin 檢查） ｜ 測試：`LedgerEditSecurityTest#origin`
- AC-2：`LocalOnlyFilter`（415）、`LedgerEditor.parse`（400） ｜ 測試：`LedgerEditSecurityTest#jsonOnly`
- AC-3：`LocalOnlyFilter`（白名單、405、404、防內嵌標頭、沒有 CORS）、`EncodedSlashCustomizer` ｜ 測試：`LedgerEditSecurityTest#urlsMethodsAndFraming`；2a 的 `LedgerWebServerTest`、`LedgerApiTest#readOnly` 照樣通過
- AC-4：`LedgerWebController`（`UNEXPECTED`、`LedgerProblemLog`） ｜ 測試：`LedgerEditSecurityTest#unexpectedExceptions`
- AC-5：`LedgerEditor`（`checkTransaction`、`position`） ｜ 測試：`LedgerEditTest#addTransaction`
- AC-6：`LedgerEditor`（合併後重新放、手續費照存） ｜ 測試：`LedgerEditTest#updatePastTransaction`
- AC-7：`LedgerEditor.checkOversold` ｜ 測試：`LedgerEditTest#oversold`
- AC-8：`LedgerEditor.checkTransaction` ｜ 測試：`LedgerEditTest#transactionChecks`
- AC-9：`LedgerEditor.checkStock`、`LedgerApi`（一一對應） ｜ 測試：`LedgerEditTest#stockList`
- AC-10：`LedgerEditor.checkSetting` ｜ 測試：`LedgerEditTest#settings`
- AC-11：`LedgerEditor`（每日總資產的位置與重複） ｜ 測試：`LedgerEditTest#dailyAssets`
- AC-12：`LedgerEditor`（每月期末總資產）、`LedgerApi`（`monthlyAssets`） ｜ 測試：`LedgerEditTest#monthlyAssets`
- AC-13：`LedgerEditor.parse`（照 JSON 的型別存、部分修改） ｜ 測試：`LedgerEditTest#typesAndPartialUpdates`
- AC-14：`LedgerEditor`（`revision`、409 conflict） ｜ 測試：`LedgerEditTest#revision`
- AC-15：`LedgerDatabase.write`、`LedgerStore.upgrade` ｜ 測試：`LedgerEditTest#versions`、`LedgerEditTest#waitsForTheWriteLock`、`PortfolioPriceLedgerTest#upgradesVersion1`
- AC-16：`LedgerEditor`（成功一行 INFO：table、action、seq、revision） ｜ 測試：`LedgerEditTest#logIsClean`（`@AfterEach`，套用在 AC-5～AC-15、AC-17 的每個測試）
- AC-17：`LedgerApi` ｜ 測試：`LedgerEditTest#readApi`
- AC-18：`LedgerImporter`（`inspect`、`refuse`，換檔前再檢查一次） ｜ 測試：`LedgerImportWebEditsTest#refusesWhenTheWebHasEdits`、`#refusesWhenTheWebEditsDuringTheImport`、`#refusesUnknownVersions`、`#replacesVersion2`；結束碼：`LedgerImportRunnerTest#refusesWebEditedDatabases`
- AC-19：`LedgerStore.create`、`LedgerImporter`（快照帶過去） ｜ 測試：`LedgerImportWebEditsTest#newDatabaseIsVersion3`、`#carriesHoldingsSnapshots`
- AC-20：`LedgerBackup` ｜ 測試：`LedgerBackupTest#oncePerTaipeiDay`、`#keepsThirty`、`#backupFailureStopsTheWrite`、`#pricesAndSnapshotsAreNotBackedUp`
- AC-21：`LedgerDailyAssetScheduler`、`LedgerEditor.recordDailyAssets` ｜ 測試：`LedgerDailyAssetSchedulerTest`（`recordsOnce`、`keepsTheManualRow`、`needsWebEdits`、`skipsStalePrices`、`skipsPricesBeforeTheOpen`、`skipsUnknownTotals`、`skipsClosedDays`、`leavesOtherDatabasesAlone`、`swallowsUnexpectedExceptions`、`settings`）
- AC-22：`AfterCloseReportScheduler.writeLedgerSnapshot`、`LedgerDatabase.writeHoldingsSnapshot` ｜ 測試：`AfterCloseLedgerSnapshotTest`（`writesTheHoldingsSheetRows`、`replacesTheSameDay`、`skipsHolidays`、`missingDatabase`、`unknownVersion`、`upgradesVersion2`、`excelFailureDoesNotStopTheDatabase`、`excelExceptionDoesNotStopTheDatabase`、`brokenDatabaseDoesNotStopExcel`、`noHoldingsNoRows`）；既有的 `AfterCloseReportSchedulerTest`、`ReportExporterTest` 不變並通過
- AC-23：`reports/portfolio-now.html` ｜ 測試：`PortfolioWebPageTest`（7 個）
- AC-24：`reports/portfolio-now.html` 第 9、10 節（沒有離線測試，QA 讀程式碼確認），對照：
  - 可以編輯的分頁：`apiView`（Transactions、Settings 兩張表、Daily Assets、Performance；Holdings、Cash Flow、現價、總覽沒有按鈕）；可以輸入的欄位只有 `EDIT_TABLES` 列的輸入欄，算出來的欄位不在表單裡；「有效匯率」沒有 seq，沒有按鈕。
  - 只送改過的欄位：`openEditor` 的 `submit`（和開表單時的文字比對）。
  - 型別：`jsonValue`（數字欄送數字、空白送 null；`percent` 除以 100；`any` 符合 `PLAIN_NUMBER` 送數字，否則送字串）；`initialText`（目標配置顯示百分比、績效起始月份顯示 yyyy-MM）。
  - 手續費預設值：`openEditor` 的 `autoFee`（新增 BUY、SELL，使用者沒動過手續費才帶入）。
  - 刪除確認：`removeRow` + `describe`。第一次網頁記帳的確認：`save` 開頭的 `FIRST_EDIT`。
  - 回應處理：`save`（200 顯示「已儲存」與 warnings 並重新讀取；409 `oversold` 確認後加 `allowOversell` 重送；409 `conflict` 重新讀取、表單保留；其他 400 / 409 / 503 / 連不上只顯示訊息、表單保留）。
  - 自動更新不蓋掉表單：表單在 `<dialog id="editor">`，在 `#view` 外面，`render()` 不碰它。
  - 頁首：`renderApiStatus` 的「最後一次網頁記帳」與 `#dual` 的雙邊記帳提醒。
  - `file:` 模式：只有 `SERVED` 時才會呼叫 `apiView`，離線檢視（`sheetView`）沒有任何按鈕。
- AC-25：全部新測試離線（`@TempDir`、固定或可調的 `Clock`、隨機埠或 MockMvc、假資料庫）；既有測試只做上面列的修改。`mvn test` 結束碼 0。
- AC-26：`TRADING_GUIDE.md` §2.6、§2.8、§2.12、§2.13、§9 與 `README.md` 第 4、5、6 節；§9 的預設值和 `application.yml` 相同（路徑照既有寫法寫成相對於專案的 `data/…`）。

## 設計取捨
- **網址與請求欄位**照規格的建議：`POST /api/ledger/edit`，`{"revision", "table", "action", "seq", "row", "allowOversell"}`。
- **seq 每次寫入都重新編成 1、2、3…**：寫入的資料表整個重寫，順序就是 seq 的順序，實作簡單、不會有空號。代價是新增、刪除、改日期後其他列的 seq 會變；網頁每次寫入後都重新讀取，表單用 `revision` 擋住舊資料（409）。超賣的 `oversold` 列出的是寫入後的 seq。
- **持股快照的欄名**（`holdings_snapshots`，主鍵 `snapshot_date` + `ticker`）：`snapshot_date`、`ticker`、`shares`、`average_cost`、`close`、`day_change`、`market_value`、`cost_basis`、`unrealized`、`return_rate`、`weight`、`atr`、`stop_line`、`stop_distance_atr`、`take_profit_line`、`take_profit_distance_atr`、`ma20`、`ma50`、`trend`、`next_earnings`、`earnings_days`、`note`。`snapshot_date`、`ticker`、`trend`、`next_earnings`、`note` 是 TEXT，其他是 REAL（財報剩餘天數也存 REAL，規格說數字一律 REAL）。
- **規格沒寫、自己決定的地方**：
  - `stock.ledger.backup-dir` 空白時用資料庫檔旁邊的 `backups` 資料夾；`backup-keep` 小於 1 時當作 1。
  - 備份前先檢查資料庫存在、版本認得，不然不會建立空的備份資料夾（資料庫不存在時「沒有建立任何檔案」）。
  - 數字欄收到字串（含空字串、只有空白）一律 400；網頁的空白一律送 `null`，不會碰到。
  - `delete` 帶 `row`、`update` 的 `row` 是空物件 → 400。
  - 寫入網址的錯誤（403、405、415，含 `OPTIONS` → 405）在 filter 就回 JSON `{"error": …}`，不開資料庫。
  - 每日總資產自動記錄的「當天 09:30 之後」含 09:30 整；WARN 的原因含日期，所以同一天重跑只記一次，隔天的問題會再記。
  - `EncodedSlashCustomizer`：Tomcat 預設遇到 `%2F` 直接回 400，AC-3 要求 404，所以讓 Tomcat 原樣交給 filter；filter 只放行完全相同的原始網址，安全性不變。
  - 網頁：數字欄允許千分位逗號與指數寫法（`1e-7`）；`any` 欄位先去掉頭尾空白再判斷是不是一般數字；帶入的手續費只四捨五入到小數 6 位去掉浮點誤差；409 `conflict` 之後，新增或那一列沒有被別人改過也沒有移動時，表單改用新的 `revision`，可以直接再按一次儲存，否則請使用者重新開啟那一列（避免 seq 改變後改到別列）；新增時空白的欄位不放進 `row`。
- **網頁的表單用 `<dialog>`**：在 `#view` 外面，30 秒的自動更新重畫表格時不會關掉或蓋掉；`showModal` 讓背景不能點，避免開著表單又去按別列。寫入後用 `pullFresh` 等正在進行的讀取完成再讀一次，確保畫面是寫入後的資料。
- **AfterCloseReportScheduler 的建構子**在最後多一個參數，只有 Spring 會建立它（既有測試只呼叫靜態的 `snapshot`），不用改既有測試。

## 測試結果
- 全部測試：`mvn -q -B test` 結束碼 0；**649 個，失敗 0、錯誤 0、略過 2**（略過的是既有的 `PortfolioPriceCsvSchedulerTest`、`PortfolioPriceUpdateSchedulerTest` 依環境條件略過的測試，和這次無關）。
- 這次新增的測試類別：`LedgerEditSecurityTest` 4、`LedgerEditTest` 13、`LedgerBackupTest` 4、`LedgerImportWebEditsTest` 6、`LedgerDailyAssetSchedulerTest` 10、`AfterCloseLedgerSnapshotTest` 10；`LedgerImportRunnerTest` 多 1 個。
- 網頁（AC-24）另外在本機用 VS Code 內附的 Electron 當 Node 執行（不連網、不在 repo 裡）：語法檢查，以及用簡單的假 DOM 跑過表單流程（新增 BUY 帶入手續費、第一次記帳的確認、修改只送改過的欄位、超賣確認後加 `allowOversell` 重送、沒改欄位不送、數字欄打字母不送、400 / 503 表單保留、409 conflict 後改用新的 revision、目標配置百分比、必要設定的名稱不能改、刪除確認與連不上的訊息、各分頁的按鈕數）。過程中找到並修好一個問題：「已儲存」通知沒有提醒時會多顯示一個「null」。
- **補充驗測（啟動主程式）沒有做**：主程式會照常發 Telegram，DEV 的規則是不跑會發真 Telegram 訊息的程式；這一項不是必須，留給 QA 依規格「補充驗測」做。8080 埠與正式資料庫都沒有動。

## 修正紀錄
- （尚無）
