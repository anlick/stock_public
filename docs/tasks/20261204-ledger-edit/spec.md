# 美股帳本改用 SQLite：階段 2b「網頁記帳」

需求來源：`docs/tasks/20261203-sqlite-ledger/requirement.md`（以下簡稱「需求文件」）的**階段 2b**，其他階段不做。
基礎：階段 1（commit `28328c2`，`docs/tasks/20261203-ledger-import/`，以下簡稱「階段 1 spec」）與階段 2a（commit `a96f00e`，`docs/tasks/20261204-ledger-web/`，以下簡稱「2a spec」「2a 驗收」）。2a 驗收「留到後面的階段」列給 2b 的事項全部在這份規格裡。

> repo 是公開的：規格、測試、dev-notes、qa-report 都不能出現個人持股、交易、價位或資產數字。本規格的 AAA、BBB、CCC 與所有數字都是虛構的。

## 背景與目的

- 2a 之後，網頁（`http://localhost:8080/`）只能看帳；記帳仍在 Calc，改完要重新匯入（`LEDGER_IMPORT_REPLACE=true`）網頁才會更新。
- 2b 讓網頁可以新增、修改、刪除帳本的五種輸入資料，數字由 Java 從全部交易重算；同時補上寫入介面的安全規則、資料庫備份（Q6）、每日總資產自動記錄（Q3）、持股快照寫進 SQLite（Q9）。
- 開始在網頁記帳之後，`LEDGER_IMPORT_REPLACE=true` 會用 xlsx 整個取代資料庫，網頁記的帳會消失。所以**資料庫有網頁記的帳之後，匯入工具要擋下覆蓋**（使用者要求）。
- 買賣訊號、持股快照的持股、模擬交易到階段 4 才改讀資料庫，2b 期間仍讀 `portfolio-now.xlsx`（見 C3）。

## 工作位置與啟動限制（DEV、QA 必讀）

- 專案根目錄是 `G:\ws_2026\stock\.claude\worktrees\sqlite-ledger`，branch `sqlite-ledger`。`G:\ws_2026\stock` 底下 worktree 以外的資料夾是 `master` 與使用者的個人資料，**不要讀、不要列出**。
- `CLAUDE.md` 的測試指令要把 `cd /g/ws_2026/stock` 換成下面這一段，開工前先確認 branch：

  ```bash
  cd /g/ws_2026/stock/.claude/worktrees/sqlite-ledger && git branch --show-current   # 要印出 sqlite-ledger
  ```
- 不要 commit、push、切換 branch，也不要用 `git stash`（stash 和主資料夾共用）。
- **驗收以離線測試為主**：所有 AC 都要能用 `mvn test` 完成（隨機埠的測試伺服器、`@TempDir`、`Clock.fixed`、程式產生的假資料庫）。單元測試不打真 API、不發 Telegram、不依賴主程式。
- **啟動主程式只做補充驗測**（需求文件「限制與注意事項」，2026-12-04 更新）：使用者已停止 `master` 的主程式，同意在這個 branch 啟動主程式驗測，條件如下。不符合條件時先停下來回報主 session，由主 session 問使用者。
  1. 啟動前確認 8080 埠沒有被佔用（`master` 沒有被重新開啟）；被佔用就不啟動，回報。
  2. 主程式讀寫的是正式檔案，會照常發 Telegram。**真實帳本 xlsx 只讀不改**；對正式資料庫 `G:/ws_2026/stock/data/portfolio-ledger.db` 做任何寫入（網頁記帳、建立、重新匯入）都要**先問使用者**：網頁記一筆帳就會讓匯入工具從此擋下覆蓋（第 6 節）。
  3. 實測寫入用暫存資料庫：用 `ledger-import.ps1` 把 `portfolio-now-template.xlsx` 匯入到 **repo 以外**的暫存資料夾（`LEDGER_SOURCE_FILE`、`LEDGER_DB_FILE`、`REPORT_DIR` 都指向暫存資料夾），主程式啟動時 `LEDGER_DB_FILE`、`LEDGER_BACKUP_DIR` 也指向那裡。這不是正式資料庫（見 C4）。用完刪除。
  4. `stock.report.dir` 預設是 `G:/ws_2026/stock/reports`，那裡的網頁不是這個 branch 的版本。實測時設 `REPORT_DIR` 指向 worktree 的 `reports`，期間產生的報表會寫在那裡（已被 git 排除）。
  5. 驗測完**停止主程式**，告訴使用者已經停止，由使用者決定之後跑哪一支。dev-notes 或 qa-report 記下啟動與停止的時間、設了哪些環境變數，不寫任何個人資料。
  - 實測可以用 curl 或瀏覽器（含無頭瀏覽器）連 `localhost`，不能連到其他網站。

## 需求

### 1. 資料庫版本 3

- `PRAGMA user_version` 升到 **3**：
  - 新增 `holdings_snapshots` 資料表（第 9 節）。
  - `meta` 多兩個鍵：`revision`（整數，存成文字，匯入時是 `0`，每次帳本資料寫入加 1，見 2.3）、`web_edited_at`（最後一次**網頁**寫入的時間，UTC ISO-8601；從沒在網頁記過帳就沒有這個鍵）。
- 匯入工具直接建立版本 3：`prices`、`holdings_snapshots` 是空的，`revision` 是 `0`，沒有 `web_edited_at`。
- 讀取（`GET /api/ledger`）認得版本 1、2、3，不升級、不寫入。版本 1、2 當作 `revision` 0、沒有網頁記帳。
- 主程式的**每一種寫入**（現價排程、網頁記帳、每日總資產自動記錄、持股快照）遇到版本 1 或 2：在同一個交易裡補上缺的資料表、版本改成 3，其他資料表不動；還不是 WAL 就切換（同 2a）。其他版本或不是 SQLite 檔：讀和寫都不碰檔案（同 2a）。
- **「網頁記帳旗標」**＝ `meta` 有 `web_edited_at`。有了之後：匯入工具擋下覆蓋（第 6 節）、不再提醒「xlsx 比匯入新」（第 4 節）、開始自動記錄每日總資產（第 8 節）、網頁頁首顯示雙邊記帳提醒（第 10 節、C3）。程式不會清除這個旗標。

### 2. 寫入介面

#### 2.1 網址與安全

| 網址 | 方法 | 內容 |
|---|---|---|
| `GET /` | GET（HEAD） | 網頁，同 2a |
| `GET /api/ledger` | GET | 帳本資料，同 2a 加上第 4 節 |
| `POST /api/ledger/edit` | 只有 POST | 新增、修改、刪除一列（2.2）。網址名稱是建議，DEV 可以改，寫進 dev-notes |

- 其他方法回 405。`LocalOnlyFilter` 的白名單多這一個網址，仍用原始 URI 完全比對。
- Host 檢查（2a）適用所有請求。
- 寫入介面另外檢查，不通過時**不開資料庫**：
  - **Origin**：一定要有，而且等於 `http://` 加上這個請求的 `Host` 標頭（主機名稱不分大小寫，埠要相同）。沒有 `Origin`、`Origin: null`、其他網站、其他埠、`https://`、`localhost` 與 `127.0.0.1` 對不上，都回 **403**，內容是固定的短訊息。
  - **只收 JSON**：`Content-Type` 的媒體類型要是 `application/json`（可以帶 `charset`），否則回 **415**。內容不是 JSON 物件回 **400**。
