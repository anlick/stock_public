# QA 報告：階段 2a 網頁伺服器與唯讀顯示

## 第 1 輪（PASS）

### AC 檢查

行號都是 worktree `G:\ws_2026\stock\.claude\worktrees\sqlite-ledger` 裡的。我讀過下列各測試的 assert 本身。

- AC-1：PASS｜`LedgerWebServerTest.java:199-207`（settings）。它 assert `server.address` 是 `127.0.0.1`、`stock.ledger.db-file` 與規格字串完全相同，並對三個一次性 profile assert `web-application-type` 是 `none`。實作在 `application.yml:8-9, 52-54`。
- AC-2：PASS｜`LedgerWebServerTest.java:213-232`（hostCheck）。`/` 與 `/api/ledger` 都測：四個合法 Host 回 200 且內容有 `TEST-PAGE` 或 `AAA`；五個非法 Host（含 `[::1]:8080`）回 403，內容不含 `TEST-PAGE`、`美股帳本`、`AAA`、`9877`。測試用真的 Tomcat 與隨機埠，Host 是自己寫的。實作 `LocalOnlyFilter.java:42-62`，順序是 HIGHEST_PRECEDENCE，Host 檢查在路徑檢查前，403 內容是固定短訊息。
- AC-3：PASS｜`LedgerWebServerTest.java:238-266`（onlyThePage）。它 assert Content-Type `text/html;charset=UTF-8`、`no-store`、位元組相同，改檔後再 GET 拿到新內容，HEAD 回 200。`/portfolio-now.html`、`/daily-briefing.xlsx`、`/secret.txt`、`/reports/secret.txt`、`/%2e%2e/secret.txt`、`/..%2fsecret.txt` 等都是 404 或 400，且不含 `SECRET-CONTENT`。檔案刪除後回 404 且訊息含路徑。實作是 `LocalOnlyFilter.java:46` 的白名單，比對原始 URI，加上 `LedgerWebController.java:56-65`。
- AC-4：PASS｜`LedgerWebServerTest.java:272-290`（readOnly）。`/` 與 `/api/ledger` 的 POST、PUT、PATCH、DELETE 都 assert 405；請求前後 `LedgerTestDatabases.dump` 相同；帶 `Origin: https://evil.example` 的 GET 沒有 `Access-Control-Allow-Origin`。controller 只有 `@GetMapping`，也沒有 CORS 設定。
- AC-5：PASS｜`LedgerApiTest.java:141-293`（sampleLedger）。
  - 逐格 assert 13 筆交易的 7 個計算欄：第 9 列已實現損益 138.56、現金流 779.2、交易前均價 10.677333333；第 12 列 WITHDRAW 的交易前股數是 null；`orderId` `00123` 是字串。
  - holdings 的 14 個欄位逐項 assert，dashboard 的 11 個值 assert（含 9877.849、316091.168），`effectiveRate` 是 32。
  - cashFlow 與 performance 各 24 個月，前三個月的數字、2026-03 的 null 與 0、2026-01 期末總資產 10200 都有 assert。
  - dailyAssets 的 null、50、50 與 null、0.005、0.005235602 都有 assert；備註 −500 是數字（`LedgerApiTest.java:256`），「加碼」是字串。
  - stocks、prices、missingPrices、warnings 都有 assert；`ok()`（`LedgerApiTest.java:93`）檢查沒有 `NaN`、`Infinity`。實作是 `LedgerApi.java:74-119`。
