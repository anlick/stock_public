# 美股帳本改用 SQLite：階段 2a「網頁伺服器與唯讀顯示」

需求來源：`docs/tasks/20261203-sqlite-ledger/requirement.md`（以下簡稱「需求文件」，以工作目錄裡把階段 2 拆成 2a、2b 的版本為準）。本規格只做其中的**階段 2a**。
階段 1 的規格與驗收：`docs/tasks/20261203-ledger-import/spec.md`、`acceptance.md`（以下簡稱「階段 1 spec」）。

> repo 是公開的：規格、測試、dev-notes、qa-report 都不能出現個人持股、交易、價位或資產數字。本規格的 AAA、BBB、CCC 與所有數字都是虛構的。

## 背景與目的

- 階段 1 已經能把 `portfolio-now.xlsx` 的輸入資料匯入 `data/portfolio-ledger.db`，並由 `LedgerCalculator` 算出和 xlsx 一致的結果（commit `28328c2`）。主程式還沒有用到資料庫。
- 現在的 `portfolio-now.html` 是直接點開的單一檔案，自己讀 xlsx 與 CSV、自己重算公式。
- 階段 2a 讓主程式提供網頁與**唯讀**的資料介面：網頁改向主程式拿資料，數字由 Java 算；現價排程把現價寫進 SQLite。新增、修改、刪除是 2b。
- 2a 期間使用者**仍然用 Calc 記帳**，資料庫的交易等內容只在重新匯入時更新（見 Q19）。

## 工作位置（DEV、QA 必讀）

- 專案根目錄是 `G:\ws_2026\stock\.claude\worktrees\sqlite-ledger`，branch `sqlite-ledger`。`G:\ws_2026\stock` 底下 worktree 以外的資料夾是 `master` 與使用者的個人資料，**不要讀、不要列出**。這個階段不需要真實帳本，沒有例外。
- `CLAUDE.md` 的測試指令要把 `cd /g/ws_2026/stock` 換成下面這一段，開工前先確認 branch：

  ```bash
  cd /g/ws_2026/stock/.claude/worktrees/sqlite-ledger && git branch --show-current   # 要印出 sqlite-ledger
  ```
- **不要在 worktree 啟動主程式**：`application.yml` 的路徑都指向 `G:/ws_2026/stock/` 的正式檔案，會讀寫正式檔案、重複發 Telegram、搶 8080 埠。所有驗收都用離線測試完成：MockMvc 或隨機埠、`@TempDir`、`Clock.fixed`、程式產生的假資料庫。
- 不要 commit、push、切換 branch，也不要用 `git stash`（stash 和主資料夾共用）。
- `portfolio-now.html`、`PortfolioWebPageTest.java`、`README.md` 的網頁段落是使用者帶過來、還沒 commit 的成果，這個階段依第 6 節修改。

## 需求

### 1. 主程式的資料庫存取

- 路徑：`application.yml` 新增 `stock.ledger.db-file: ${LEDGER_DB_FILE:G:/ws_2026/stock/data/portfolio-ledger.db}`（和其他路徑的寫法一致）。`application-ledger-import.yml` 不改，仍是相對路徑。
- 依賴不變：只有 `sqlite-jdbc`，**不加** `spring-boot-starter-jdbc` 或 JPA，context 裡沒有 `DataSource`。
- **不建立資料庫**：主程式開資料庫一律不帶建立旗標（例如 sqlite-jdbc 的 open mode 只有 READWRITE / READONLY，沒有 CREATE）。檔案不存在時不會產生空的資料庫，也不會建立 `data/` 資料夾。只用 `Files.exists` 先檢查不夠：重新匯入換檔的瞬間檔案會短暫不存在。
- **用完就關**：每次讀或寫都開新連線、用完就關，不保持長連線（重新匯入時要能把舊檔改名，見 4.1）。主程式啟動時不開資料庫。
- **WAL 與逾時等待**：每個連線（主程式與匯入工具）都設 `busy_timeout` 5000 毫秒。資料庫用 WAL：匯入時建立的資料庫就是 WAL；主程式第一次**寫入**時，如果還不是 WAL 就切換（切換失敗下一輪再試，不影響寫入現價）。
- **版本**：`PRAGMA user_version` 升到 **2**，新增 `prices` 資料表（第 3 節）。
  - 匯入工具直接建立版本 2，`prices` 是空的。
  - 資料介面（讀）認得版本 1 與 2。版本 1 沒有 `prices` 表，當作沒有任何現價。
  - 現價排程（寫）遇到版本 1：在同一個交易裡建立 `prices` 表並把版本改成 2，其他資料表不動。
  - 其他版本、或不是 SQLite 檔：讀和寫都不碰檔案，見 2.3、3。
- `LedgerStore` 開頭「WAL 與逾時等待到階段 2 才設定」的註解跟著更新。

### 2. 網頁伺服器

#### 2.1 只綁本機、只開放兩個網址

- `application.yml` 加 `server.address: 127.0.0.1`。埠維持預設 8080（README 既有的 `-Dserver.port=8001` 說明照舊）。
- 只有兩個網址，都只接受 GET（HEAD 可以）；POST、PUT、PATCH、DELETE 回 405：