- 不設定 CORS：任何回應（含 `OPTIONS`）都沒有 `Access-Control-Allow-*` 標頭。
- **防止被其他網站內嵌**：所有回應（含 403、404、405）都帶 `X-Frame-Options: DENY` 與 `Content-Security-Policy: frame-ancestors 'none'` 標頭。網頁 `<meta>` 裡的 CSP 不變（`<meta>` 不能設定 `frame-ancestors`）。

#### 2.2 請求與回應

請求（欄位名稱是建議，DEV 可以改，網頁、測試、dev-notes 一致即可）：

```json
{"revision": 7, "table": "transactions", "action": "update", "seq": 5,
 "row": {"price": 11}, "allowOversell": false}
```

- `table`：`transactions`、`stocks`、`settings`、`dailyAssets`、`monthlyAssets`。
- `action`：
  - `add`：`row` 是新的一列，不能有 `seq`。
  - `update`：`seq` 指定哪一列，`row` **只放要改的欄位**；沒放的欄位不變，放 `null` 是清空。檢查規則套用在合併後的整列。
  - `delete`：`seq` 指定哪一列。
- `row` 的鍵和 `GET /api/ledger` 的輸入欄相同（例如交易：`date`、`account`、`type`、`ticker`、`exchange`、`shares`、`price`、`amount`、`fee`、`tax`、`fxRate`、`note`、`orderId`；每月期末總資產：`month`、`totalUsd`）。計算欄（`sharesChange`、`realized` 等）、`seq` 或不認得的鍵 → 400。請求最外層有不認得的鍵也是 400。
- 值的型別：
  - 數字欄：JSON 數字（有限值）或 `null`。字串（含 `"10"`）、超出範圍（例如 `1e400`）→ 400。
  - 日期 `yyyy-MM-dd`、月份 `yyyy-MM`，要是存在的日期。
  - `type`、`ticker`、設定的 `label`：字串。
  - 帳戶、Exchange、名稱/分類、策略、備註、Order ID、一般設定的值（必要設定除外）：數字、字串或 `null`，**照 JSON 的型別存**（`"00123"` 存文字，`-500` 存數字，`"-500"` 存文字）。
  - 空字串或只有空白的字串當作 `null`。其他字串照原樣存（Ticker 與類型的正規化見第 3 節）。
- 成功回 **200**：`{"revision": 8, "seq": 5, "warnings": ["…"]}`。`seq` 是新增或修改後那一列現在的 seq，刪除時是 `null`。
- 失敗一律是 JSON `{"error": "<給人看的訊息>"}`，**資料庫完全不變**（所有資料表與 `meta`）：

| 狀態碼 | 情況 |
|---|---|
| 400 | 格式或內容不對：訊息寫出哪個欄位（修改、刪除時含 seq）；`seq` 不存在；缺 `revision` |
| 403 | Host 或 Origin 不對 |
| 405 | 方法不對 |
| 409 | `revision` 不是目前的值（另加 `"conflict": true`）；會造成超賣而沒有確認（另加 `"oversold": [...]`，3.1）；股票清單裡還有持股的股票被刪除或改代號（3.2） |
| 415 | 不是 JSON |
| 503 | 資料庫不存在、版本不認得、不是 SQLite 檔、等鎖超過 5 秒、備份失敗（第 7 節）、非預期的例外（第 4 節的固定訊息） |

#### 2.3 共同規則

- **一次寫入一個交易**：`BEGIN IMMEDIATE`（別人正在寫時等 `busy_timeout` 5 秒）→ 版本檢查與升級 → 比對 `revision` → 檢查 → 寫入 → 超賣檢查 → `revision` 加 1、`web_edited_at` 設成注入的 `Clock` 的時間 → commit。任何一步失敗就 rollback。需要備份時，在這個交易之前完成（第 7 節）。
- **同時修改**：請求的 `revision` 不是資料庫目前的值 → 409，訊息「資料已經被改過（可能是另一個分頁或自動記錄），請重新整理後再改」。
- 只動目標資料表與 `meta` 的 `revision`、`web_edited_at`（以及版本升級）。**不碰** `prices`、`holdings_snapshots`、其他資料表、`meta` 的匯入時間與來源檔。
- `seq` 代表列的順序。新增、刪除、改日期之後，其他列的 seq 可能改變（要不要重新編號由 DEV 決定，順序一定要對）；網頁每次寫入後都重新讀取。
- 回應的訊息可以含使用者輸入的值（只會出現在本機瀏覽器）。**log 不能含**：每次成功寫入記一行 INFO，只有資料表、動作、seq、revision；檢查失敗不記內容；不印金額、股數、價格、Ticker（同 2a 2.4）。

### 3. 各資料表的寫入規則

#### 3.1 交易明細
- **必填**：日期；類型只能是 BUY、SELL、DIVIDEND、DEPOSIT、WITHDRAW、INTEREST、FEE、TAX（輸入不分大小寫，存大寫）。
  - BUY、SELL：Ticker、股數（> 0）、成交價（≥ 0）。
  - DIVIDEND：Ticker、其他金額/股息。
  - DEPOSIT、WITHDRAW、INTEREST、FEE、TAX：其他金額/股息；Ticker 可以空白。
  - 手續費、稅額、成交匯率：有限數字或空白。
- Ticker 存成去頭尾空白、大寫。
- 匯入時類型不在清單的列（例如 `SPLIT`）照樣顯示，可以刪除；修改時合併後的整列要符合上面的規則。
- BUY、SELL、DIVIDEND 的 Ticker 不在股票清單 → 照存，`warnings` 加「CCC 不在股票清單：不會出現在持股，也不計入 Dashboard 的已實現損益」（和現有帳本相同，Q28）。
- **位置**（Q27）：新增時放在「日期 ≤ 新日期」的最後一列之後（同一天的放在最後），沒有這樣的列就放在最前面。修改沒有改日期 → 位置不變；改了日期 → 依新日期照新增的規則重新放。其他列的先後永遠不變。
- **重算**：每次讀取都從全部交易重算（`LedgerCalculator`），修改或刪除過去的交易，後面的均價、損益、持股、Dashboard、每月數字跟著變。**手續費是存好的固定金額**（Q1）：修改成交價或股數不會改手續費。
- **超賣**（Q25）：受影響的 Ticker ＝ 修改前後那一列的 Ticker。對每一檔，比較寫入前後「檢查」欄是「⚠ 超賣」的列數。只要有一檔變多，而且 `allowOversell` 不是 `true` → 409，`oversold` 列出這些 Ticker 寫入後全部的超賣列（`seq`、`date`、`ticker`），訊息「這次修改會造成超賣：…；確定要存請再確認一次」。`allowOversell: true` → 照存，`warnings` 列出超賣的列。超賣列數沒有變多（例如匯入時就有的超賣，改那一列的備註）不擋。
- **手續費預設值**（Q1，網頁做）：新增 BUY、SELL 時，使用者填了股數與成交價、還沒自己填手續費，表單帶入 股數 × 成交價 × 手續費率（`GET` 的 `feeRate`），可以修改。伺服器只存收到的值，不自己算手續費。

#### 3.2 股票清單
- Ticker 必填、是字串，存成去頭尾空白、大寫；和清單裡其他列（去空白、不分大小寫）重複 → 400。
- 目標配置（比例，0.6 ＝ 60%）、手動價格（≥ 0，填 0 也算有填）：有限數字或空白。
- 新增放在最後。
- **刪除或改 Ticker**（Q29）：原本那檔持有股數 ≠ 0（絕對值 ≥ 1e-8）→ 409「AAA 還有持股，不能從清單刪除或改代號；先記賣出」。持有 0 股可以，有交易紀錄時 `warnings` 加「AAA 移出清單後，它的已實現損益與股息不再計入 Dashboard」（現有帳本的規則）。