- AC-6：PASS｜`LedgerApiTest.java:305-337`（missingPrices）。刪掉 AAA 的 prices 列後，`missingPrices` 是 `["AAA"]`，AAA 的 price、marketValue、unrealized、totalProfit 是 null，成本基礎 960.96，dashboard 的 marketValue 與 totalUsd 是 null，cash 是 8707.849。刪掉 BBB 的列：現價仍是 21，`missingPrices` 是空陣列。連手動價格也清掉：effectivePrice 與 price 是 null，`missingPrices` 仍是空陣列。實作是 `LedgerApi.java:114-116`，只列持有股數不為 0 的。
- AC-7：PASS｜`LedgerApiTest.java:343-396`。
  - 資料庫不存在回 503，訊息含絕對路徑與「請先執行 ledger-import.bat」，資料夾沒有被建立。
  - 版本 1 回 200，`prices` 空、`missingPrices` 是 `["AAA"]`，之後 `user_version` 仍是 1、沒有 `prices` 表、journal_mode 仍是 delete，dump 與請求前相同。
  - 版本 3 回 503，訊息含「版本是 3」，位元組相同。隨機位元組檔回 503 含「不是 SQLite」，位元組相同，旁邊沒有多出檔案。
  - 實作是 `LedgerDatabase.java:63-82, 115-148`，連線用 `query_only`。
- AC-8：PASS｜`LedgerApiTest.java:407-431`。T + 1 小時時 `workbookNewer` 是 true，`workbookModified` 值正確，`warnings` 一則含「重新匯入」與 `LEDGER_IMPORT_REPLACE=true`。修改時間等於 T 時是 false，`warnings` 為空。xlsx 刪除後是 false，`workbookModified` 是 null。實作是 `LedgerApi.java:93-99`，門檻是 +1 秒。
- AC-9：PASS｜`LedgerApiTest.java:295-299`（assertNoAmounts）在 `sampleLedger` 與 `missingPrices` 都被呼叫，確認 log 沒有 138.56、8707.849、10.677、9877.849。`unknownFiles`（`LedgerApiTest.java:383, 398-401`）連續兩次版本 3 請求，`Ledger API failed` 的 WARN 只有 1 行。
- AC-10：PASS｜`PortfolioPriceLedgerTest.java:119-144`（writesValidQuotes）。
  - 第一輪：AAA 是 123.4567 @T1，BBB 保留 20 @`OLD_TIME`，CCC 是 7 @T1，共 3 列。
  - 第二輪：AAA 更新為 124 @T2，AAA 只有一列。交易、股票清單等輸入表前後相同（`LedgerTestDatabases.inputs`）。log 不含 123.4567。
  - `csvIsUnchanged`（`PortfolioPriceLedgerTest.java:148-155`）斷言有無資料庫的 CSV 完全相同。
  - `normalizesTickers`（`PortfolioPriceLedgerTest.java:159-163`）斷言 ` aaa` 在資料庫裡是 `AAA`。
  - 既有 `PortfolioPriceCsvSchedulerTest` 全部通過。實作是 `PortfolioPriceCsvScheduler.java` 的 `writeLedgerPrices`，`LedgerDatabase.java:89-113, 169-185`。
- AC-11：PASS｜`PortfolioPriceLedgerTest.java:169-184`（upgradesVersion1）：`user_version` 是 2，journal_mode 是 wal，prices 只有 AAA、CCC，其他表的 dump 與升級前相同。`PortfolioPriceLedgerTest.java:188-202`（leavesUnknownVersionsAlone）：版本 3 跑兩輪，位元組不變，WARN 只有 1 行且含路徑，CSV 照常寫出。
- AC-12：PASS｜`PortfolioPriceLedgerTest.java:207-222`。跑兩輪後資料夾不存在，CSV 照常寫出，INFO `skipped` 只有 1 行、WARN 為 0。之後在該位置放入資料庫再跑一輪，AAA 寫入成功。
- AC-13：PASS｜`PortfolioPriceLedgerTest.java:228-246`：隨機位元組檔不丟例外，CSV 照常寫出，跑兩輪 WARN 只有 1 行，位元組不變；換成正常資料庫後 AAA 寫入，INFO `resumed` 1 行，WARN 仍是 1 行。`PortfolioPriceLedgerTest.java:250-258`：CSV 路徑是資料夾時，資料庫的 AAA 與 CCC 仍寫入。`PortfolioPriceLedgerTest.java:262-273`（neverThrows）：報價快照丟例外時也不傳出。
- AC-14：PASS｜
  - `LedgerDatabaseTest.java:38-52`：匯入後 journal_mode 是 wal，版本 2，`prices` 是空的，資料夾只有主檔。
  - `LedgerDatabaseTest.java:56-76`：匯入、openExisting、`read()`、`writePrices()` 的連線 `busy_timeout` 都是 5000。
  - `LedgerApiTest.java:437-468`：另一連線持寫入鎖 1 秒時，GET 回 200 且讀到 commit 前的 2 筆；同時開始的 `writePrices` 在 5 秒內完成，4 列都在。
  - `LedgerDatabaseTest.java:80-102`：不帶建立旗標，檔案與資料夾都不會產生。