| 網址 | 內容 |
|---|---|
| `GET /` | `${stock.report.dir}/portfolio-now.html` 的原始位元組，`Content-Type: text/html;charset=UTF-8`。每次請求重新讀檔，改了網頁重新整理就生效，不用重啟。檔案不存在時回 404，訊息寫出找的路徑 |
| `GET /api/ledger` | 帳本資料（2.2），`application/json` |

- **不能把 `reports/` 開放出去**：`/portfolio-now.html`、`/daily-briefing.xlsx`、`/reports/...`、含 `..` 或編碼過的 `%2e%2e` 的路徑，都不能拿到 `reports/` 或專案裡的任何其他檔案（404 或 400）。
- 兩個網址的回應都帶 `Cache-Control: no-store`。不設定任何 CORS，回應裡不會有 `Access-Control-Allow-Origin`。

#### 2.2 Host 檢查（所有請求）

- `Host` 標頭的主機名稱（去掉埠、不分大小寫）只接受 `localhost` 與 `127.0.0.1`，埠不限。其他一律回 **403**，內容是固定的短訊息，不含網頁或帳本資料。
- 目的是擋 DNS rebinding：別的網站把自己的網域指到 127.0.0.1，瀏覽器送出的 `Host` 會是那個網域。
- `Origin` 檢查與只收 JSON 是寫入介面的規則，2b 才有寫入介面，這次不做。

#### 2.3 `/api/ledger` 的內容

每次請求都從資料庫重新讀（`LedgerStore.read` 讀回的輸入資料，加上 `prices` 表），用 `LedgerCalculator.calculate` 算，即時價格就是 `prices` 表的價格。網頁不再自己算帳本的公式。

欄位名稱是建議，DEV 可以改名，但要寫進 dev-notes，網頁與測試一致即可：

| 欄位 | 內容 |
|---|---|
| `generatedAt` | 注入的 `Clock` 的時間，UTC ISO-8601 |
| `source` | `importedAt`、`sourceFile`、`sourceModified`（資料庫 `meta`）；`workbookModified`（`stock.portfolio-now.file-path` 那個 xlsx 現在的修改時間，讀不到是 null）；`workbookNewer`（見下面） |
| `settings` | 一般設定，依 seq：`label`、`value` |
| `effectiveRate` | 有效匯率 |
| `stocks` | 股票清單，依 seq：7 個輸入欄（Ticker、Exchange、名稱/分類、策略、目標配置、手動價格、備註）＋ 即時價格、即時價格更新時間（`prices` 表，沒有是 null）＋ 有效價格（手動價格優先） |
| `transactions` | 交易，依 seq：13 個輸入欄 ＋ 8 個計算欄（股數變動、交易前股數、交易前均價、交易後均價、已實現損益、現金流、交易後股數、檢查） |
| `holdings` | 依股票清單順序：`HoldingResult` 全部欄位 ＋ Exchange、名稱/分類、策略、目標配置、備註 |
| `dashboard` | `DashboardResult` 全部欄位 |
| `cashFlow` | 24 個月的 `CashFlowMonth` |
| `performance` | 24 個月：`PerformanceMonth` ＋ 當月入金、當月出金、累計淨投入（取自同月的 `cashFlow`）＋ 期末總資產（`monthly_assets`，沒有是 null） |
| `dailyAssets` | 依 seq：4 個輸入欄 ＋ 較前一日增減 (USD)（`dailyChanges`）＋ 較前一日增減 (%) |
| `prices` | `prices` 表全部，依 Ticker 排序：Ticker、價格、更新時間 |
| `missingPrices` | 持有中（持有股數 ≠ 0）而現價是 null 的 Ticker，依股票清單順序 |
| `warnings` | 給網頁直接顯示的文字（目前只有下面的「xlsx 比匯入新」） |

- 型別：數字是 JSON 數字；空白是 `null`，不能變成 0 或空字串；日期 `yyyy-MM-dd`、月份 `yyyy-MM`、時間 UTC ISO-8601。備註、Order ID 保留原本的型別（`00123` 是字串，−500 是數字）。不能出現 `NaN`、`Infinity`。
- 績效起始月份空白時，`cashFlow`、`performance` 是空陣列。
- **較前一日增減 (%)**＝ 較前一日增減 (USD) ÷ 前一筆紀錄的收盤總資產 (USD)。增減是 null、或前一筆是 0 時為 null。「前一筆」的定義和階段 1 spec 第 4 節的每日增減相同（Q20）。
- **xlsx 比匯入新**（Q19）：`workbookModified` 比 `sourceModified` 晚超過 1 秒 → `workbookNewer` 是 true，`warnings` 加一則：「portfolio-now.xlsx 在 <時間> 存過檔，比資料庫匯入的版本新。網頁顯示的是 <匯入時間> 匯入的資料；要更新請重新匯入（LEDGER_IMPORT_REPLACE=true，見 TRADING_GUIDE §2.12）」。xlsx 不存在或讀不到修改時間 → false，不提醒。
- **錯誤**：回 **503**，內容 `{"error": "<給人看的訊息>"}`，不建立、不修改任何檔案：
  - 資料庫不存在：訊息含資料庫的絕對路徑與「請先執行 ledger-import.bat」。
  - 版本不是 1 或 2、不是 SQLite 檔、讀取失敗（含逾時）：訊息寫出原因。