#### 3.3 一般設定
- **必要設定**：標籤含「手續費率」「手動匯率」「目前匯率」「績效起始月份」的四列，不能刪除、不能改標籤 → 400。值的規則：
  - 手續費率：0 ≤ 值 < 1，或空白。
  - 手動匯率、目前匯率：> 0，或空白。
  - 績效起始月份：`yyyy-MM`（存成該月 1 日 `yyyy-MM-01`），或空白。
- 其他設定：標籤必填、不能和其他列重複（去頭尾空白後比對）、**不能含上面四個名稱**（計算用「標籤含有」找設定，會被誤認）→ 400。值是數字、字串或空白。
- 新增放在最後。

#### 3.4 每日總資產
- 日期必填、不能重複 → 400。收盤總資產 (USD)、(TWD)：有限數字或空白。備註：數字、字串或空白。
- 位置：同 3.1 的規則。

#### 3.5 每月期末總資產
- 月份（`yyyy-MM`）與期末總資產 (USD) 必填；月份不能重複 → 400。要清空某個月就刪除那一列。
- 新增放在最後（計算依月份對應，和順序無關）。

### 4. 讀取介面 `GET /api/ledger` 的調整

- 新增：`revision`；`feeRate`（手續費率，空白是 0，和計算相同）；`source.webEditedAt`（UTC ISO-8601，沒有是 `null`）；`transactions`、`stocks`、`settings`、`dailyAssets` 每一列加 `seq`；`monthlyAssets`（依 seq：`seq`、`month`、`totalUsd`）。其他欄位不變。
- **持股和股票清單一一對應**（2a 驗收留下）：`holdings` 和 `stocks` 筆數相同，第 i 筆的 Ticker 相同。寫入規則保證不會存進空白或重複的 Ticker（3.2）；萬一對不上，當作非預期的例外處理。
- **非預期的例外**（2a 驗收留下）：計算、組 JSON、寫入時遇到 `LedgerDatabaseException` 以外的例外 → 503，內容固定是 `{"error": "主程式處理帳本資料時發生非預期的錯誤，原因的類別記在主程式的 log"}`。log 只記例外的類別名稱，不記訊息與堆疊（訊息可能含金額）；同一個類別連續發生只記一次 WARN（同 2a）。`GET /api/ledger` 與寫入介面都適用；寫入時資料庫不變。
- **有網頁記帳旗標時**：`source.workbookNewer` 一律是 `false`，`warnings` 不再有「比資料庫匯入的版本新…要更新請重新匯入」那一則（重新匯入會被擋下）。沒有旗標時維持 2a 的行為。

### 5. 誰會寫入資料庫（總表）

| 寫入 | 資料表 | `revision` | `web_edited_at` | 備份（第 7 節） | 條件 |
|---|---|---|---|---|---|
| 網頁記帳（第 2、3 節） | 五種輸入資料 | 加 1 | 設成現在 | 當天第一次 | — |
| 每日總資產自動記錄（第 8 節） | `daily_assets`，只新增 | 加 1 | 不變 | 當天第一次 | 有網頁記帳旗標 |
| 現價排程（2a） | `prices` | 不變 | 不變 | 不備份 | — |
| 持股快照（第 9 節） | `holdings_snapshots` | 不變 | 不變 | 不備份 | — |

- 都用 `BEGIN IMMEDIATE` 與 `busy_timeout` 5 秒，都會把版本 1、2 升到 3（第 1 節）。
- 排程的寫入失敗只記 log，不影響推播與 Excel 報表；排程不修改使用者輸入的任何一列（自動記錄只新增沒有的日期）。

### 6. 匯入工具（`ledger-import`）

- **擋下覆蓋**：資料庫已存在而且是版本 3、有 `web_edited_at` → 結束碼 1，訊息：
  「資料庫已有網頁記的帳（最後一次是 <台北時間 yyyy-MM-dd HH:mm:ss>）：<路徑>。重新匯入會用 xlsx 整個取代資料庫，網頁記的帳會消失，所以停止。要用 xlsx 重來，請先自己把這個資料庫檔移到別的資料夾保存，再匯入。」
  - `LEDGER_IMPORT_REPLACE` 是 true 或 false 都一樣，這則訊息優先於「資料庫已存在」。
  - 沒有強制覆蓋的參數（Q26）。
  - 檢查兩次：開始讀活頁簿之前；以及換檔前、確認舊資料庫沒有在使用之後（匯入期間剛好有人在網頁記帳也要擋下）。
- 資料庫已存在而版本 ≥ 4 → 結束碼 1，訊息含版本與「這個匯入工具不認得，為了不蓋掉資料而停止」。
- 停止時：資料庫的位元組不變，沒有 `.bak-` 檔，沒有暫存檔與它的 `-journal`、`-wal`、`-shm`，沒有這次的核對報表。
- 版本 1、2，或版本 3 沒有旗標：照 2a 的規則備份並換檔。新資料庫是版本 3。
- **持股快照帶過去**（Q9）：換檔時，舊資料庫（版本 3）`holdings_snapshots` 的列全部複製到新資料庫，每一欄相同。`prices` 不帶（維持 2a：換檔後由現價排程補上）。
- 其他行為（核對、換檔、使用中、`-wal`、`-shm`）同 2a。

### 7. 備份（Q6）

- **時機**：每天（台北日期）第一次寫入**帳本資料**之前：網頁記帳（第 2 節）與每日總資產自動記錄（第 8 節）。現價與持股快照的寫入不備份。
- **判斷**：備份資料夾裡已經有今天日期的備份檔就不再備份。
- **內容**：寫入前的資料庫，用 SQLite 的一致性備份（例如 `VACUUM INTO` 或備份 API），產生**單一檔案**，單獨複製到別處就能開啟、有全部資料。
- **位置與檔名**：`stock.ledger.backup-dir`（預設 `${LEDGER_BACKUP_DIR:G:/ws_2026/stock/data/backups}`，在 `data/` 底下，已被 `.gitignore` 排除）；檔名 `<資料庫檔名去掉 .db>-<yyyyMMdd-HHmmss>.db`（台北時間），例如 `portfolio-ledger-20261204-090030.db`。資料夾不存在就建立。
- **保留**：`stock.ledger.backup-keep`（預設 30）份。超過時依檔名的時間刪掉最舊的；只刪符合這個檔名格式的檔案，其他檔案不動。
- **備份失敗**（例如資料夾寫不進去）：這次**不寫入**。網頁回 503，訊息含「無法備份資料庫，這次沒有存」與原因；自動記錄略過並記 WARN（同一個原因只記一次）。
- log 只印備份檔路徑，不印內容。

### 8. 每日總資產自動記錄（Q3）