- AC-15：PASS｜
  - `LedgerImporterTest.replaceKeepsWhatWasOnlyInTheWal`（diff 區塊起 `LedgerImporterTest.java:445`）：用開著的連線加 `wal_autocheckpoint=0` 複製出三個檔，模擬當機後的狀態。換檔後資料夾只剩 `portfolio-ledger.db` 與 `.bak-20261203-091530`。新庫的 prices 是 0 列，備份檔單獨複製到別處後讀得到 `ZZZ`。
  - `LedgerImportRunnerTest.refusesWhileTheDatabaseIsInUse`（`LedgerImportRunnerTest.java:339` 之後）：結束碼 1，log 含「資料庫正在使用中」與「稍後再試，或先關閉主程式」，dump 與原本相同，沒有 `.bak-` 與 `importing` 檔。
  - `LedgerImporterTest.failedImportLeavesNoTempFiles`：資料有問題與「暫存檔留有 -wal、-shm」兩種情況，資料夾都只剩 `portfolio-ledger.db`，舊庫位元組不變。
  - 實作是 `LedgerImporter.java` 的 `releaseOldDatabase`、`moveIntoPlace`、失敗清理迴圈。
- AC-16：PASS｜
  - 欄位順序：`LedgerImporterTest.columnOrderDoesNotMatter`。它對 Transactions、股票清單、Holdings 各對調多組欄位，assert `isClean`、計算結果比對格數 104、每個 tally 的不一致與無法比對都是 0，並讀回 Ticker 與日期。
  - 來源檔被鎖：`LedgerImportRunnerTest.lockedSource`（`@EnabledOnOs(WINDOWS)`）。結束碼 1，log 含來源檔路徑，資料夾只剩 xlsx。
  - 沒有現價：`LedgerImportRunnerTest.missingPriceIsNotLogged`。結束碼 2，整段 log 不含 `AAA`。
  - 中止：`LedgerImportRunnerTest.refusesBadCells`。數字 Ticker 的訊息含 `Transactions!D7`，類型 TRUE 含 `Transactions!C7`，缺設定時含「缺設定項目「手續費率」」。
  - 均價：`LedgerCalculatorTest.averageWhenSharesCancelOut`。最後一筆的 `averageAfter` 與 `sharesAfter` 都是 0.0。
- AC-17：PASS｜
  - `reports/portfolio-now.html` 存在，根目錄沒有 `portfolio-now.html`。
  - `PortfolioWebPageTest.java:73-81` assert 有 `/reports/*` 與 `!/reports/portfolio-now.html`、沒有 `/reports/`。
  - 我自己跑 `git check-ignore`：`reports/portfolio-now.html` 不被排除（rc=1，`-v` 顯示是 `!` 規則命中）。`reports/daily-briefing.xlsx`、`reports/ledger-check-20261203-091530.xlsx`、`reports/backtest-cache/x.json`、`data/portfolio-ledger.db-wal` 都被排除。
  - `git status -uall` 顯示 `reports/` 底下只有 `reports/portfolio-now.html`，沒有 lock 檔、`.db`、xlsx 或 symbols 進入未追蹤清單。
  - `git diff CLAUDE.md` 只有「不要提交」那一行加上「（`reports/portfolio-now.html` 除外）」。這符合規格 5.1，由主 session 在使用者同意後改的。