- 資料介面**只讀**：不寫入、不升級版本、不切換 WAL。

#### 2.4 log

- 資料介面與現價寫入的 log **只印筆數、Ticker 數與檔案路徑，不印金額、股數、價格**（和階段 1 spec 5.2 相同的原則）。
- 不洗版：同一個原因連續失敗只記一次 WARN，恢復時記一次 INFO。資料庫不存在是匯入前的正常狀態，資料介面不記 log。

### 3. 現價排程寫進 SQLite（`PortfolioPriceCsvScheduler`）

- 每一輪照舊產生 CSV（內容、格式、保留舊價格的規則都不變），**同一輪**再把現價寫進資料庫的 `prices` 表。
- `prices` 表：`ticker TEXT PRIMARY KEY`（大寫、去頭尾空白）、`price REAL`、`updated_at TEXT`（UTC ISO-8601，可以是 NULL）。**每檔只有一列**，不存歷史。
- 寫哪些：這一輪 CSV 的同一批 Ticker（Settings 清單 ∪ `stock-symbols.txt`，規則照舊）裡，報價快照有**有效報價**（價格 > 0）的那些，寫入（新增或更新）價格與報價時間（`fetchedAt`，沒有就 NULL）。
- 沒有有效報價的 Ticker：**不動**它原本那一列，保留上一次的價格與時間；原本沒有就不新增。不用 CSV 或 xlsx 裡的舊價格補。不刪除任何列。
- 一輪的寫入在一個交易裡完成。只動 `prices` 表（以及第一次遇到版本 1 時的升級，見第 1 節），**不碰**交易、股票清單、設定、每日與每月總資產、`meta`。
- 資料庫不存在 → 這一輪只寫 CSV，不建立資料庫；log 見 2.4（只記一次 INFO）。之後資料庫出現了（使用者跑完匯入），下一輪就開始寫。
- **失敗互不影響**：資料庫寫入失敗（不是 SQLite 檔、版本不認得、鎖住超過逾時…）只記 log，CSV 照常寫；CSV 寫入失敗也不影響寫資料庫。任何例外都不能傳出排程方法。
- `stock.portfolio-now.csv-export-enabled: false` 時整個排程不存在，資料庫也不會寫入現價（2a 接受這個行為，階段 4 再拆開）。

### 4. 匯入工具（`ledger-import`）的調整

#### 4.1 WAL 與重新匯入
- 新建的資料庫：版本 2、WAL、含空的 `prices` 表、每個連線設 `busy_timeout`。匯入失敗時，暫存檔連同它的 `-wal`、`-shm` 都不能留下。
- `replace=true` 換檔時（階段 1 acceptance 留下的事項）：
  - 換檔前讓舊資料庫的內容完整寫回主檔（checkpoint），**備份檔單獨開啟就有全部舊資料**，包括原本還在 `-wal` 裡的。
  - 換檔後，新資料庫旁邊不能留著舊資料庫的 `-wal`、`-shm`（否則 SQLite 會把舊的交易日誌套到新資料庫上）。
  - 舊資料庫**正在被其他連線使用**（例如主程式剛好在寫現價）時：結束碼 1，訊息含「資料庫正在使用中」與「稍後再試，或先關閉主程式」，舊資料庫的資料不變，沒有 `.bak-` 檔，新資料庫沒有換上。做法由 DEV 決定（例如 checkpoint 並關閉連線後，`-wal` 或 `-shm` 還在就視為使用中）。
- 主程式開著時也可以重新匯入：換檔後 `prices` 是空的，下一輪現價排程（30 秒內）就會補上。

#### 4.2 補階段 1 留下的測試（只加測試；測出問題才改程式）
1. 欄位順序打亂後仍能匯入與核對。
2. 來源檔讀不到（被其他程式鎖住）時結束碼 1。
3. 「沒有現價」時 log 不印 Ticker。
4. Ticker 是數字、類型是邏輯值、缺設定項目時中止；買進後合計股數小於 1e-8 時均價是 0。

既有測試裡斷言 `user_version` 是 1 的地方改成 2，這是本規格允許的唯一既有斷言修改；其他既有測試的內容不動（建構子改變而需要調整呼叫方式的除外）。

### 5. 網頁 `reports/portfolio-now.html`

#### 5.1 位置與 git
- 把專案根目錄的 `portfolio-now.html` **移到** `reports/portfolio-now.html`，這一份就是原始檔，根目錄不再有這個檔案，也不另外複製。
- `.gitignore`：`/reports/` 改成 `/reports/*` 加 `!/reports/portfolio-now.html`，只有網頁會被追蹤。
- `CLAUDE.md`「不要提交」清單的 `reports/` 加上例外：`reports/`（`reports/portfolio-now.html` 除外）。
- `PortfolioWebPageTest`、`README.md` 的路徑同步改。