- 新排程（名稱是建議：`task/LedgerDailyAssetScheduler`），`stock.ledger.daily-assets.cron`（預設 `0 10 16 * * MON-FRI`）、`stock.ledger.daily-assets.zone`（預設 `America/New_York`）；`stock.ledger.daily-assets.enabled`（預設 true）是 false 時不存在。一次性 profile 和其他排程一樣不會跑（`stock.scheduling.enabled: false`）。
- 每一輪：
  1. 日期 ＝ 注入的 `Clock` 的美東日期。不是交易日（`TradingCalendar.isTradingDay`）→ 不做事。
  2. 資料庫不存在 → 不做事（INFO 只記一次），不建立資料庫。版本不認得或不是 SQLite → 不碰檔案，WARN 只記一次。
  3. 沒有網頁記帳旗標 → 不做事（INFO）。這時 Calc 仍是帳本的主檔，每日總資產請在 Calc 記。
  4. 每日總資產已經有這一天 → 不動（手動輸入的優先，也不修改）。
  5. 用和 `GET /api/ledger` 相同的資料與算法算 Dashboard：總資產 (USD) 是 `null`（有持股沒有現價）→ 略過並 WARN。持有中、沒有手動價格的股票，`prices` 的更新時間要在**當天美東 09:30 之後**，否則當作舊價格，略過並 WARN。
  6. 新增一列：日期、收盤總資產 (USD) ＝ 總資產 (USD)、(TWD) ＝ 總資產 (TWD)、備註「自動記錄」。位置同 3.4。前面先備份（第 7 節），`revision` 加 1，**不改** `web_edited_at`。
- 排程沒跑到的日子（例如主程式沒開）不補記，可以在網頁手動補。
- 不發 Telegram。任何例外都不能傳出排程方法。log 不印金額。

### 9. 持股快照寫進 SQLite（Q9）

- `AfterCloseReportScheduler` 產生持股快照的同一輪，把「持股」工作表的每一列也寫進 `holdings_snapshots`：22 欄和 `ReportExporter.holdingsSheets` 的「持股」工作表相同（日期、代號、持有股數、平均成本、收盤、當日漲跌、市值、成本、未實現損益、報酬率、權重、ATR、停損線、距停損（×ATR）、停利線、距停利（×ATR）、MA20、MA50、趨勢、下次財報、財報剩餘天數、備註）。欄名由 DEV 決定，寫進 dev-notes。
  - 數字存 `REAL`（BigDecimal 轉 double），空白存 `NULL`，日期存 `yyyy-MM-dd`。主鍵（日期、代號）。
  - 同一天再跑一次：先刪掉那一天的列再寫入（和 Excel 取代同一天的列相同），其他日期不動。
  - 「合計」工作表不存（可以從這些列算出來）。
- 什麼時候寫：和 Excel 相同的條件（有持股、不是休市）。Excel 寫入失敗不影響資料庫，資料庫寫入失敗也不影響 Excel 與之後的 `signalLog.updateReturns`；任何例外都不能傳出排程方法。
- 資料庫不存在 → 只寫 Excel，不建立資料庫（INFO 只記一次）。版本不認得 → 不碰檔案，WARN 只記一次。
- 不改 `revision`、`web_edited_at`，不觸發備份。持股的來源仍是 `portfolio-now.xlsx`（階段 4 才改）。log 不印金額。
- **歷史快照不匯入**（Q9 建議）：資料庫從 2b 上線後開始累積，`holdings-snapshot.xlsx` 照常輸出、保有全部歷史。

### 10. 網頁 `reports/portfolio-now.html`

#### 10.1 由主程式開啟時（`http:`）
- 可以編輯的地方：Transactions（交易明細）、Settings（一般設定與股票清單）、Daily Assets、Performance（各月的期末總資產：有值可以改或刪除，空白的月份可以新增）。總覽、Holdings、Cash Flow、現價只能看。**算出來的欄位一律不能編輯**。
- 表單：
  - 新增與修改用表單（或表格內編輯，由 DEV 決定）；類型用下拉選單（8 種）；Ticker 提供股票清單的選項；新增時日期預設今天（本機日期）；手續費預設值見 3.1。
  - **修改只送出改過的欄位**；沒改的欄位不送，所以不會因為畫面的四捨五入或百分比顯示改到原本的數字。
  - 型別：數字欄送 JSON 數字（空白送 `null`）；目標配置在畫面上用百分比輸入，送出時除以 100。帳戶、Exchange、名稱/分類、策略、備註、Order ID 等欄位：使用者改過的值，符合一般數字格式（`^-?(0|[1-9]\d*)(\.\d+)?$`）送數字，否則送字串（`00123` 是字串）；清空送 `null`。
  - 刪除前確認，對話框寫出是哪一列（例如日期、類型、Ticker）。
- **第一次網頁記帳**（`source.webEditedAt` 是 `null`）：送出前確認一次，說明「存了之後，ledger-import 不能再用 xlsx 覆蓋資料庫；之後在 Calc 改的內容不會進資料庫；買賣訊號仍讀 portfolio-now.xlsx」。取消就不送。
- 回應處理：
  - 200：顯示「已儲存」與 `warnings`，重新讀 `/api/ledger`。
  - 400、409（其他）、503、連不上：顯示訊息，**表單保留使用者輸入的內容**。
  - 409 `conflict`：顯示訊息並重新讀取，表單保留。
  - 409 `oversold`：確認對話框列出超賣的列，確定後同一個請求加 `allowOversell: true` 再送一次。
- 每 30 秒的自動更新**不能關掉或蓋掉正在編輯的表單**。
- 頁首狀態列加「最後一次網頁記帳」（本機時間）。有網頁記帳旗標時，頁首固定顯示：「買賣訊號仍讀 portfolio-now.xlsx：在網頁記的交易也要在 Calc 記一次，訊號才會用到新的股數與均價」（C3）。
- 寫入固定寫成 `fetch('/api/ledger/edit', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: … })`。

#### 10.2 直接點開檔案（`file:`）
- 離線唯讀檢視照舊，沒有任何編輯功能。

#### 10.3 對外連線限制（`PortfolioWebPageTest`）
- `<meta>` 的 CSP 和 2a 相同（`connect-src 'self'` 已經允許送到主程式本身）。
- 禁用字串和 2a 相同，只拿掉 `method:`：`method:` 每一處都要是 `method: 'POST'`，而且只出現在第一個參數是 `'/api/ledger/edit'` 的 `fetch(` 裡。`fetch(` 的第一個參數仍然都要是 `'/api/` 開頭的字串。
- `http://`、`https://` 的限制、`onlyReadsFiles` 不變，不能放寬到外部網址。

### 11. 文件
- `TRADING_GUIDE.md`：
  - §2.13 改名「用網頁看帳與記帳」：怎麼新增、修改、刪除；算出來的欄位只能看；改過去的交易會全部重算、手續費是固定金額；超賣要再確認；「資料已經被改過」怎麼辦；第一次網頁記帳的後果（匯入工具擋下、Calc 的修改不會進資料庫）；雙邊記帳提醒（C3）；每日總資產自動記錄（時間、條件、備註「自動記錄」、可以改）；備份（位置、份數、怎麼還原：關閉主程式 → 把資料庫檔移走 → 把備份檔複製成 `portfolio-ledger.db`）；寫入介面只接受本機網頁的 JSON、網頁不能被其他網站內嵌。2a 的「目前只能看，不能新增或修改」「帳本仍在 Calc 裡記」改掉。
  - §2.12「重新匯入」：有網頁記的帳之後會停止（訊息與處理方式）；持股快照會帶到新資料庫。
  - §2.8：`holdings-snapshot.xlsx` 那一列註明也寫進資料庫。
  - §2.6：註明 2b 期間持股仍讀 `portfolio-now.xlsx`，網頁記的交易不影響訊號（C3）。
  - §9：主表加 `stock.ledger.backup-dir`、`stock.ledger.backup-keep`、`stock.ledger.daily-assets.enabled`、`.cron`、`.zone`；環境變數加 `LEDGER_BACKUP_DIR`。預設值和 `application.yml` 一致。