- AC-18：PASS｜`PortfolioWebPageTest.java` 的 `browserBlocksAllConnections`（CSP 字串完全相同）、`usesNoExternalResourceOrNetworkApi`（`<link`、`<script src`、`@import`、`XMLHttpRequest`、`WebSocket`、`EventSource`、`sendBeacon`、`method:` 都不出現）、`onlyFetchesTheLedgerApi`（每個 `fetch(` 後面都是 `'/api/`，且至少 1 處）、`linksOnlyToLocalhost`、`onlyReadsFiles`。我另外 grep 網頁，沒有 `window.open`、`location.href`、`<img`、`<iframe`、`postMessage`。`http://` 只出現在 SVG 命名空間（行 748）與 `http://localhost:8080/` 連結（行 106）。全網頁只有一處 `fetch('/api/ledger', {cache, headers})`（行 1310），沒有 method，所以是 GET。網頁沒有對外連線。
- AC-19：PASS｜我讀 `reports/portfolio-now.html:930-1343`。
  - **由主程式開啟的模式**
    - `SERVED` 在 http 或 https 時為真（行 140）。此時 `startOffline` 不會被呼叫，所以「開啟記帳頁」、「離線唯讀檢視」徽章和選檔區（`#offline`、`#mode`、`#start`）預設 `hidden` 而維持隱藏，`repick` 也被隱藏（行 1032）。
    - `startServed`（行 1337-1341）載入時 `pull()`，每 30 秒在 `!document.hidden` 時 `pull()`，`visibilitychange` 切回時也 `pull()`。
    - `overview()`、`apiView()` 在 SERVED 時只用 `state.api`，不呼叫 `state.wb`、`recalc`、`selfCheck` 等公式計算器。
  - **分頁與顯示**
    - 分頁是 `API_TABS` 8 個（行 1191）。
    - 總覽的八個數字加總資產與約當台幣取自 `apiTotals`（行 1196-1200）。圖表有 30 天、90 天、全部的篩選、累計已實現線圖、持倉市值與各檔總損益長條圖、每月資金流柱狀圖、「看數字」表。
    - 各分頁的表頭沿用活頁簿名稱（行 1225-1246）。Holdings 保留「只顯示目前持有的股票」。Settings 含設定、有效匯率、股票清單，現價分頁有 Ticker、價格、更新時間。
  - **null、百分比、警告**
    - `cellText` 把 null、undefined、空字串顯示為「—」（行 1249-1250），`usd()` 與 `pct()` 對非數字也回「—」。比例欄用 `pct`，負數有 `down` 樣式。
    - 狀態列（行 1288-1300）有匯入時間、來源檔存檔時間、現價最新更新時間。
    - 三種警告齊全：`missingPrices` 警告文字符合規格，Holdings 的現價格顯示「沒有現價」（行 1275）；`warnings` 逐則顯示；請求失敗有訊息。
  - **請求失敗**
    - 連不上時顯示「連不上主程式，畫面是 <時間> 的資料」，503 顯示 `error`，其他 HTTP 錯誤顯示「主程式回應錯誤」。失敗時只設 `apiError`，不動 `state.api`，所以保留上一次畫面；渲染出錯也會還原。
  - **直接點開檔案**：行 105-110 與 117-119 有「開啟記帳頁」連結、說明文字、「離線唯讀檢視」徽章與「數字是網頁自己從選的檔案算的」的說明。離線檢視的程式碼收進 `startOffline()`。
  - **DEV 請 QA 判斷的圖表加總（`apiModel`，行 1203-1222）：我判斷符合 AC-19。**
    - 網頁只把 API 已算好的逐筆值（DEPOSIT 與 WITHDRAW 的 `cashFlow`、SELL 的 `realized`、每月 `cashFlow` 的入金、出金、買入、賣出）依日期累加成線圖點，沒有用公式計算器，也沒有重算持股、均價、損益，這些數字都來自 API。
    - 八個數字與全部表格用的都是 API 的值。累計淨投入等總覽數字取自 `dashboard.netDeposits`，不是圖表加總。
    - 這是 [建議] 項目，不是 [必修]。
  - 瀏覽器實際行為沒有離線測試，只靠讀程式碼確認；合併後使用者要實際開一次（規格已列）。