#### 5.2 由主程式開啟（`http://localhost:8080/`）
- 網址是 `http:` 或 `https:` 時進入這個模式：不顯示選檔按鈕，載入時向 `/api/ledger` 拿資料；分頁看得到時每 30 秒更新一次，從背景切回來時也更新。
- 分頁：總覽、Holdings、Transactions、Cash Flow、Performance、Daily Assets、Settings、現價。沒有表頭的自建工作表不顯示（不在資料庫裡，需求文件 Q5）。
- 總覽保留現有內容：總資產 (USD) 與約當台幣、八個數字（總損益、總報酬率、未實現損益、已實現損益、持倉市值、現金餘額、累計淨投入、股息淨額）、每日收盤總資產與累計淨投入線圖（含近 30 天／近 90 天／全部）、累計已實現損益線圖、持倉市值長條圖、各檔總損益長條圖、每月資金流柱狀圖，以及每張圖的「看數字」表格。
- 各分頁的表格：表頭沿用活頁簿的名稱（階段 1 dev-notes「表頭與輸入欄」），數字一律用 API 的值。Settings 分頁顯示一般設定、有效匯率與股票清單（含即時價格與有效價格）；現價分頁顯示 `prices`（Ticker、價格、更新時間）。Holdings 保留「只顯示目前持有的股票」。
- 顯示：`null` 一律顯示「—」，不顯示成 0；比例欄（總報酬率、未實現報酬、配置比例、目標配置、配置差異、月報酬率、較前一日增減 (%)）顯示百分比；負數沿用現有的紅色。
- 頁首狀態列：匯入時間、來源檔存檔時間、現價最近的更新時間（本機時間）。
- 警告列：
  - `missingPrices` 不是空的：「持股沒有現價，總資產等市值相關數字無法計算：AAA、…」，Holdings 那幾檔的現價格顯示「沒有現價」。
  - `warnings` 的每一則。
  - 請求失敗：503 顯示 `error` 的內容；連不上時顯示「連不上主程式，畫面是 <時間> 的資料」。**保留上一次成功的畫面**，下一輪再試。
- 網頁只用 GET，不送出任何資料。

#### 5.3 直接點開檔案（`file://`，Q8）
- 頁面最上方顯示連結「開啟記帳頁」→ `http://localhost:8080/`，旁邊說明「主程式要開著；換過埠時改網址的埠號」。
- 依 Q8 的建議**保留現有的離線唯讀檢視**：選 xlsx（與 CSV）自己算的功能照舊，標題旁標示「離線唯讀檢視」，並說明數字是網頁自己從選的檔案算的。階段 3 之後也可以選匯出的 xlsx。
- 這個模式不向主程式拿資料（瀏覽器也不允許）。

#### 5.4 對外連線限制
- CSP 改成（只多 `connect-src 'self'`）：
  `default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; connect-src 'self'; form-action 'none'; base-uri 'none'`
- 仍然不能有外部資源：`<link`、`<script src`、`@import`、`XMLHttpRequest`、`WebSocket`、`EventSource`、`sendBeacon` 都不能出現。
- `fetch(` 的網址只能是以 `/api/` 開頭的相對路徑字串（直接寫在 `fetch(` 的第一個參數，方便測試檢查）。不能有 `method:`。
- `http://`、`https://` 只能出現 SVG 命名空間 `http://www.w3.org/2000/svg` 與連結 `http://localhost:8080/`。

### 6. 文件
- `TRADING_GUIDE.md`：
  - §2.12：「資料庫還沒有被主程式使用」改成「訊號仍然讀 xlsx；主程式的網頁讀資料庫、現價排程把現價寫進資料庫」；重新匯入補上主程式開著也可以、資料庫使用中時會停止並請你再跑一次、`-wal` 與 `-shm` 的處理。
  - 新增 §2.13「用網頁看帳本（`http://localhost:8080/`）」：要開主程式、看到什麼、數字由 Java 算、2a 期間仍用 Calc 記帳並重新匯入才會更新（xlsx 比匯入新時的提醒）、沒有現價的標示、直接點開檔案時的離線唯讀檢視、只接受本機連線。
  - §2.8 的表格加上 `reports/portfolio-now.html`（網頁原始檔，`reports/` 裡唯一會提交的檔案）。
  - §9：主表加 `server.address`（127.0.0.1，只接受本機連線，不要改）與 `stock.ledger.db-file`（主程式用；預設 `data/portfolio-ledger.db`）；環境變數說明註明 `LEDGER_DB_FILE` 主程式也會用。
- `README.md`：第 4 節網頁段落改成新的用法與路徑；第 5 節表格加 `LEDGER_DB_FILE`；第 6 節「帳本匯入」的「主程式還不使用這個資料庫」改成和 §2.12 一致。
- `CLAUDE.md`：只改 5.1 的那一項。

## 範圍外

- 階段 2b：新增、修改、刪除；寫入介面的 `Origin` 檢查與只收 JSON；持股快照寫進 SQLite（含 Q9）；每日總資產自動記錄（Q3）；資料庫備份（Q6）；防止被其他網站內嵌的標頭（寫入功能出現時再加）。
- 階段 3 匯出 xlsx、階段 4 主程式改讀 SQLite 與停用 CSV。
- 訊號、持股快照、模擬交易仍讀 xlsx，行為不變。CSV 的內容與格式不變。`PortfolioTickerReader`、`PortfolioSheetReader` 不改。
- 現價歷史、登入或密碼、HTTPS。
- 不新增 Telegram 訊息，`reports/` 的 Excel 報表不變。
- 不讀、不改使用者的 xlsx（只讀它的修改時間，見 2.3）。

