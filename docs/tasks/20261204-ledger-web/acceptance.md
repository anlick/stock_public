# 驗收：美股帳本改用 SQLite 階段 2a「網頁伺服器與唯讀顯示」

## 驗收方式

- SD 讀了 `spec.md`、`dev-notes.md`、`qa-report.md`（第 1 輪 PASS，沒有必修）。
- SD 另外打開了下列實作，對照規格：`LocalOnlyFilter`、`LedgerWebController`、`LedgerDatabase`、`LedgerApi`、`LedgerStore`、`LedgerImporter`（換檔與來源檔讀取）、`PortfolioPriceCsvScheduler`（`scheduledExport`、`writeLedgerPrices`）、`reports/portfolio-now.html`（CSP、模式切換、`fetch`、`apiModel`、分頁）。也看了 `LedgerWebServerTest` 怎麼啟動伺服器、`.gitignore`、`CLAUDE.md`、`TRADING_GUIDE.md` §2.12 與 §2.13、§9 和 README 的相關段落。
- SD 沒有重跑測試，也沒有跑 git。測試結果依 QA 的紀錄：`mvn test` 結束碼 0，共 600 個，失敗 0、錯誤 0、略過 2（要讀真實活頁簿的既有測試）。`git status`、`git diff`、`git check-ignore` 的結果也依 QA 的紀錄。
- SD 用 Glob 確認了三件事：根目錄沒有 `portfolio-now.html`；`reports/` 底下只有這個網頁；worktree 裡沒有 `data/` 與任何 `*.db` 檔。

測試類別簡寫：WS = `LedgerWebServerTest`、AT = `LedgerApiTest`、PL = `PortfolioPriceLedgerTest`、DT = `LedgerDatabaseTest`、IT = `LedgerImporterTest`、RT = `LedgerImportRunnerTest`、CT = `LedgerCalculatorTest`、WP = `PortfolioWebPageTest`。

## 驗收條件

### 網頁伺服器與安全
- AC-1：✅ `application.yml` 有 `server.address` 與 `stock.ledger.db-file`，三個一次性 profile 仍是 `web-application-type: none`。測試：WS `settings`。
- AC-2：✅ `LocalOnlyFilter.allowedHost` 只接受 localhost 與 127.0.0.1，埠要是數字，IPv6 不接受；filter 排在最前面，403 是固定短訊息。WS `hostCheck` 用真的 Tomcat 與隨機埠，Host 由測試自己寫。
- AC-3：✅ filter 用原始 URI 比對白名單，只放行 `/` 和 `/api/ledger`，所以 `%2e%2e` 這類編碼路徑不會先被解碼再放行。`page()` 每次重新讀檔，檔案不存在時回 404 並寫出路徑。測試：WS `onlyThePage`。
- AC-4：✅ controller 只有 `@GetMapping`，也沒有設定 CORS。WS `readOnly` 確認請求前後資料庫的內容相同。

### 資料介面
- AC-5：✅ `LedgerApi.build` 從資料庫讀資料，交給 `LedgerCalculator.calculate` 算，即時價格取自 `prices` 表；非有限數字輸出成 null。AT `sampleLedger` 逐欄比對。
- AC-6：✅ `missingPrices` 只列持有股數 ≠ 0 而且沒有現價的股票，和計算器的「持有中」定義相同。測試：AT `missingPrices`。
- AC-7：✅ 讀取用不帶建立旗標的連線，加上 `query_only`，並在一個交易裡讀完。版本 1 當作沒有現價；其他版本與不是 SQLite 的檔都回 503，訊息只有原因和路徑。測試：AT `missingDatabase`、`version1`、`unknownFiles`。
- AC-8：✅ xlsx 的修改時間晚於匯入時記錄的時間超過 1 秒，才提醒「重新匯入」。測試：AT `workbookNewerThanImport`。
- AC-9：✅ `LedgerProblemLog` 讓同一個原因連續失敗只記一次 WARN；資料庫不存在時資料介面不記 log。測試：AT `sampleLedger`、`missingPrices`（log 找不到金額）、`unknownFiles`（WARN 只有一行）。

