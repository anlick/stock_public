# 開發紀錄：美股帳本改用 SQLite 階段 2a「網頁伺服器與唯讀顯示」

## 改動檔案

新增（主程式）：
- `src/main/java/idv/anlick/stock/service/ledger/LedgerDatabase.java`：主程式用的資料庫存取（`@Component`）。每次讀寫都開新連線、用完就關；不帶建立旗標；`read()` 認得版本 1、2；`writePrices()` 在 `BEGIN IMMEDIATE` 交易裡 upsert `prices`，遇到版本 1 在同一個交易裡建表並升到 2，寫入前不是 WAL 就切換（失敗忽略，下一輪再試）。
- `src/main/java/idv/anlick/stock/service/ledger/LedgerDatabaseException.java`：給人看的錯誤訊息，`isMissing()` 區分「資料庫不存在」。
- `src/main/java/idv/anlick/stock/service/ledger/LedgerProblemLog.java`：同一個原因連續失敗只記一次 WARN、恢復記一次 INFO、資料庫不存在只記一次 INFO。
- `src/main/java/idv/anlick/stock/service/ledger/LedgerApi.java`：`/api/ledger` 的資料模型（讀資料庫 → `LedgerCalculator.calculate` → JSON 用的 Map）、xlsx 比匯入新的判斷與提醒文字。
- `src/main/java/idv/anlick/stock/web/LedgerWebController.java`：`GET /`（每次重新讀 `${stock.report.dir}/portfolio-now.html`）與 `GET /api/ledger`（503 時回 `{"error": …}`）。
- `src/main/java/idv/anlick/stock/web/LocalOnlyFilter.java`：所有請求的 Host 檢查（403）、路徑白名單（只有 `/` 與 `/api/ledger`，其他 404）、`Cache-Control: no-store`。

修改（主程式）：
- `service/ledger/LedgerStore.java`：版本 2、`prices` 表、建立時設 WAL、每個連線 `busy_timeout` 5000、`openExisting()`（不帶 CREATE）、`read(Connection)`；開頭註解更新。
- `service/ledger/LedgerImporter.java`：換檔前把舊資料庫 checkpoint 回主檔，`-wal`／`-shm` 還在或改名失敗就視為使用中並停止；失敗時連暫存檔的 `-journal`、`-wal`、`-shm` 一起刪；來源檔讀不到時訊息寫出路徑（4.2 的測試測出來的問題，見設計取捨 9）。
- `service/ledger/LedgerCalculator.java`：把每日增減用的排序抽成 `dailyOrder()` 給 API 算「較前一日增減 (%)」共用，算法不變。
- `task/PortfolioPriceCsvScheduler.java`：建構子多一個 `LedgerDatabase`；每一輪先寫 CSV，再把同一批 Ticker 的有效報價寫進資料庫，兩邊失敗互不影響，任何例外都不傳出排程方法。
- `src/main/resources/application.yml`：`server.address: 127.0.0.1`、`stock.ledger.db-file: ${LEDGER_DB_FILE:G:/ws_2026/stock/data/portfolio-ledger.db}`。

網頁與 git：
- `portfolio-now.html` → `reports/portfolio-now.html`（移動，根目錄不再有這個檔）。原本這個檔與 `PortfolioWebPageTest` 都還沒有提交過（git 是未追蹤），所以 `git status` 只看得到新的 `reports/portfolio-now.html`，看不到刪除。
  - CSP 加 `connect-src 'self'`。
  - 由主程式開啟（`http:`／`https:`）：第 9 節的程式向 `/api/ledger` 拿資料，八個分頁、狀態列、三種警告，失敗時保留上一次的畫面。
  - 直接點開（`file:`）：最上方「開啟記帳頁」連結、標題旁「離線唯讀檢視」標示與說明；原本選 xlsx／CSV 自己算的程式不變，只是收進 `startOffline()`。
  - zip 讀取器的屬性 `method` 改名 `compression`（5.4 不能出現 `method:`）。