## 驗收條件

### 共同測試資料

- **範例帳本**：階段 1 spec「共同範例帳本」（設定、AAA / BBB 股票清單、13 筆交易、期末總資產 2026-01 = 10,200、2026-02 = 9,800），加上階段 1 AC-8 的三筆每日總資產（2026-02-13 = 10,000；2026-02-17 = 9,550，備註是數字 −500；2026-02-18 = 9,600，備註是文字「加碼」），並把一筆交易的 Order ID 設成文字 `00123`。資料庫用程式建立在 `@TempDir`（經過匯入或直接寫入都可以），版本 2。
- **現價**：`prices` 表 AAA = 13、BBB = 20，更新時間都是 `2026-12-04T00:59:00Z`。
- `Clock` = `2026-12-04T01:00:30Z`。數字容許誤差 1e-6。
- 網頁、`reports/` 都用 `@TempDir` 裡的假檔案，內容不含任何真實資料。

### 網頁伺服器與安全

- AC-1：設定：測試讀 `application.yml`，`server.address` 是 `127.0.0.1`，`stock.ledger.db-file` 是 `${LEDGER_DB_FILE:G:/ws_2026/stock/data/portfolio-ledger.db}`。`application-backtest.yml`、`application-briefing-export.yml`、`application-ledger-import.yml` 的 `web-application-type: none` 不變。
- AC-2：Host 檢查（`/` 與 `/api/ledger` 各測一次）：
  - `localhost:8080`、`127.0.0.1:8080`、`LOCALHOST:8001`、`localhost` → 200。
  - `evil.example`、`evil.example:8080`、`localhost.evil.example:8080`、`127.0.0.1.nip.io:8080`、`[::1]:8080` → 403，回應內容不含網頁的標題文字，也不含 `AAA`、`9877`。
- AC-3：只開放一個檔案：暫存的報表資料夾放 `portfolio-now.html`（內容含 `TEST-PAGE`）、`daily-briefing.xlsx`、`secret.txt`（內容含 `SECRET-CONTENT`）：
  - `GET /` → 200，`Content-Type` 是 `text/html;charset=UTF-8`，內容和檔案位元組相同，有 `Cache-Control: no-store`。改寫檔案內容後再 `GET /` → 拿到新內容。
  - `GET /portfolio-now.html`、`/daily-briefing.xlsx`、`/secret.txt`、`/reports/secret.txt`、`/%2e%2e/secret.txt`、`/..%2fsecret.txt` → 404 或 400，內容都不含 `SECRET-CONTENT`。
  - 網頁檔不存在 → `GET /` 回 404，訊息含找的路徑。
- AC-4：唯讀：對 `/` 與 `/api/ledger` 送 POST、PUT、PATCH、DELETE → 405。之後用 SQLite 讀出全部資料表，和請求前相同。帶 `Origin: https://evil.example` 的 GET，回應沒有 `Access-Control-Allow-Origin`。

### 資料介面

- AC-5：範例帳本 `GET /api/ledger` → 200：
  - `generatedAt` 是 `2026-12-04T01:00:30Z`；`source` 是資料庫 `meta` 的三個值。
  - `transactions` 13 筆，順序和 seq 相同；計算欄和階段 1 spec 共同範例表相同（例：第 9 列已實現損益 138.56、現金流 779.2、交易前均價 10.677333333；第 12 列 WITHDRAW 的交易前股數是 `null`）。Order ID `00123` 是字串。
  - `holdings` 只有 AAA、BBB，數字和階段 1 AC-2 相同（AAA 現價 13、市值 1,170；BBB 現價 21，手動價格優先）。
  - `dashboard` 和階段 1 AC-3 相同（總資產 (USD) 9,877.849、總資產 (TWD) 316,091.168）；`effectiveRate` 是 32。
  - `cashFlow` 24 個月（2026-01～2027-12），前三個月和階段 1 AC-4 相同；`performance` 和階段 1 AC-5 相同，2026-03 的投資損益是 `null`、月報酬率是 0，2026-01 的期末總資產是 10,200。
  - `dailyAssets`：較前一日增減 (USD) 是 `null`、50、50；較前一日增減 (%) 是 `null`、0.005、0.005235602；備註 −500 是數字、「加碼」是字串。
  - `stocks`：AAA 即時價格 13、有效價格 13；BBB 即時價格 20、有效價格 21。`prices` 兩筆，更新時間是 `2026-12-04T00:59:00Z`。`missingPrices` 是空陣列。
  - 回應文字裡沒有 `NaN`、`Infinity`。