### 現價寫進 SQLite
- AC-10：✅ `writeLedgerPrices` 用這一輪 CSV 的同一批 Ticker，只放有效報價；`LedgerDatabase.writePrices` 在 `BEGIN IMMEDIATE` 的交易裡 upsert，不刪任何列，不碰其他資料表。測試：PL `writesValidQuotes`、`csvIsUnchanged`、`normalizesTickers`；既有的 `PortfolioPriceCsvSchedulerTest` 全部通過。
- AC-11：✅ 版本 1 在同一個交易裡補上 `prices` 表並升到 2；還不是 WAL 就先切換，切換失敗下一輪再試。版本不認得時，在切 WAL 之前就停止，不碰檔案。測試：PL `upgradesVersion1`、`leavesUnknownVersionsAlone`。
- AC-12：✅ `LedgerStore.openExisting` 把 CREATE 旗標拿掉，所以換檔的瞬間也不會產生空檔；資料庫不存在時只記一次 INFO。測試：PL `doesNotCreateTheDatabase`、DT `neverCreatesADatabase`。
- AC-13：✅ `scheduledExport` 把 CSV、資料庫、取報價快照三段分開接住例外；CSV 失敗時，資料庫那一段自己決定 Ticker 清單照常寫入。測試：PL `databaseFailureDoesNotStopTheCsv`、`csvFailureDoesNotStopTheDatabase`、`neverThrows`。
- AC-14：✅ 匯入工具與主程式的連線都經過 `LedgerStore.connect`，設 `busy_timeout` 5000；`create` 會設成 WAL。測試：DT `importCreatesWalVersion2`、`everyConnectionWaitsFiveSeconds`，AT `waitsForTheWriteLock`。

### 匯入工具
- AC-15：✅ 換檔前，`releaseOldDatabase` 用 `wal_checkpoint(TRUNCATE)` 把舊資料寫回主檔。遇到 busy、關閉連線後 `-wal` 或 `-shm` 還在、或 Windows 上改名失敗，都當作使用中，在動任何檔案之前就停止。失敗時，暫存檔連同它的 `-journal`、`-wal`、`-shm` 一起刪掉。測試：IT `replaceKeepsWhatWasOnlyInTheWal`、`failedImportLeavesNoTempFiles`，RT `refusesWhileTheDatabaseIsInUse`。
- AC-16：✅ 階段 1 留下的四組測試都補上了：IT `columnOrderDoesNotMatter`；RT `lockedSource`（只在 Windows 上跑）、`missingPriceIsNotLogged`、`refusesBadCells`；CT `averageWhenSharesCancelOut`。來源檔被鎖住時，原本的訊息沒有寫出是哪個檔，DEV 在 `readSource` 補上路徑。這符合規格 4.2「測出問題才改程式」，暫時拿掉修正時測試會失敗（依 dev-notes）。

### 網頁
- AC-17：✅ 網頁已移到 `reports/portfolio-now.html`，根目錄沒有這個檔（SD 用 Glob 確認）。`.gitignore` 是 `/reports/*` 加 `!/reports/portfolio-now.html`；測試 WP `onlyThePageIsCommittedUnderReports`。`git check-ignore`、`git status` 的結果依 QA 的紀錄。
  - `CLAUDE.md` 的 `git diff` 只有 5.1 那一項。改的人是主 session，使用者直接同意（原話「好，請你改」）後才改；DEV 依它的規則沒有改。dev-notes 的「`CLAUDE.md` 沒有改」是那時的狀態。
- AC-18：✅ SD 看過第 7 行的 CSP，和規格 5.4 的字串相同。全網頁只有一處 `fetch('/api/ledger', …)`，沒有 `method:`；`http://` 只出現在 SVG 命名空間和 `http://localhost:8080/` 連結。測試：WP 五個方法。
- AC-19：✅ 依 QA 逐行讀程式碼的紀錄。SD 另外確認了四件事：`SERVED` 依網址的協定判斷；分頁是 `API_TABS` 的 8 個；`apiModel` 只把 API 的值依日期累加，不重算帳本；網頁每 30 秒在看得到時重新拿資料。
  - DEV 另外用無頭 Chrome 和假資料開過一次，這不是測試的一部分。
  - 瀏覽器的實際行為沒有離線測試，合併後要請使用者照 spec「合併後請使用者確認」的三項實際開一次。

### 測試與文件
- AC-20：✅ 新測試用 `@TempDir`、`Clock.fixed`，以及最小的 Spring 網頁 context（只載入帳本相關類別，隨機埠），沒有啟動主程式。結束碼依 QA 的紀錄。
- AC-21：✅ 見下一節。