- `README.md`：第 4 節網頁段落（可以記帳）、第 5 節加 `LEDGER_BACKUP_DIR`、第 6 節重新匯入被擋下的情況。
- `CLAUDE.md` 不改（`data/` 已在「不要提交」清單）。

## 範圍外

- 階段 3 匯出 xlsx、階段 4 主程式改讀 SQLite 與停用 CSV。訊號、持股快照的持股、模擬交易仍讀 `portfolio-now.xlsx`。
- 在網頁看持股快照、匯入 `holdings-snapshot.xlsx` 的歷史（Q9）。
- 復原（undo）、修改歷史紀錄：靠每日備份。
- 拖拉排序、批次匯入或貼上多筆；同一天的先後要改時，刪掉重新新增（Q27）。
- 編輯 `prices` 表（現價由排程寫入；要固定價格用股票清單的手動價格）。
- 自動記錄補記沒跑到的日子；新的 Telegram 訊息；`reports/` 的 Excel 報表格式；CSV。
- 登入或密碼、HTTPS。

## 驗收條件

### 共同測試資料
- **範例帳本**：2a spec「共同測試資料」的範例帳本（階段 1 共同範例 13 筆交易、AAA / BBB 股票清單、設定、期末總資產 2026-01 = 10,200、2026-02 = 9,800、三筆每日總資產、一筆 Order ID 是文字 `00123`），資料庫版本 3、`revision` 0、沒有 `web_edited_at`；`prices` AAA = 13、BBB = 20，更新時間 `2026-12-04T00:59:00Z`。
- 交易 seq 1～13 依序對應階段 1 spec 共同範例表的第 6～18 列（seq 2 = BUY AAA 100 @10、seq 3 = BUY AAA 50 @12、seq 4 = SELL AAA 60 @13、seq 13 = SELL BBB 10.5 @22）。
- `Clock` = `2026-12-04T01:00:30Z`（台北 09:00:30），另有註明的除外。數字容許誤差 1e-6。
- 寫入請求預設：真的 Tomcat 隨機埠（同 2a `LedgerWebServerTest`），`Host: localhost:<埠>`、`Origin: http://localhost:<埠>`、`Content-Type: application/json`、`revision` 是目前的值；備份資料夾在 `@TempDir`。
- 「資料庫不變」＝ 用 SQLite 讀出全部資料表與 `meta`，和請求前相同。

### 寫入介面的安全
- AC-1：Origin。下列寫入請求都回 403、資料庫不變、回應不含網頁標題與帳本資料：沒有 `Origin`；`Origin: null`；`https://evil.example`；`http://localhost:<埠>.evil.example`；`http://localhost:<別的埠>`；`https://localhost:<埠>`；`Host: localhost:<埠>` 配 `Origin: http://127.0.0.1:<埠>`；`Host: evil.example` 配 `Origin: http://evil.example`。`Host: 127.0.0.1:<埠>` 配 `Origin: http://127.0.0.1:<埠>` → 200。
- AC-2：只收 JSON。`Content-Type` 是 `text/plain`、`application/x-www-form-urlencoded`、`multipart/form-data`、沒有 → 415；`application/json;charset=UTF-8` → 200。內容是 `abc`、`[]`、缺 `revision`、最外層多一個 `"foo"`、`row` 裡有 `"realized"`、`row` 裡有 `"seq"` → 400。全部資料庫不變。
- AC-3：網址、方法、CORS、內嵌：
  - 寫入網址的 GET、PUT、PATCH、DELETE → 405；`POST /`、`POST /api/ledger` 仍是 405（2a `readOnly` 照樣通過）；`/api/ledger/edit/`、`/api/ledger/edit%2f..`、`/api/ledger/x` → 404。
  - `OPTIONS /api/ledger/edit` 帶 `Origin: https://evil.example`、`Access-Control-Request-Method: POST` → 回應沒有任何 `Access-Control-Allow-*`。
  - `GET /`、`GET /api/ledger`、一次 200 的寫入、一次 403、一次 404 的回應都有 `X-Frame-Options: DENY`，以及含 `frame-ancestors 'none'` 的 `Content-Security-Policy` 標頭。
- AC-4：非預期的例外：讓計算或資料讀取丟出 `IllegalStateException("AAA 123.45")`（用注入或測試替身）→ `GET /api/ledger` 與寫入都回 503，內容正好是第 4 節的固定訊息，不含 `AAA`、`123.45`；寫入時資料庫不變。連續兩次請求，log 只有一行 WARN，含 `IllegalStateException`，不含 `123.45`。

### 寫入規則
- AC-5：新增交易：
  - `add` `{"date":"2026-01-12","type":"buy","ticker":" aaa","shares":10,"price":11,"fee":0.011}` → 200，回應 `revision` 1、`seq` 4。之後 `GET`：交易 14 筆；第 4 筆類型 `BUY`、Ticker `AAA`、交易後均價 10.69756875；原本的 SELL AAA（現在第 5 筆）交易前股數 160、交易前均價 10.69756875、已實現損益 137.345875、交易後股數 100；持股 AAA 100 股；現金餘額 8,597.838。
  - `add` `{"date":"2026-03-10","type":"BUY","ticker":"CCC","shares":1,"price":5,"fee":0}` → 200，`warnings` 有一則含 `CCC` 與「不在股票清單」；`holdings` 沒有 CCC。
- AC-6：修改過去的交易：
  - `update` seq 3 `{"price": 11}` → seq 3 手續費仍是 0.6、交易後均價 10.344；seq 4 已實現損益 158.56；持股 AAA 平均成本 10.344、成本基礎 930.96；Dashboard 已實現損益 179.119、現金餘額 8,757.849。其他欄位（帳戶、備註、Order ID…）不變。
  - `update` seq 13（SELL BBB，2026-03-05）`{"date":"2026-02-11"}` → 這一列移到 BUY BBB（2026-02-10）的下一列，交易的日期由舊到新；BBB 已實現損益仍是 20.559。
- AC-7：超賣：
  - `delete` seq 2 → 409，`oversold` 有 `{"date":"2026-01-20","ticker":"AAA"}`，資料庫不變。同一個請求加 `allowOversell: true` → 200；那一列「檢查」是「⚠ 超賣」、交易後股數 −10、交易後均價 0、已實現損益 58.48；`warnings` 提到超賣。
  - 接著 `update` 那一列 SELL 的備註（不加 `allowOversell`）→ 200（超賣列數沒有變多）。
  - 範例帳本 `update` seq 13 `{"date":"2026-02-09"}`（賣出移到買進之前）→ 409，`oversold` 有 BBB。
  - `delete` seq 4（SELL）→ 200，不需要確認。