- `.gitignore`：`/reports/` 改成 `/reports/*` ＋ `!/reports/portfolio-now.html`。

文件：
- `TRADING_GUIDE.md`：§2.8 表格加網頁原始檔；§2.12 改成「訊號仍然讀 xlsx；主程式的網頁讀資料庫、現價排程把現價寫進資料庫」，重新匯入補三點（主程式開著也可以、使用中會停止、`-wal`／`-shm`）；新增 §2.13；§9 主表加 `server.address`、`stock.ledger.db-file`，環境變數說明註明 `LEDGER_DB_FILE` 主程式也會用。
- `README.md`：第 4 節網頁段落（新路徑、`http://localhost:8080/`、離線唯讀檢視）、第 5 節表格與範例加 `LEDGER_DB_FILE`、第 6 節「帳本匯入」改成和 §2.12 一致。
- `CLAUDE.md`：使用者直接同意後，由主 session 改了「不要提交」清單的 `reports/` 那一項（規格 5.1），只改那一處，見設計取捨 15。
- `src/main/resources/application-ledger-import.yml`：驗收後只改開頭註解（「主程式還不使用這個資料庫」→「主程式的網頁與現價排程也會讀寫這個資料庫」），設定值不變，見設計取捨 14。

測試：
- 新增 `service/ledger/LedgerTestDatabases.java`（共同測試資料：範例帳本匯入成版本 2 資料庫＋ AAA 13、BBB 20 現價；改版本、dump 全部資料表等工具）、`service/ledger/LedgerDatabaseTest.java`、`web/LedgerApiTest.java`、`web/LedgerWebServerTest.java`、`task/PortfolioPriceLedgerTest.java`。
- 修改 `task/PortfolioWebPageTest.java`（新路徑、5.4、AC-17）、`task/PortfolioPriceCsvSchedulerTest.java`（只改建構子呼叫）、`service/ledger/LedgerImporterTest.java`（`user_version` 1 → 2，加 4.1、4.2 的測試）、`task/LedgerImportRunnerTest.java`（加 4.1、4.2 的測試）、`service/ledger/LedgerCalculatorTest.java`（加均價測試）。

## AC 對照