## 文件同步

- TRADING_GUIDE.md 同步：✅
  - §2.8 表格多了網頁原始檔。
  - §2.12 改成「訊號仍然讀 xlsx；主程式的網頁讀資料庫、現價排程寫入資料庫」，並補上重新匯入的三點。
  - 新增 §2.13，涵蓋規格第 6 節要求的每一項。
  - §9 多了 `server.address`、`stock.ledger.db-file`，並註明 `LEDGER_DB_FILE` 主程式也會用。
  - 預設值的寫法沿用 §9 原本的簡寫（`data/portfolio-ledger.db`），和 `application.yml` 一致。
- README.md：✅ 第 4 節網頁段落、第 5 節 `LEDGER_DB_FILE`、第 6 節帳本匯入，三處都更新了。
- CLAUDE.md：✅ 見 AC-17。

## 對 QA [建議] 的判斷

1. **`LedgerWebController.ledger()` 只接 `LedgerDatabaseException`**：留到 2b，2a 不改。
   - 2a 的資料只會從匯入工具進來，匯入時已經檢查過；`prices` 表也只寫有效的代號和數字。所以實際上走不到這條路，而且網頁收到 500 時會保留上一次的畫面。
   - 2b 網頁可以改資料後才可能出現這種情況，所以 2b 規格要寫進去：
     - 計算或組 JSON 時遇到非預期的例外，回 503 加固定訊息；log 只記例外類別，不記內容。
     - `LedgerApi.holdings` 用列的順序把股票清單和計算結果對起來。2b 要保證兩邊一一對應：沒有 Ticker 的列不能存進去，或改用 Ticker 對應。
2. **圖表的累計值由網頁加總**：維持現狀，不列入 2b。
   - 規格說「算出來的欄位由 Java 計算」。八個數字和各分頁的表格都直接用 API 的值。
   - 線圖只是把 API 已經算好的逐筆值依日期累加，屬於畫面呈現，不是帳本欄位。
   - 之後別的地方（例如匯出）需要同一組時間序列時，再改由 API 提供。
3. **`application-ledger-import.yml` 的註解過時**：建議 commit 前改，見下一節。
   - 規格第 1 節「不改」原意是不改設定值，已在 spec 變更紀錄補記：只改註解是可以的。
   - `LedgerImportRunnerTest#profile` 只比對值，改註解不影響測試，也不用重跑 QA。
   - 這次沒改也不擋驗收，最晚 2b 一起改。
4. **「只顯示目前持有」的條件不同**：不改。
   - 主程式模式用「≠ 0」，和 `missingPrices`、計算器的「持有中」定義一致；超賣造成的負股數也會顯示出來，比較容易發現異常。
   - 離線檢視依 Q8「照舊」，維持原本的「> 0」。
5. （QA 第 3 項）`requirement.md` 的修改：主 session 已說明，是使用者決定拆成 2a、2b 之後由主 session 改的，不是 DEV 改的；dev-notes 沒列是正常的。

## commit 前建議補的（只改註解，由 DEV 或主 session 做，不用重跑 QA）

- `src/main/resources/application-ledger-import.yml` 第 3 行，把「主程式還不使用這個資料庫。」改成和 TRADING_GUIDE §2.12 一致的說法，例如「主程式的網頁與現價排程也會讀寫這個資料庫（TRADING_GUIDE §2.13）。」只改註解，設定值不動。

## 留到後面的階段

- 2b：上面第 1 點的兩項。
- 2b：規格範圍外已經列了的事項：寫入介面的 `Origin` 檢查與只收 JSON、防止網頁被其他網站內嵌、持股快照（Q9）、每日總資產自動記錄（Q3）、備份（Q6）。
- 階段 4：`stock.portfolio-now.csv-export-enabled: false` 時，資料庫也不會寫入現價。要停用 CSV 時，必須把兩者拆開。
- 合併後請使用者確認 spec 列的三項（實際開網頁、直接點開檔案、xlsx 比匯入新時的提醒）。
- `master` 與公開 repo：這次的範圍只有 `sqlite-ledger` branch。

## 結論

21 條 AC 都有對應的實作，也都有測試或檢查紀錄。QA 判 PASS，沒有需要退回的實作問題，也沒有需求本身的問題。使用者已確認 C1、Q8、Q19，紀錄已補進 spec。

RESULT: ACCEPT