- AC-6：沒有現價：
  - 刪掉 AAA 的 `prices` 列 → `missingPrices` 是 `["AAA"]`；AAA 的現價、市值、未實現損益、總損益是 `null`，成本基礎 960.96；`dashboard` 的持倉市值、總資產 (USD) 是 `null`，現金餘額 8,707.849（JSON 是 `null`，不是 0）。
  - 刪掉 BBB 的 `prices` 列 → BBB 現價仍是 21（手動價格），`missingPrices` 是空陣列。
  - BBB 的手動價格也清空、沒有 `prices` 列（BBB 持有 0 股）→ BBB 的有效價格是 `null`，但 `missingPrices` 仍是空陣列（只列持有中的）。
- AC-7：資料庫狀態：
  - 資料庫不存在（路徑在不存在的資料夾裡）→ 503，`error` 含資料庫的絕對路徑與「請先執行 ledger-import.bat」；之後那個資料夾與檔案都不存在。
  - 版本 1 的資料庫（階段 1 格式，沒有 `prices` 表）→ 200，`prices` 是空陣列，`missingPrices` 是 `["AAA"]`；請求後 `user_version` 仍是 1、仍然沒有 `prices` 表。
  - `user_version` 是 3 → 503，訊息含版本；不是 SQLite 的檔案 → 503。兩種情況檔案的位元組都不變。
- AC-8：xlsx 比匯入新：`meta` 的來源存檔時間是 T，`stock.portfolio-now.file-path` 指向暫存的 xlsx：
  - xlsx 修改時間 T + 1 小時 → `workbookNewer` 是 true，`warnings` 有一則含「重新匯入」。
  - 修改時間 T → false，`warnings` 是空的。xlsx 不存在 → false，`workbookModified` 是 `null`。
- AC-9：log：AC-5、AC-6 的請求期間擷取全部 log，找不到 `138.56`、`8707.849`、`10.677`、`9877.849`。版本 3 的資料庫連續請求兩次，WARN 只有一行。

### 現價寫進 SQLite

- AC-10：寫入規則（版本 2 的資料庫，原本有 BBB = 20 @ `2026-12-01T21:00:00Z`）：CSV 的 Ticker 是 Settings 的 AAA、BBB 加上 `stock-symbols.txt` 的 CCC；報價快照 AAA = 123.4567 @ T1、BBB 沒有有效報價（價格 0）、CCC = 7 @ T1。跑一輪：
  - `prices`：AAA 123.4567 @ T1、BBB 20 @ `2026-12-01T21:00:00Z`（保留）、CCC 7 @ T1。
  - 再跑一輪，AAA = 124 @ T2 → AAA 更新為 124 @ T2，`prices` 裡 AAA 仍然只有一列。
  - Settings 的 Ticker 寫成 ` aaa` → 資料庫裡是 `AAA`。
  - 前後用 `LedgerStore.read` 讀出的交易、股票清單、設定、每日與每月總資產、`meta` 完全相同。
  - CSV 的內容和沒有資料庫時相同（既有的 `PortfolioPriceCsvSchedulerTest` 全部通過）。
  - 這幾輪的 log 找不到 `123.4567`。
- AC-11：升級與不認得的版本：
  - 版本 1、非 WAL 的資料庫（階段 1 格式）跑一輪 → `user_version` 是 2、`PRAGMA journal_mode` 是 `wal`、`prices` 有 AAA 與 CCC，其他資料表讀出來和升級前相同。
  - `user_version` 是 3 的資料庫跑兩輪 → 檔案位元組不變，WARN 只有一行，CSV 照常寫出。
- AC-12：不建立資料庫：資料庫路徑在不存在的資料夾裡，跑兩輪 → 資料夾與檔案都不存在，CSV 照常寫出，INFO 只記一次。之後在那個位置建立版本 2 的資料庫，再跑一輪 → 寫入 `prices`。
- AC-13：失敗互不影響：
  - 資料庫檔是隨機位元組 → `scheduledExport()` 沒有丟出例外，CSV 照常寫出；跑兩輪 WARN 只有一行。換成正常的資料庫再跑一輪 → 寫入成功，記一行 INFO。
  - CSV 路徑是一個資料夾（寫不進去）→ 資料庫仍然寫入 `prices`。
- AC-14：WAL 與逾時等待：
  - 匯入範例帳本後：`PRAGMA journal_mode` 是 `wal`、`user_version` 是 2、`prices` 表存在而且是空的。
  - 程式開的每一種連線（匯入、資料介面、現價寫入）`PRAGMA busy_timeout` 都是 5000。
  - 另一個連線先拿到寫入鎖（`BEGIN IMMEDIATE`，寫一筆 `prices` 但先不 commit），1 秒後才 commit。這 1 秒內：`GET /api/ledger` 照常回 200（讀到 commit 前的資料）；同時開始的一輪現價寫入等到鎖放開後成功，5 秒內完成，沒有 `SQLITE_BUSY` 錯誤。

### 匯入工具