- AC-1：`application.yml` ｜ 測試：`LedgerWebServerTest#settings`
- AC-2：`LocalOnlyFilter.allowedHost` ｜ 測試：`LedgerWebServerTest#hostCheck`（真的 Tomcat、隨機埠、自己寫 Host 標頭）
- AC-3：`LedgerWebController#page`、`LocalOnlyFilter`（路徑白名單看原始 URI） ｜ 測試：`LedgerWebServerTest#onlyThePage`
- AC-4：`LedgerWebController`（只有 `@GetMapping`）、沒有 CORS 設定 ｜ 測試：`LedgerWebServerTest#readOnly`
- AC-5：`LedgerApi.build`、`LedgerDatabase.read` ｜ 測試：`LedgerApiTest#sampleLedger`
- AC-6：`LedgerApi`（`missingPrices`、手動價格優先） ｜ 測試：`LedgerApiTest#missingPrices`
- AC-7：`LedgerDatabase.read`（`requireFile`、版本判斷、`failure`）、`LedgerWebController#ledger`（503） ｜ 測試：`LedgerApiTest#missingDatabase`、`#version1`、`#unknownFiles`
- AC-8：`LedgerApi.build`（`workbookNewer`、`warnings`） ｜ 測試：`LedgerApiTest#workbookNewerThanImport`
- AC-9：`LedgerWebController`＋`LedgerProblemLog`（log 只有原因與路徑） ｜ 測試：`LedgerApiTest#sampleLedger`、`#missingPrices`（找不到金額）、`#unknownFiles`（WARN 一行）
- AC-10：`PortfolioPriceCsvScheduler.writeLedgerPrices`、`LedgerDatabase.writePrices` ｜ 測試：`PortfolioPriceLedgerTest#writesValidQuotes`、`#csvIsUnchanged`、`#normalizesTickers`；既有 `PortfolioPriceCsvSchedulerTest` 全過
- AC-11：`LedgerDatabase.writePrices`（版本 1 升級、切 WAL、不認得的版本不碰） ｜ 測試：`PortfolioPriceLedgerTest#upgradesVersion1`、`#leavesUnknownVersionsAlone`
- AC-12：`LedgerStore.openExisting`、`LedgerProblemLog.missing` ｜ 測試：`PortfolioPriceLedgerTest#doesNotCreateTheDatabase`
- AC-13：`PortfolioPriceCsvScheduler.scheduledExport` ｜ 測試：`PortfolioPriceLedgerTest#databaseFailureDoesNotStopTheCsv`、`#csvFailureDoesNotStopTheDatabase`、`#neverThrows`
- AC-14：`LedgerStore.create`（WAL）、`LedgerStore.connect`（`busy_timeout`） ｜ 測試：`LedgerDatabaseTest#importCreatesWalVersion2`、`#everyConnectionWaitsFiveSeconds`、`LedgerApiTest#waitsForTheWriteLock`；第 1 節「不建立資料庫」另有 `LedgerDatabaseTest#neverCreatesADatabase`
- AC-15：`LedgerImporter.moveIntoPlace`、`releaseOldDatabase` ｜ 測試：`LedgerImporterTest#replaceKeepsWhatWasOnlyInTheWal`、`#failedImportLeavesNoTempFiles`、`LedgerImportRunnerTest#refusesWhileTheDatabaseIsInUse`
- AC-16：只加測試；來源檔被鎖住時改了 `LedgerImporter.readSource` ｜ 測試：`LedgerImporterTest#columnOrderDoesNotMatter`、`LedgerImportRunnerTest#lockedSource`、`#missingPriceIsNotLogged`、`#refusesBadCells`、`LedgerCalculatorTest#averageWhenSharesCancelOut`
- AC-17：`reports/portfolio-now.html`、`.gitignore` ｜ 測試：`PortfolioWebPageTest#onlyThePageIsCommittedUnderReports`；既有 `LedgerImportRunnerTest#databasesAreIgnoredByGit` 通過；`git check-ignore` 自己跑過，結果和 AC 相同。`CLAUDE.md` 的 `git diff` 只有 5.1 那一項（使用者同意後由主 session 修改，設計取捨 15）
- AC-18：`reports/portfolio-now.html` ｜ 測試：`PortfolioWebPageTest#browserBlocksAllConnections`、`#usesNoExternalResourceOrNetworkApi`、`#onlyFetchesTheLedgerApi`、`#linksOnlyToLocalhost`、`#onlyReadsFiles`
- AC-19：`reports/portfolio-now.html` 第 7～9 節（`render`、`overview`、`apiModel`、`apiView`、`renderApiStatus`、`pull`、`startServed`、`startOffline`） ｜ 沒有離線測試，給 QA 讀程式碼。補充：用 scratchpad 裡的假 JSON（虛構的 AAA、CCC）與 Python 靜態伺服器（127.0.0.1）讓無頭 Chrome 開過一次，由主程式開啟模式的八個分頁、503 以外的錯誤顯示、直接點開時的顯示都正常；這不是測試的一部分，也沒有啟動主程式
- AC-20：全部測試用 `@TempDir`、`Clock.fixed`、MockMvc 或隨機埠，資料都是共同範例帳本 ｜ `mvn test` 結束碼 0
- AC-21：`TRADING_GUIDE.md`、`README.md` ｜ §9 的預設值和 `application.yml` 一致（人工核對）

## 設計取捨