- AC-8：交易的檢查（每一項都是 400、資料庫不變、訊息指出欄位）：缺日期；日期 `2026-02-30`；日期 `2026/01/05`；缺類型；類型 `SPLIT`；BUY 沒有 Ticker；BUY 股數 0、−1、`"10"`（字串）；BUY 沒有成交價；成交價 −1；DEPOSIT 沒有金額；DIVIDEND 沒有 Ticker；手續費 `1e400`；`update` 不存在的 seq 99。
- AC-9：股票清單：
  - `add` `{"ticker":"ccc"}` → 200；`stocks` 3 筆、最後一筆 `CCC`；`holdings` 依序 AAA、BBB、CCC，CCC 持有 0 股、已實現損益 9.89；Dashboard 已實現損益 169.009；`missingPrices` 是空陣列。
  - `add` `" aaa"`、`""`、`123`（數字）→ 400。
  - `delete` AAA、`update` AAA 的 Ticker 為 `AAB` → 409，訊息含 `AAA` 與「持股」，資料庫不變。
  - `delete` BBB → 200，`warnings` 含 `BBB` 與「已實現損益」；`holdings` 只有 AAA；Dashboard 已實現損益 138.56。
  - `update` AAA `{"targetAllocation": 0.5}` → AAA 配置差異 0.5。
  - 上面每一次寫入之後：`holdings` 與 `stocks` 筆數相同，第 i 筆的 Ticker 相同。
- AC-10：一般設定：
  - 手續費率改 0.002 → seq 2 手續費仍是 1、seq 3 仍是 0.6；AAA 實質未實現損益 206.70；`feeRate` 0.002。
  - 刪除手續費率、把手續費率的標籤改掉、新增標籤「手續費率（新）」→ 400。新增 `{"label":"自訂","value":"abc"}` → 200、在最後一列；再新增一次「自訂」→ 400。
  - 手動匯率改 `null` → 有效匯率 31；改 0、−1、`"abc"` → 400。手續費率改 1 → 400。
  - 績效起始月份改 `"2026-02"` → `cashFlow` 24 個月從 2026-02 開始，2026-02 的累計淨投入 −500；改 `"2026-13"` → 400。
- AC-11：每日總資產：
  - `add` `{"date":"2026-02-19","totalUsd":9650}` → 4 筆，依日期排列；新的一筆較前一日增減 50、(%) 0.005208333。
  - `add` `{"date":"2026-02-14","totalUsd":9900}` → 放在 2026-02-13 與 2026-02-17 之間。
  - `add` 2026-02-17 → 400（日期重複）。
  - `update` 2026-02-17 那一列 `{"note":"出金"}` → 收盤總資產 (USD) 仍是 9,550，備註是字串。
  - `delete` 2026-02-17 那一列 → 2026-02-18 的較前一日增減是 100。
- AC-12：每月期末總資產：
  - 範例帳本 `GET` 的 `monthlyAssets` 有 2 筆（2026-01、2026-02）。
  - `add` `{"month":"2026-03","totalUsd":9900}` → `performance` 2026-03 投資損益 100、月報酬率 0.010204082。
  - `update` 2026-01 為 10,300 → 2026-01 投資損益 300、月報酬率 0.03；2026-02 投資損益 0。
  - `delete` 2026-02 → 2026-02 投資損益 `null`、月報酬率 0。
  - `add` 2026-01（重複）、月份 `"2026-1"`、`totalUsd` 是 `null` → 400。
- AC-13：型別與部分修改：
  - `update` Order ID 是 `00123` 的那一列 `{"note":"x"}` → Order ID 仍是字串 `00123`。
  - `update` 備註是 −500 的每日總資產 `{"totalUsd":9560}` → 備註仍是數字 −500。
  - 新增交易的備註送 `"-500"`（字串）→ 讀回是字串；送 `-500`（數字）→ 讀回是數字。帳戶送 `"  "` → 讀回 `null`。
- AC-14：`revision`：
  - 第一次寫入（`revision` 0）→ 回應 `revision` 1，`GET` 的 `revision` 1。
  - 再用 `revision` 0 寫入 → 409，`conflict` 是 true，資料庫不變。
  - 現價寫入、持股快照寫入之後 `revision` 不變（AC-22、AC-24 也檢查）。
- AC-15：版本、資料庫狀態、等鎖：
  - 版本 1（階段 1 格式）與版本 2（2a 格式）的資料庫各寫入一次 → 200；`user_version` 3、`prices` 與 `holdings_snapshots` 存在，除了這次的修改，其他資料表和寫入前相同。
  - 2a 的現價寫入測試（2a AC-11）遇到版本 1 → 升到 **3**（2a 斷言的版本號改成 3）。
  - `user_version` 4 → 寫入與 `GET` 都是 503，檔案位元組不變。
  - 資料庫不存在 → 寫入 503，訊息含「請先執行 ledger-import.bat」；資料夾與檔案都沒有被建立。
  - 另一個連線先拿到寫入鎖、1 秒後才 commit → 這段時間送出的寫入等到鎖放開後成功（200），5 秒內完成。
- AC-16：log：AC-5～AC-14 的請求期間擷取 web 與帳本相關類別的 log，找不到 `10.344`、`158.56`、`137.345875`、`8757.849`、`9877.849`、`AAA`、`CCC`、`00123`。每次成功寫入剛好一行 INFO，含資料表與動作。
- AC-17：讀取介面：
  - 範例帳本：`revision` 0、`source.webEditedAt` 是 `null`、`feeRate` 0.001；`transactions[i].seq` 依序是 1～13；`stocks`、`settings`、`dailyAssets` 每一列都有 `seq`；`monthlyAssets` 2 筆。
  - 一次寫入之後：`source.webEditedAt` 是 `2026-12-04T01:00:30Z`。
  - 2a AC-8 的「xlsx 比匯入新」情境（xlsx 修改時間晚 1 小時）：沒有網頁記帳旗標 → 照 2a 提醒；有旗標 → `workbookNewer` 是 false，`warnings` 沒有含「重新匯入」的那一則。

### 匯入工具
- AC-18：擋下覆蓋：
  - 版本 3、`web_edited_at` = `2026-12-04T01:00:30Z` 的資料庫，`replace=true` → 結束碼 1，訊息含「網頁記的帳」、`2026-12-04 09:00:30`、資料庫路徑、「移到別的資料夾」；資料庫位元組不變；資料夾裡沒有 `.bak-` 檔、暫存檔（含 `-journal`、`-wal`、`-shm`）；報表資料夾沒有這次的核對報表。
  - 同一個資料庫 `replace=false` → 同樣的訊息，不是「資料庫已存在」。
  - 匯入期間才出現旗標：版本 3、沒有旗標的資料庫，在 `imported()` 這個測試掛勾裡替舊資料庫寫入 `web_edited_at` → 結束碼 1，同樣的訊息；舊資料庫保有掛勾寫入的內容，沒有 `.bak-` 檔、暫存檔、核對報表。
  - `user_version` 4 的資料庫 → 結束碼 1，訊息含版本；位元組不變。
  - 版本 2 的資料庫 `replace=true` → 照 2a AC-15 成功換檔，新資料庫是版本 3。
- AC-19：新資料庫與帶過去的快照：
  - 匯入範例帳本 → `user_version` 3、`journal_mode` 是 `wal`、`meta` 的 `revision` 是 `0`、沒有 `web_edited_at`、`prices` 與 `holdings_snapshots` 存在而且是空的。
  - 舊資料庫是版本 3、沒有旗標、`holdings_snapshots` 有 2 列（2026-12-02 與 2026-12-03 的 AAA）、`prices` 有 1 列，`replace=true` → 新資料庫的 `holdings_snapshots` 是同樣的 2 列（每一欄相同）、`prices` 是空的、交易是 xlsx 的內容；備份檔單獨開啟也有這 2 列。