- AC-15：重新匯入與 `-wal`、`-shm`（`Clock` = `2026-12-03T01:15:30Z`，`replace=true`）：
  - 舊資料庫是 WAL，有一筆已 commit、但還只在 `-wal` 裡的資料（測試可以在連線開著、關掉自動 checkpoint 時，把主檔與 `-wal`、`-shm` 複製出來模擬當機後的狀態）。匯入後（來源檔與報表放在別的資料夾）：資料庫的資料夾裡只有 `portfolio-ledger.db` 與 `portfolio-ledger.db.bak-20261203-091530`，沒有任何 `-wal`、`-shm`、暫存檔；新資料庫是這次匯入的資料；把備份檔**單獨**複製到另一個資料夾開啟，讀得到那一筆只在 `-wal` 裡的資料。
  - 另一個連線開著舊資料庫（WAL）→ 結束碼 1，訊息含「資料庫正在使用中」；舊資料庫讀出來的資料和原本相同，沒有 `.bak-` 檔。
  - 匯入失敗（階段 1 AC-12 的有問題資料）→ 結束碼 1，資料夾裡沒有暫存檔與暫存檔的 `-wal`、`-shm`。
- AC-16：補階段 1 的測試：
  - 欄位順序：共同範例的 Transactions、Settings 股票清單、Holdings 的欄位順序打亂（例如 Ticker 移到第一欄、備註移到日期前面）→ 結束碼 0，不一致 0、無法比對 0，Transactions「計算結果」的比對格數仍是 104。
  - 來源檔被鎖住：另一個 handle 鎖住來源檔（Windows 上用 `FileChannel.lock()`，加 `@EnabledOnOs(WINDOWS)`；或用注入模擬讀取失敗）→ 結束碼 1，訊息含來源檔路徑，沒有資料庫、暫存檔、核對報表。
  - 沒有現價：階段 1 AC-17A 第一種情況（AAA 持有中、沒有現價）→ 結束碼 2，整段 log 找不到 `AAA`。
  - 中止：Ticker 是數字、類型是 TRUE、Settings 缺「手續費率」，各測一次 → 結束碼 1，訊息含儲存格位址（缺設定項目時含項目名稱）。
  - 均價：買進 AAA 1 股 @10、賣出 1.0001 股、再買進 0.0001 股 @10 → 最後一筆的交易後均價是 0，不是極大或極小的數字。

### 網頁

- AC-17：位置與 git：
  - `reports/portfolio-now.html` 存在，根目錄沒有 `portfolio-now.html`。
  - 測試讀 `.gitignore`：有 `/reports/*` 與 `!/reports/portfolio-now.html`，沒有 `/reports/` 這一行。既有的 `databasesAreIgnoredByGit` 照樣通過。
  - QA 用 `git check-ignore`：`reports/portfolio-now.html` **不**被排除；`reports/daily-briefing.xlsx`、`reports/ledger-check-20261203-091530.xlsx`、`reports/backtest-cache/x.json`、`data/portfolio-ledger.db-wal` 被排除。`git status` 裡 `reports/` 底下只有這個網頁。
  - `CLAUDE.md` 的 `git diff` 只有 5.1 的那一項。
- AC-18：`PortfolioWebPageTest` 讀 `reports/portfolio-now.html`，檢查：
  - CSP 和 5.4 的字串完全相同。
  - 5.4 列的禁用字串都不出現；`fetch(` 每一處的第一個參數都是以 `'/api/` 開頭的字串；沒有 `method:`。
  - 去掉 `http://www.w3.org/2000/svg` 與 `http://localhost:8080/` 之後，沒有 `http://`、`https://`。
  - 依 Q8 保留離線檢視時，既有的 `onlyReadsFiles` 檢查照舊。
- AC-19：網頁行為（瀏覽器的部分沒有離線測試可以跑，QA 讀程式碼逐項確認 5.2、5.3）：
  - 由主程式開啟時不顯示選檔；載入時與每 30 秒（分頁看得到時）向 `/api/ledger` 拿資料，切回分頁時也更新；不用網頁的公式計算器算帳本數字。
  - 分頁、總覽內容、狀態列、三種警告、`null` 顯示「—」、比例顯示百分比，都符合 5.2。
  - 請求失敗時保留上一次的畫面並顯示警告。
  - 直接點開檔案時有「開啟記帳頁」連結，離線唯讀檢視照舊並有標示。
  - 合併後由使用者實際開一次確認（見「合併後請使用者確認」）。

### 測試與文件

- AC-20：新測試全部離線，用 `@TempDir`、`Clock.fixed`、MockMvc 或隨機埠，不啟動主程式、不連網、不發 Telegram、不含真實資料。`mvn test` 結束碼 0。
- AC-21：`TRADING_GUIDE.md` §2.8、§2.12、新增的 §2.13、§9，`README.md` 第 4、5、6 節依第 6 節更新；§9 的預設值和 `application.yml` 一致。

## 合併後請使用者確認（不是 AC，QA 不用做）

1. 啟動主程式，開 `http://localhost:8080/`：各分頁都有資料，總覽的數字和圖表正常；沒有現價的持股有標示。
2. 直接點開 `reports/portfolio-now.html`：看得到「開啟記帳頁」連結，離線檢視照舊能選 xlsx。
3. 在 Calc 改帳本並存檔後，網頁出現「比資料庫匯入的版本新」的提醒；重新匯入後提醒消失。

## 影響範圍