1. **JSON 欄位名稱**（2.3 說 DEV 可以改名）：
   - 最上層：`generatedAt`、`source`{`importedAt`、`sourceFile`、`sourceModified`、`workbookModified`、`workbookNewer`}、`settings`[{`label`、`value`}]、`effectiveRate`、`stocks`、`transactions`、`holdings`、`dashboard`、`cashFlow`、`performance`、`dailyAssets`、`prices`、`missingPrices`、`warnings`。
   - `stocks`：`ticker`、`exchange`、`name`、`strategy`、`targetAllocation`、`manualPrice`、`note`、`livePrice`、`livePriceUpdatedAt`、`effectivePrice`。
   - `transactions`：`date`、`account`、`type`、`ticker`、`exchange`、`shares`、`price`、`amount`、`fee`、`tax`、`fxRate`、`note`、`orderId`、`sharesChange`、`sharesBefore`、`averageBefore`、`averageAfter`、`realized`、`cashFlow`、`sharesAfter`、`check`。
   - `holdings`：`ticker`、`exchange`、`name`、`strategy`、`shares`、`averageCost`、`price`、`costBasis`、`marketValue`、`unrealized`、`netUnrealized`、`unrealizedReturn`、`realized`、`dividends`、`totalProfit`、`allocation`、`targetAllocation`、`allocationGap`、`marketValueTwd`、`note`。
   - `dashboard`：`marketValue`、`cash`、`totalUsd`、`netDeposits`、`totalProfit`、`totalReturn`、`unrealized`、`realized`、`dividends`、`totalTwd`、`effectiveRate`。
   - `cashFlow`：`month`、`deposits`、`withdrawals`、`buys`、`sells`、`dividends`、`costs`、`net`、`cumulative`。
   - `performance`：`month`、`endingAssets`、`deposits`、`withdrawals`、`netDeposits`、`profit`、`monthlyReturn`、`cumulativeNetDeposits`。
   - `dailyAssets`：`date`、`totalUsd`、`totalTwd`、`note`、`change`、`changePercent`。
   - `prices`：`ticker`、`price`、`updatedAt`。