### 備份
- AC-20：
  - 第一次寫入 → 備份資料夾有 `portfolio-ledger-20261204-090030.db`；單獨複製到別的資料夾開啟：交易 13 筆、`revision` 0（寫入前的內容）。
  - `Clock` 加 1 小時再寫入 → 沒有新的備份檔。`Clock` = `2026-12-04T16:00:00Z`（台北 12-05 00:00:00）再寫入 → 多一個 `portfolio-ledger-20261205-000000.db`。
  - 備份資料夾先放 30 個 `portfolio-ledger-20261101-090000.db`～`portfolio-ledger-20261130-090000.db`（假內容）與 `readme.txt` → 寫入後符合格式的備份檔是 30 個，`20261101` 那個被刪掉，`readme.txt` 還在。
  - 備份資料夾不存在 → 自動建立並備份。
  - `stock.ledger.backup-dir` 指向一個檔案（寫不進去）→ 寫入回 503，訊息含「無法備份」，資料庫不變。
  - 現價寫入、持股快照寫入 → 備份資料夾沒有新檔。

### 每日總資產自動記錄
- AC-21：`Clock` = `2026-12-04T21:10:00Z`（美東週五 16:10，台北 12-05 05:10:00）；範例帳本加上 `web_edited_at`；`prices` AAA = 13、BBB = 20，更新時間 `2026-12-04T20:59:00Z`。
  - 跑一輪 → 每日總資產多一列，排在最後：2026-12-04、9,877.849、316,091.168、備註「自動記錄」；`revision` 加 1；`web_edited_at` 不變；備份資料夾有 `portfolio-ledger-20261205-051000.db`。再跑一輪 → 不變。
  - 2026-12-04 已經有手動輸入的一列（不同的數字）→ 那一列不變，沒有新增。
  - 沒有 `web_edited_at` → 資料庫不變，沒有備份檔。
  - AAA 的更新時間是 `2026-12-03T20:59:00Z` → 不新增；跑兩輪 WARN 只有一行。刪掉 AAA 的 `prices` 列 → 不新增。
  - `Clock` = `2026-12-25T21:10:00Z`（休市）、`2026-12-05T21:10:00Z`（週六）→ 不新增。
  - 資料庫不存在 → 沒有建立任何檔案；`user_version` 4 → 位元組不變。以上都不丟出例外。
  - log 找不到 `9877.849`、`316091.168`。
  - `application.yml` 有 `stock.ledger.daily-assets.enabled`、`.cron`、`.zone`、`stock.ledger.backup-dir`、`stock.ledger.backup-keep`，值和第 7、8 節相同；`enabled=false` 時排程不存在。

### 持股快照
- AC-22：`Clock` = `2026-12-04T21:35:00Z`；用 `AfterCloseReportSchedulerTest` 那一類的假 xlsx（AAA、BBB 持有中）與假日 K（含 2026-12-04）；資料庫版本 3。
  - 跑 `afterClose()` → `holdings_snapshots` 有 2026-12-04 的 2 列；每一列 22 欄都和同一輪 `holdingsSheets` 產生的「持股」列相同（數字誤差 1e-9，空白是 NULL，日期是 `yyyy-MM-dd`）。既有的 `AfterCloseReportSchedulerTest`、`ReportExporter` 測試全部通過（Excel 不變）。
  - 收盤價不同再跑一次 → 2026-12-04 仍是 2 列、數字是新的；先放好的 2026-12-03 列不變。
  - 沒有當日日 K（休市）→ 沒有新的列。
  - 資料庫不存在 → Excel 照常寫出，沒有建立資料庫，跑兩輪 INFO 只有一行。`user_version` 4 → Excel 照常，位元組不變，WARN 只有一行。版本 2 → 升到 3 並寫入。
  - Excel 寫不進去 → 資料庫照常寫入；資料庫檔是隨機位元組 → Excel 照常寫出。兩種情況 `signalLog.updateReturns` 都有被呼叫，`afterClose()` 沒有丟出例外。
  - `revision`、`web_edited_at` 不變，沒有備份檔；log 找不到假資料的收盤價。

### 網頁
- AC-23：`PortfolioWebPageTest`：CSP 和 2a 相同；10.3 的規則：`method:` 只有 `method: 'POST'`，而且只在 `fetch('/api/ledger/edit'` 裡；每個 `fetch(` 的第一個參數以 `'/api/` 開頭；其他禁用字串、`http(s)://` 限制、`onlyReadsFiles` 照舊。
- AC-24：網頁行為（沒有離線測試可以跑，QA 讀程式碼逐項確認第 10 節）：可以編輯的分頁與欄位、算出來的欄位不能編輯；修改只送改過的欄位；型別規則（數字、目標配置百分比、一般數字格式送數字、`00123` 送字串）；手續費預設值；刪除確認；第一次網頁記帳的確認；200、400、409（`conflict`、`oversold`）、503、連不上的處理與表單保留；自動更新不蓋掉表單；頁首的最後一次網頁記帳與雙邊記帳提醒；`file:` 模式沒有編輯功能。

### 測試與文件
- AC-25：新測試全部離線（`@TempDir`、`Clock.fixed`、隨機埠或 MockMvc，不連網、不發 Telegram、不含真實資料、不依賴主程式）。`mvn test` 結束碼 0。既有測試的斷言只允許改這幾類：版本號 2 → 3、`PortfolioWebPageTest` 的 `method:` 規則、白名單多一個寫入網址、建構子改變而要調整呼叫方式；其他不動。
- AC-26：`TRADING_GUIDE.md` §2.6、§2.8、§2.12、§2.13、§9 與 `README.md` 第 4、5、6 節依第 11 節更新；§9 的預設值和 `application.yml` 一致。

## 補充驗測（啟動主程式，不是 AC；條件見「工作位置與啟動限制」）

由 QA（或 DEV 自測）在離線測試全部通過後做，結果寫進 qa-report。用暫存資料庫，不動正式資料庫：
1. 確認 8080 沒被佔用 → 依條件 3、4 設好環境變數啟動主程式。
2. 瀏覽器開 `http://localhost:8080/`：第一次記帳的確認、新增一筆 BUY（手續費預設值）、修改、刪除、造成超賣時的確認、每日總資產與期末總資產的新增，畫面數字跟著更新；開兩個分頁各改一次，後改的那個出現「資料已經被改過」。
3. curl 送不帶 `Origin`、`Content-Type: text/plain` 的寫入 → 403、415。
4. 暫存的備份資料夾出現當天的備份檔；對暫存資料庫跑 `ledger-import.ps1`（`LEDGER_IMPORT_REPLACE=true`）→ 被擋下。
5. 停止主程式，告訴使用者已經停止。刪除暫存資料夾。

## 合併後請使用者確認（不是 AC，QA 不用做）

1. 決定開始在網頁記帳時：第一次存檔會跳出確認，存了之後 `ledger-import` 不能再覆蓋。建議當天先在 Calc 存檔、重新匯入一次，再開始在網頁記帳。
2. 依 C3 的決定，在網頁記的交易也在 Calc 記一次（到階段 4 為止）。
3. 第一個交易日收盤後（美東 16:10，台北早上 5:10；美國夏令時間是 4:10）Daily Assets 出現「自動記錄」那一列；`data/backups/` 有當天的備份。

## 影響範圍