- **類別**（名稱是建議）：
  - 新增 `web` 套件：網頁與資料介面的 controller、Host 檢查的 filter。
  - `service/ledger/`：新增主程式用的資料庫存取（開連線、版本判斷、讀取、寫現價、版本 1 升級）與 API 的資料模型；修改 `LedgerStore`（版本 2、WAL、`busy_timeout`、`prices` 表）、`LedgerImporter`（換檔時處理 `-wal`、`-shm` 與使用中）。`LedgerCalculator` 的算法不變。
  - 修改 `task/PortfolioPriceCsvScheduler`：同一輪寫進資料庫。
  - 測試：新增 `web` 與資料庫存取的測試；修改 `PortfolioWebPageTest`（路徑與 5.4）、`PortfolioPriceCsvSchedulerTest`（建構子）、`LedgerImporterTest`（版本 2、4.1、4.2）、`LedgerImportRunnerTest`（4.2）。
- **設定**：`application.yml` 新增 `server.address`、`stock.ledger.db-file`。其他 profile 不改。
- **檔案**：`portfolio-now.html` → `reports/portfolio-now.html`；`.gitignore`。
- **訊息與報表**：沒有新的 Telegram 訊息；Excel 報表不變；CSV 不變。
- **文件**：`TRADING_GUIDE.md` §2.8、§2.12、新增 §2.13、§9；`README.md` 第 4、5、6 節；`CLAUDE.md`「不要提交」一項。

## 待確認問題

2a 沒有未決定的問題。

**已決定**：2026-12-04 使用者回覆「全部照建議」（由主 session 轉述，範圍是 C1、Q8、Q19）。規格內容不用改。
- C1：接受。看帳（2a 起）和記帳（2b 起）時主程式要開著；主程式沒開時用離線唯讀檢視。
- Q8：保留離線唯讀檢視（5.3）。
- Q19：接受 2a 期間網頁顯示最近一次匯入的帳本；xlsx 比匯入新時要提醒（2.3、AC-8）。

以下是使用者確認前的原文，保留供對照：

**要使用者確認（規格已照建議寫；選別的再改規格）**
- C1：資料庫只由 Java 讀寫，網頁由主程式提供（`http://localhost:8080/`），所以**看帳（2a 起）和記帳（2b 起）時主程式要開著**。主程式沒開時，只能用 Q8 的離線唯讀檢視。這樣可以嗎？（建議：接受。這是需求文件「已告知、使用者沒有反對」的第一項，這次正式確認）
- Q8：直接點開 `portfolio-now.html`（主程式沒開）時，要不要保留唯讀檢視？（建議：**保留**。現有「選 xlsx 自己算」的功能照舊，加上「開啟記帳頁」連結與「離線唯讀檢視」標示；2a 期間選 `portfolio-now.xlsx`，階段 3 之後也能選匯出檔。程式碼本來就在，保留幾乎不增加工作，網頁的公式計算器階段 3 匯出時可能還會用到。不保留的話，直接點開只顯示連結與「主程式沒開時看不到帳本」，並刪掉約 500 行的讀檔與計算程式）
- Q19：2a 期間網頁顯示的是**最近一次匯入**的帳本（現價除外，現價是即時的）。在 Calc 記帳後，要重新匯入（`LEDGER_IMPORT_REPLACE=true`）網頁才會更新，直到 2b 改在網頁記帳為止。可以嗎？另外要不要在 xlsx 比匯入新時提醒？（建議：接受；**要提醒**。只多讀一次 xlsx 的修改時間，避免把舊的持股當成現在的。規格見 2.3、AC-8；不要提醒就刪掉這兩處）

**SD 依需求與現有規則決定**（2026-12-04 主 session 已告知使用者，使用者沒有反對，定案）
- Q20：Daily Assets 的「較前一日增減 (%)」＝ 較前一日增減 (USD) ÷ 前一筆的收盤總資產 (USD)。現在的網頁有這一欄，但階段 1 沒有算；增減 (USD) 已經改成扣掉出入金（Q2），百分比跟著用同一個增減。
- Q21：主程式的資料庫路徑預設 `G:/ws_2026/stock/data/portfolio-ledger.db`（可用 `LEDGER_DB_FILE` 改），和其他檔案路徑的寫法一致。匯入工具在專案根目錄執行，相對路徑 `./data/...` 指向同一個檔。
- Q22：現價寫進資料庫的規則：和 CSV 同一批 Ticker；只寫有效報價；沒有報價時保留舊的那一列；不刪除；不拿 CSV 或 xlsx 的舊價格補（第 3 節）。重新匯入後 `prices` 會空約 30 秒。
- Q23：資料庫版本升到 2（新增 `prices` 表）；主程式遇到階段 1 建立的版本 1 時自動補上這張表，其他資料不動。
- Q24：重新匯入時舊資料庫剛好被主程式使用中 → 停止（結束碼 1）並請使用者再跑一次，不強行換檔（4.1）。

## 變更紀錄
- 2026-12-04 初版
- 2026-12-04 使用者回覆「全部照建議」：C1、Q8、Q19 定案；Q20～Q24 沒有反對，定案。規格內容不變
- 2026-12-04 驗收時由 SD 補記（不新增、不修改 AC）：`CLAUDE.md` 的那一項（5.1）由主 session 在使用者直接同意後修改，不是 DEV；第 1 節「`application-ledger-import.yml` 不改」指的是設定值，開頭那行已經過時的註解可以改（只改註解）