2. **讀取的連線用 READWRITE ＋ `PRAGMA query_only = 1`，不用 READONLY**：WAL 資料庫在唯讀連線關閉時刪不掉 `-wal`、`-shm`，會一直留在資料夾裡（也會讓重新匯入誤判成使用中）。`query_only` 保證這個連線寫不了任何東西；兩種都沒有 CREATE 旗標。讀取在一個交易裡做，確保讀到的是同一個時間點的資料。
3. **路徑白名單放在 filter**，看的是原始 URI（`getRequestURI()`），`%2e%2e`、`..%2f` 這類路徑不會被 Spring 解碼後再比對；除了 `/` 與 `/api/ledger` 一律 404，Spring Boot 預設的靜態資源與 `/error` 都碰不到。403 的內容固定是 `Forbidden: only localhost is accepted`。`[::1]` 依 AC-2 回 403。
4. **API 的 JSON 由 controller 自己的 `ObjectMapper` 寫成位元組**：不受 Spring 全域 Jackson 設定影響；非有限數字在組 Map 時就換成 null。
5. **資料庫不存在**：資料介面不記 log（2.4）；現價寫入記一次 INFO `skipped`，資料庫出現後恢復寫入時記一次 INFO `resumed`。
6. **`scheduledExport()` 取報價快照時出錯也接住**（只記 WARN），符合「任何例外都不能傳出排程方法」。CSV 路徑讀不到舊價格時，資料庫那一段用空的舊價格重新決定 Ticker 清單，所以 CSV 失敗時資料庫照寫。
7. **xlsx 比匯入新的提醒時間用台北時間**（`yyyy-MM-dd HH:mm:ss`），和核對報表的時間一致；JSON 裡的時間仍是 UTC，網頁狀態列換成瀏覽器的本機時間。
8. **使用中的判斷**：checkpoint（`wal_checkpoint(TRUNCATE)`）回報 busy、SQLite 回 BUSY／LOCKED、關閉連線後 `-wal` 或 `-shm` 還在、或 Windows 上改名失敗（`FileSystemException` 本身，不含找不到檔案等子類別），都當作使用中。舊檔不是 SQLite 檔時照原本流程備份。
9. **來源檔被鎖住**（AC-16）：原本的訊息是 Windows 的「程序無法存取檔案…」，沒有路徑。依 4.2「測出問題才改程式」，在 `LedgerImporter.readSource` 補上路徑與「關閉後再試」；暫時拿掉修正時 `LedgerImportRunnerTest#lockedSource` 會失敗。
10. **網頁的圖表資料**：總覽的八個數字與表格都直接用 API 的值。線圖與柱狀圖需要的時間序列，網頁只把 API 的值依日期累加：累計淨投入＝DEPOSIT／WITHDRAW 的 `cashFlow` 依日期累加；累計已實現損益＝SELL 的 `realized` 依日期累加；每月資金流＝`cashFlow` 的入金−出金、買入、賣出（月份 ≤ 這個月）。這和離線檢視原本的做法相同，不是重算帳本公式；不用第 2 節的公式計算器。
11. **請求失敗的訊息**：503 顯示 `error`；連不上而且有上一次的畫面時是「連不上主程式，畫面是 <時間> 的資料」，還沒拿到過資料時是「連不上主程式，請確認主程式開著」；其他 HTTP 錯誤是「主程式回應錯誤（HTTP n）」；資料畫不出來時是「畫面顯示失敗：…」並退回上一次的資料。都保留上一次成功的畫面。
12. **表格格式**：金額欄兩位小數；股數、價格、匯率最多六位小數；比例欄是百分比兩位小數；現價分頁的更新時間顯示本機時間。狀態列的「現價更新」是 `prices` 裡最新的一筆。Holdings 的「只顯示目前持有的股票」在這個模式是持有股數 ≠ 0（離線檢視照舊是 > 0）。
13. **Settings 分頁**：一般設定表最後加一列「有效匯率」，下面是股票清單（Google Ticker 不在資料庫，不顯示）。
14. **`application-ledger-import.yml`** 的註解「主程式還不使用這個資料庫」已經過時。實作時依規格第 1 節「不改」先留著；驗收時 SD 在 spec 變更紀錄寫明「不改」指的是設定值，所以驗收後把註解改成「主程式的網頁與現價排程也會讀寫這個資料庫（TRADING_GUIDE §2.13）」，設定值不動。
15. **`CLAUDE.md`**：規格 5.1 要在「不要提交」清單的 `reports/` 加例外。DEV 的規則是 agent 的訊息不能授權修改 `CLAUDE.md`，所以 DEV 沒有改，交給主 session 問使用者；使用者直接同意後，由主 session 改了那一項（`reports/` → `reports/`（`reports/portfolio-now.html` 除外）），只改那一處。

## 測試結果

`mvn -q -B test` 結束碼 0：600 個測試，失敗 0、錯誤 0、略過 2。
略過的兩個是既有的 `PortfolioPriceCsvSchedulerTest#readsTickersFromTheRealPortfolioWorkbook` 與 `PortfolioPriceUpdateSchedulerTest` 裡同類的測試，它們要讀真的 `portfolio-now.xlsx`，worktree 裡沒有這個檔（`assumeTrue`）。

這次新增 34 個：`LedgerDatabaseTest` 3、`LedgerApiTest` 7、`LedgerWebServerTest` 4、`PortfolioPriceLedgerTest` 9、`LedgerImporterTest` +3、`LedgerImportRunnerTest` +4、`LedgerCalculatorTest` +1、`PortfolioWebPageTest` +3。

## 修正紀錄
- 驗收後（ACCEPT）文件修正：`application-ledger-import.yml` 的開頭註解改成主程式也會讀寫資料庫（設定值不變）；本文件的 `CLAUDE.md` 敘述改成使用者同意後由主 session 修改（改動檔案、AC-17、設計取捨 14、15）。