- **類別**（名稱是建議）：
  - `web/LocalOnlyFilter`：白名單加寫入網址、Origin 與 `Content-Type` 檢查、防內嵌標頭。`web/LedgerWebController`：寫入介面、非預期例外回 503 固定訊息。
  - `service/ledger/`：新增寫入（檢查、位置、超賣、`revision`）與備份；修改 `LedgerStore`（版本 3、`holdings_snapshots`、`meta` 新鍵）、`LedgerDatabase`（各種寫入共用的升級）、`LedgerApi`（第 4 節）、`LedgerImporter`（第 6 節）。`LedgerCalculator` 的算法不變。
  - `task/AfterCloseReportScheduler`：快照寫進資料庫。新增 `task/LedgerDailyAssetScheduler`。
  - 網頁：`reports/portfolio-now.html`（第 10 節）。
  - 測試：新增寫入、備份、自動記錄、快照的測試；修改 `PortfolioWebPageTest`、`LedgerWebServerTest`、`LedgerApiTest`、`LedgerImporterTest`、`LedgerDatabaseTest`、`PortfolioPriceLedgerTest`、`AfterCloseReportSchedulerTest`（AC-25 允許的範圍）。
- **設定**：`application.yml` 新增 `stock.ledger.backup-dir`、`stock.ledger.backup-keep`、`stock.ledger.daily-assets.enabled`、`.cron`、`.zone`。其他 profile 不改。`.gitignore` 不用改（`/data/`、`*.db` 已排除）。
- **訊息與報表**：沒有新的 Telegram 訊息；Excel 報表與 CSV 不變；資料庫多 `holdings_snapshots` 表。
- **文件**：`TRADING_GUIDE.md` §2.6、§2.8、§2.12、§2.13、§9；`README.md` 第 4、5、6 節。

## 待確認問題

2b 沒有未決定的問題。

**已決定**：2026-12-04 使用者回覆「全部照建議」（由主 session 轉述，範圍是 C3、C4、Q3、Q6、Q9、Q25、Q26）。規格內容不用改。
- Q9：使用者先問「歷史持股是指哪一個文件的哪個 sheet」，主 session 回答是 `reports/holdings-snapshot.xlsx` 的「持股」工作表之後，使用者才回覆「全部照建議」。所以定案是：不匯入這個工作表的歷史，資料庫從 2b 上線後開始累積。
- C3 接受雙邊記帳（到階段 4 為止）；C4 補充驗測用範本匯入的暫存資料庫不用先問；Q3、Q6、Q25、Q26 照建議。
- Q27～Q31（SD 決定）使用者沒有反對，定案。

以下是使用者確認前的原文，保留供對照：

**要使用者決定（規格已照建議寫；選別的再改規格）**
- **C3 雙邊記帳**：買賣訊號、持股快照的持股、模擬交易到階段 4 才改讀資料庫。開始在網頁記帳之後、階段 4 之前，交易要在網頁和 Calc **各記一次**，否則賣出訊號會用舊的股數與均價。（建議：接受。階段 4「新舊並行、每天比對」本來就需要兩邊都有資料；網頁記帳開始後頁首固定提醒。不想雙邊記帳的話，可以等階段 4 完成再開始用網頁記帳，這段期間照 2a 用 Calc 記帳、重新匯入。）
- **C4 補充驗測用暫存資料庫**：在這個 branch 啟動主程式實測寫入時，用 `portfolio-now-template.xlsx` 匯入到 repo 以外的暫存資料庫，不動 `data/portfolio-ledger.db`。這算不算需求文件說的「建立資料庫要先問」？（建議：不算，可以直接做，因為不含真實資料、不碰正式檔案；碰正式資料庫的任何寫入仍要先問。）
- **Q3 每日總資產自動記錄**：（建議：要。美東交易日 16:10 記一次；日期用**美東交易日**（和持股快照相同）；只在開始網頁記帳之後才記，之前 Calc 是主檔；那一天已經有紀錄就不動；有持股沒有現價或現價不是當天的就略過；備註寫「自動記錄」；沒跑到的日子不補。選項：不要自動記錄 → 刪第 8 節與 AC-21；日期改用台北日期；時間改別的。）
- **Q6 備份**：（建議：每天（台北日期）第一次寫入帳本資料前備份一次，留 30 份，放 `data/backups/`（已被 git 排除），**備份失敗就不寫入**。選項：份數、位置；備份失敗時照樣寫入、只警告。）
- **Q9 舊的持股快照**：（建議：**不匯入**歷史，資料庫從 2b 上線後開始累積，`holdings-snapshot.xlsx` 照常保有全部歷史；重新匯入時把舊資料庫的快照帶到新資料庫；只存「持股」工作表，「合計」可以算出來。選項：匯入歷史 → 匯入工具同時讀 `reports/holdings-snapshot.xlsx` 的「持股」工作表，要多定義格式不對時的處理。）
- **Q25 超賣**：需求說「擋下或警告」。（建議：**先擋下，網頁列出會超賣的列，使用者確認後才存**。選項：A 一律擋下、不能存；B 只警告、直接存。）
- **Q26 匯入工具擋下覆蓋後的出路**：（建議：**不提供**強制覆蓋的參數；訊息請使用者自己把資料庫檔移到別處再匯入，避免一個環境變數就蓋掉網頁記的帳。選項：加 `LEDGER_IMPORT_DISCARD_WEB_EDITS=true` 這類參數。）

**SD 依需求與現有規則決定（使用者可以反對）**
- Q27 新增交易的位置：依日期插入，同一天放在最後；改日期時重新放；同一天要調順序就刪掉重新新增，不做拖拉排序。理由：需求文件說同一天的先後會影響均價、匯入時保留列順序，這個規則讓照時間順序輸入的人不用管順序。
- Q28 輸入檢查：類型只能選 8 種；BUY、SELL 要有 Ticker、股數 > 0、成交價；DIVIDEND 要有 Ticker 與金額；出入金等要有金額；Ticker 存大寫；不在清單的 Ticker 照存並提示（現有帳本的行為）。
- Q29 股票清單：還有持股的股票不能刪除或改代號；0 股的可以，但提示已實現損益與股息不再計入 Dashboard（現有帳本的規則）。四個必要設定不能刪除或改名，其他設定的標籤不能含這四個名稱。
- Q30 同時修改：用資料庫的 `revision` 擋下根據舊畫面送出的修改（另一個分頁、自動記錄），請使用者重新整理。
- Q31 資料庫版本 3：多 `holdings_snapshots` 表與 `meta` 的 `revision`、`web_edited_at`；主程式任何寫入都把版本 1、2 升到 3。

## 變更紀錄
- 2026-12-04 初版
- 2026-12-04 使用者回覆「全部照建議」：C3、C4、Q3、Q6、Q9、Q25、Q26 定案；Q27～Q31 沒有反對，定案。規格內容不變
- 2026-12-04 驗收時由 SD 補記（不新增、不修改 AC）：
  - 補充驗測（啟動主程式）這一輪沒有做：主程式會發真的 Telegram，主 session 請 DEV、QA 都不做，之後由使用者決定。
  - DEV 自己決定、SD 接受的處理：
    - `stock.ledger.backup-dir` 空白時用資料庫旁邊的 `backups`；`backup-keep` 小於 1 時當作 1。
    - 寫入內容超過上限回 400「內容太大」。
    - 寫入網址的 `OPTIONS` 回 405（JSON），仍然沒有 CORS 標頭。
    - `EncodedSlashCustomizer`：讓 `%2F` 交給 filter 回 404。
    - 每次寫入都把那張表的 seq 重新編成 1、2、3…。
    - 格式檢查在備份之前；需要讀資料庫的檢查（重複、超賣、revision）在備份之後。