- AC-20：PASS｜新測試用 `@TempDir`、`Clock.fixed`、隨機埠的 Tomcat 或 MockMvc、程式產生的假資料庫。沒有真 API、Telegram 或主程式啟動。我跑了一次全部測試，結束碼 0。
- AC-21：PASS｜`git diff` 與 grep 的結果如下。
  - `TRADING_GUIDE.md`：§2.8 表格有網頁原始檔那一列；§2.12 已改成新說法，並補上「主程式開著也可以重新匯入」、「資料庫正在使用中時會停止」、`-wal` 與 `-shm` 的說明；新增 §2.13；§9 主表有 `server.address`（127.0.0.1，不要改）與 `stock.ledger.db-file`，並註明 `LEDGER_DB_FILE` 主程式也用。
  - `README.md`：第 4 節網頁段落、第 5 節 `LEDGER_DB_FILE` 表格列與範例、第 6 節帳本匯入都已更新。
  - 預設值與 `application.yml:52-54` 一致（TRADING_GUIDE 寫 `data/portfolio-ledger.db`，yml 是環境變數預設的絕對路徑，沿用其他路徑的寫法）。

### 測試結果

- `mvn -q -B test` 結束碼 0（只跑這一次）。`target/surefire-reports` 加總：600 個測試，失敗 0、錯誤 0、略過 2。
- 略過的是 DEV 說明的兩個要讀真 `portfolio-now.xlsx` 的既有測試（`assumeTrue`）。
- log 裡 `Backtest: FINNHUB_API_KEY is not set` 的 WARN 是既有測試的正常輸出。

### 其他發現

洩漏檢查：
- 403 的內容是固定短訊息，不含網頁或帳本資料（AC-2 測試確認）。
- 503 的 `error` 與 WARN log 只有原因與資料庫路徑，不含金額或 Ticker。版本不符、不是 SQLite、逾時三種都是固定文字加路徑。`read()` 裡的 `RuntimeException` 只寫類別名稱（`LedgerDatabase.java:77-81`）。
- 現價排程的 log 只有路徑與原因，`PortfolioPriceLedgerTest` 確認不含 123.4567。
- 404 與 500 的訊息只含網頁檔路徑。

沒有必修項目。

- [必修] 無。
- [建議] `LedgerWebController.ledger()` 只接 `LedgerDatabaseException`。`LedgerApi.build` 若因資料問題丟出其他 `RuntimeException`（例如 `LedgerApi.java:141` 的 `data.stocks().get(i)` 與 `stocks` 清單不一致），會變成 Spring 預設的 500。網頁端會顯示「主程式回應錯誤（HTTP 500）」並保留舊畫面，所以不會壞，但沒有 log、也沒有給人看的訊息。可考慮改成 503 加固定訊息，只寫例外類別。
- [建議] 圖表的累計淨投入、累計已實現、每月資金流是網頁依日期加總 API 值。階段 2b 之後可以考慮讓 API 直接給時間序列，網頁就完全不加總。
- [建議] `dev-notes.md` 的改動檔案沒有列 `docs/tasks/20261203-sqlite-ledger/requirement.md`（`git status` 顯示已修改）。規格的「背景」說那是「把階段 2 拆成 2a、2b 的版本」，應該是主 session 先改的，請 SD 驗收時確認。
- [建議] `application-ledger-import.yml` 內「主程式還不使用這個資料庫」的註解已過時。規格第 1 節規定這個檔不改，所以 DEV 沒動，dev-notes 取捨 14 已提醒，請 SD 之後決定。
- [建議] 離線檢視的「只顯示目前持有」是 `shares > 0`，主程式模式是 `≠ 0`（dev-notes 取捨 12）。兩者對 AC 沒有影響，只是不一致。

RESULT: PASS
