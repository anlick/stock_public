# 美股帳本改用 SQLite：階段 4「主程式改讀 SQLite，舊檔退場」

需求來源：`docs/tasks/20261203-sqlite-ledger/requirement.md`（以下簡稱「需求文件」）的**階段 4**、「排程的讀寫」表、「限制與注意事項」、待確認 Q7。
基礎：階段 1（`docs/tasks/20261203-ledger-import/`）、2a（`docs/tasks/20261204-ledger-web/`）、2b（`docs/tasks/20261204-ledger-edit/`，以下簡稱「2b spec」）、3（`docs/tasks/20261204-ledger-export/`，以下簡稱「階段 3 spec」）。四個階段都已合進 `master`；`master` 另有 `458fef6`（`ledger-reimport.bat`）。

> repo 是公開的：規格、測試、dev-notes、qa-report 都不能出現個人持股、交易、價位或資產數字。本規格的 AAA、BBB、CCC、C01～C12、ZZZ 與所有數字都是虛構的。

## 背景與目的

- 現在買賣訊號、關注清單、持股快照、模擬交易開戶都讀 `portfolio-now.xlsx` 公式**上次存檔的結果**；現價排程寫 `portfolio-now-prices.csv` 給 Calc 的 LivePrices，同一輪也寫進 SQLite（2a）。
- 使用者目前仍在 Calc 記帳，再用 `ledger-reimport.bat` 重新匯入資料庫；網頁可以記帳（2b），但訊號不會用到網頁記的帳，所以網頁記帳就要雙邊記帳（2b C3）。
- 階段 4 讓主程式改讀 SQLite，分三段，**每一段都由使用者改設定決定什麼時候進入**，程式不自己切換：

| 時期 | `stock.ledger.read-from` | 每日比對 | CSV | 在哪裡記帳 |
|---|---|---|---|---|
| **並行期**（合併後的預設） | `xlsx`：訊號照舊讀 `portfolio-now.xlsx` | 開：每天比對 xlsx 和資料庫，不一致就提醒 | 照常 | 網頁為主，Calc 照記一次並存檔（Q7 選 A）；連續 10 次一致後才切換 |
| **切換後** | `sqlite`：訊號讀資料庫 | 不比對（不再讀 xlsx） | 照常（還能切回） | 只在網頁 |
| **退場後** | `sqlite` | 不比對 | 關掉（`PORTFOLIO_NOW_CSV_EXPORT=false`） | 只在網頁 |

- 切回：`read-from` 改回 `xlsx` 就回到舊做法（需求「可以用設定切回讀 xlsx」）。
- 程式**不刪除** `portfolio-now.xlsx` 與 `portfolio-now-prices.csv`，由使用者自己備份後處理。
- 同時處理前面階段留下的事：CSV 與資料庫現價拆開（2a 驗收）、移除 `PortfolioPriceUpdateScheduler`（需求文件「排程的讀寫」）、`portfolio-now.xlsx` 退場後的匯出底稿（階段 3 Q32）、雙邊記帳結束（2b C3）。

## 工作位置與啟動限制（DEV、QA 必讀）

- 專案根目錄是 `G:\ws_2026\stock\.claude\worktrees\sqlite-ledger`，branch `sqlite-ledger`。`CLAUDE.md` 測試指令的 `cd /g/ws_2026/stock` 是 `master`，**照抄會測到錯的程式**，一律換成下面這一段，開工前先確認 branch：

  ```bash
  cd /g/ws_2026/stock/.claude/worktrees/sqlite-ledger && git branch --show-current   # 要印出 sqlite-ledger
  ```
- `G:\ws_2026\stock` 底下 worktree 以外的資料夾是 `master` 與使用者的個人資料，**不要讀、不要列出、不要改**。
  - 唯一的例外是 AC-22（使用者已同意，C6）：DEV 把 `G:\ws_2026\stock\portfolio-now.xlsx` **複製一份**到 repo 以外的暫存資料夾。
  - 真實帳本（`portfolio-now.xlsx`、`portfolio-now-prices.csv`、`data/portfolio-ledger.db`、備份）一律唯讀；只能用副本，副本放在 repo 以外，用完刪除。`data/portfolio-ledger.db` 這次不讀、不複製。
- 不要 commit、push、切換 branch，也不要用 `git stash`（stash 和主資料夾共用）。
- **`CLAUDE.md` 使用者已同意修改**（2026-12-05，Q45）：DEV 只照第 11 節改那四處，其他內容不動（測試指令的 `cd /g/ws_2026/stock` 也不改）。dev-notes 寫「CLAUDE.md 依第 11 節修改（使用者已同意，Q45）」，列出改了哪四處。
- **驗收以離線測試為主**：除了 AC-18、AC-21（QA 讀程式碼）、AC-22（真實帳本，手動）、AC-23～AC-25（文件），其他 AC 都要能用 `mvn test` 完成（`@TempDir`、`Clock.fixed`、隨機埠、程式產生的假資料庫、範本的副本、Telegram 用測試替身）。
  - 單元測試不打真 API、不發 Telegram、不依賴主程式；不能修改 repo 裡的 `portfolio-now-template.xlsx`，要先複製到 `@TempDir`。
- **啟動主程式只做補充驗測**（不是 AC）。條件如下，不符合時先停下來回報主 session：
  1. **啟動前先回報主 session，由主 session 通知使用者**，收到可以啟動的回覆後才啟動。使用者自己的主程式（IntelliJ，`master`）用 8001 埠，可能正在跑。
  2. 啟動前確認 8080 埠沒有被佔用。被佔用就不啟動，回報。
  3. **不能和使用者的主程式重複推播或寫正式檔案**：
     - 設定 `telegram.enabled=false`、`stock.scheduling.enabled=false`、`stock.paper-trading.enabled=false`、`stock.briefing.enabled=false`、`stock.quote-outage.enabled=false`。
     - `LEDGER_DB_FILE`、`LEDGER_BACKUP_DIR`、`REPORT_DIR`、`PORTFOLIO_NOW_FILE`、`PORTFOLIO_NOW_PRICES_CSV`、`LEDGER_EXPORT_BASE_FILE`、`STOCK_LOG_FILE` 全部指向 repo 以外的暫存資料夾。
     - 資料庫用 `ledger-import.ps1` 匯入 `portfolio-now-template.xlsx` 的副本；`PORTFOLIO_NOW_FILE` 指向同一份副本。把 `reports/portfolio-now.html` 複製到暫存的 `REPORT_DIR`。
     - 參數值含空白會讓 `mvn.cmd` 的引號壞掉，用環境變數傳。
  4. 驗測完**停止主程式**，回報主 session 已經停止，由主 session 告訴使用者。dev-notes 或 qa-report 記下啟動與停止的時間、設了哪些環境變數，不寫任何個人資料。刪除暫存資料夾。
  - 實測可以用 curl 或瀏覽器（含無頭瀏覽器）連 `localhost`，不能連到其他網站。

## 名詞

- **讀取來源**：`stock.ledger.read-from`，`xlsx` 或 `sqlite`。決定第 2 節五個地方的持股、股票清單、總資產從哪裡讀。
- **xlsx 那一邊**：`read-from=xlsx` 時程式讀到的內容（`PortfolioSheetReader`：Holdings、Settings 股票清單、Dashboard 的存檔結果），行為和現在相同。
- **資料庫那一邊／網頁帳本**：`read-from=sqlite` 時程式讀到的內容（第 2.1 節），和網頁 `GET /api/ledger` 的數字相同。
- **持有中**：持有股數 > 0。資料庫那一邊由 `LedgerCalculator` 算出，絕對值小於 1e-8 的殘股已經是 0。
- **每日比對**：第 3.2 節的排程，每個美東交易日一次，結果存進資料庫。
- **即時比對**：第 3.3 節，網頁每次拿帳本資料時算的比對。
- **連續一致次數**：資料庫裡的每日比對紀錄依日期由新到舊數，遇到第一筆不一致就停，前面一致的筆數。沒有紀錄的日子（主程式沒開、無法比對）不算，也不中斷。

## 需求

### 1. 設定（`application.yml`）

```yaml
stock:
  portfolio-now:
    file-path: ...                      # 不變
    # 刪除 direct-write-enabled、update-delay-ms、initial-delay-ms（第 6 節）
    # false = 不再寫 portfolio-now-prices.csv（檔案留著不刪）；現價照樣寫進資料庫
    csv-export-enabled: ${PORTFOLIO_NOW_CSV_EXPORT:true}
    prices-csv-path: ...                # 不變
    csv-update-delay-ms: 30000          # 不變：現價排程的間隔，CSV 關掉後照樣用
    csv-initial-delay-ms: 5000          # 不變
  ledger:
    # 持股、股票清單、總資產從哪裡讀：xlsx = portfolio-now.xlsx（舊做法），sqlite = 網頁帳本（data/portfolio-ledger.db）
    read-from: ${LEDGER_READ_FROM:xlsx}
    # 並行期的每日比對（read-from=xlsx 時才做）
    compare:
      enabled: true
      cron: "0 40 3 * * MON-FRI"
      zone: America/New_York
      # 連續幾次一致時提醒「可以切換」
      required-days: 10
```

- 環境變數名稱是 `LEDGER_READ_FROM`，**不要**用 `LEDGER_SOURCE`：會和匯入工具既有的 `LEDGER_SOURCE_FILE` 搞混。
- `read-from` 去頭尾空白、不分大小寫，只能是 `xlsx` 或 `sqlite`。**其他值 → 主程式啟動失敗**，訊息含 `stock.ledger.read-from`、收到的值、允許的值（Q51）。
- `required-days` 小於 1 當作 1。
- `compare.enabled=false` → 每日比對的排程不存在，`GET /api/ledger` 的 `compare` 是 `null`。
- 啟動時剛好一行 INFO：
  - `xlsx`：含 `read-from`、`xlsx`、xlsx 的絕對路徑，以及每日比對的 cron 與時區（關掉時寫 disabled）。
  - `sqlite`：含 `read-from`、`sqlite`、資料庫的絕對路徑。
- 一次性 profile（`backtest`、`briefing-export`、`ledger-import`）的 yml 不改。`backtest.ps1`、`export-briefing.ps1` 會讀 `.env.local`，所以 `.env.local` 設了 `LEDGER_READ_FROM` 時，回測與簡報匯出的關注清單（`Watchlist`）也跟著讀資料庫。

### 2. 讀取來源：持股、股票清單、總資產

| 用途 | 類別 | `xlsx`（不變） | `sqlite` |
|---|---|---|---|
| 持股賣點、觀察買點 | `PortfolioSignalScheduler` | Holdings 持有中的 Ticker、持有股數、平均成本；Settings 股票清單 | 2.1 的持股與股票清單 |
| 關注清單（簡報、便宜區、收盤訊號、盤前盤後、回測、報表的「持有」上色） | `Watchlist` | 同上 | 同上 |
| 持股快照 | `AfterCloseReportScheduler` | Holdings 持有中 | 2.1 的持股 |
| 模擬交易開戶 | `PaperTradingScheduler` | Dashboard「總資產 (USD)」 | 2.1 的總資產 |
| 現價排程的代號清單 | `PortfolioPriceCsvScheduler` | Settings 股票清單與「即時價格」 | 2.1 的股票清單（第 5 節） |

xlsx 模式的行為、log、訊息都和現在完全相同。

#### 2.1 資料庫那一邊怎麼讀
- 用 `LedgerDatabase.read()`（唯讀、`query_only`、一個讀取交易）讀輸入資料與 `prices` 表，用 `LedgerCalculator.calculate(data, prices 表)` 算，和 `GET /api/ledger` 相同。
- **持股**：`holdings` 的每一筆（一檔股票清單一筆，依股票清單順序）。清單外的 Ticker 不會出現，和 Holdings 工作表相同。
  - 持有中 ＝ 持有股數 > 0。超賣造成的負數不算持有中，和 xlsx 的 `isHeld` 相同。
  - 平均成本 ＝ `HoldingResult.averageCost`；持有股數、平均成本轉成 `BigDecimal.valueOf(double)`。
- **股票清單**：股票清單依 seq 的 Ticker。
- **代號**：去頭尾空白、大寫；不符合 `PortfolioSheetReader.isTicker` 格式的略過，股票清單去掉重複、保留第一次出現的順序。這和 xlsx 的讀法相同。
- **總資產**：Dashboard 的總資產 (USD)。是 `null`（持有中的股票沒有現價）或 ≤ 0 → 當作讀不到，和 xlsx「下方不是數字、≤ 0」相同。
- **不寫入**：讀取不升級版本、不切換 WAL、不改任何資料表。認得版本 1～4（第 4 節）。
- **什麼時候生效**：每個用途照現在的頻率每一輪重讀。DEV 可以快取，但網頁存檔之後，下一輪一定要用到新的資料（不能晚於一輪）。

#### 2.2 資料庫讀不到時
- 情況：資料庫不存在、版本不認得、不是 SQLite、等鎖逾時、非預期的例外。
- 處理和現在「xlsx 讀不到」相同：
  - 訊號：沿用上一次成功讀到的內容；從來沒讀到過就不檢查。
  - 關注清單：沿用上一次的清單。
  - 持股快照：這一輪不寫（Excel 與資料庫都不寫），`signalLog.updateReturns` 照常呼叫。
  - 模擬交易：不開戶，下一輪再試。
  - 現價排程：沿用上一次的代號清單（加上 `stock-symbols.txt`）。
- log：同一個原因只記一次（資料庫不存在記 INFO，其他記 WARN），恢復時記一次 INFO。只寫路徑與原因（`LedgerDatabaseException` 的訊息），非預期的例外只寫類別。**不印金額、股數、價格、Ticker**。
- 任何例外都不能傳出排程方法。

#### 2.3 `sqlite` 模式不碰 xlsx
- 上表五個地方與 `GET /api/ledger`，都不讀 `portfolio-now.xlsx` 的內容，也不讀修改時間。
- 唯一的例外是匯出的底稿（第 8 節），它只當版面用。
- `GET /api/ledger` 的 `source.workbookModified` 是 `null`、`workbookNewer` 是 `false`，不會有「比資料庫匯入的版本新…重新匯入」的提醒。

### 3. 並行比對

#### 3.1 比對什麼
比的是訊號真正用到的資料，兩邊各自照第 2 節的讀法讀：

| 項目 | 怎麼比 | 不一致的門檻 |
|---|---|---|
| 股票清單 | 兩邊代號的集合（順序不比） | 只在一邊有 |
| 持有股數 | 兩邊**持有中**代號的聯集，每一檔比持有股數；不持有的一邊當 0 | 差的絕對值 > 1e-6 股 |
| 平均成本 | 兩邊**都持有中**的代號 | 差的絕對值 > 0.01 |
| 現金餘額 | xlsx：Dashboard 文字完全等於「現金餘額 (USD)」的標籤正下方那一格（讀法同 `PortfolioSheetReader` 讀「總資產 (USD)」）；資料庫：Dashboard 的現金餘額 (USD) | 差的絕對值 > 0.01 |

- xlsx 的持有股數絕對值 < 1e-8 時當 0（殘股，階段 1 的「已知差異」），不算持有中。
- **不比總資產**：xlsx 的總資產是 Calc 存檔當時的現價，資料庫是 `prices` 表現在的價格，時間不同，一定對不上。總資產 ＝ 市值 ＋ 現金，持有股數與現金一致時，差別只在現價。
- 不比交易明細、每日與每月總資產、一般設定：訊號用不到（範圍外）。
- **結果**：
  - 一致：0 項。
  - 不一致：1 項以上。
  - 無法比對：寫出原因。情況有 xlsx 不存在、讀不到、缺工作表或表頭、找不到「現金餘額 (USD)」或下方不是數字；資料庫不存在、版本不認得、讀不到。

**項目的文字與順序**（Telegram 與網頁相同）：
1. 股票清單，依代號排序：
   - `<代號> 只在 portfolio-now.xlsx 的股票清單`
   - `<代號> 只在網頁帳本的股票清單`
2. 持股，依代號排序；同一檔先股數、再平均成本：
   - `<代號> 持有股數：xlsx <a>、網頁 <b>`
   - `<代號> 平均成本：xlsx <a>、網頁 <b>`
3. `現金餘額：xlsx <a>、網頁 <b>`

**數字格式**（四捨五入 HALF_UP，千分位逗號，負號在前）：
- 股數：最多 6 位小數，去掉尾端的 0（`90`、`90.00001`、`1,234.5`）。
- 平均成本：4 位小數（`10.6773`）。
- 現金：2 位小數（`8,707.85`）。

#### 3.2 每日比對（新排程，名稱建議 `task/LedgerCompareScheduler`）
- `stock.ledger.compare.enabled=true` 時存在，照 `compare.cron`、`compare.zone` 執行（預設美東平日 03:40：台北 16:40，美國夏令時間 15:40；Q48）。
- 每一輪：
  1. `read-from` 不是 `xlsx` → 不做事（DEBUG），**不讀 xlsx**。
  2. 日期 ＝ 注入的 `Clock` 的美東日期。不是交易日（`TradingCalendar.isTradingDay`）→ 不做事。
  3. 照 3.1 比對。
  4. **無法比對** → 不存紀錄、不發 Telegram。log 的規則同 2.2（資料庫不存在 INFO，其他 WARN，同一個原因只記一次），不建立資料庫。
  5. 把結果寫進資料庫的 `parallel_checks`（第 4 節）：
     - 同一天已經有 → 取代那一列。
     - 用 `LedgerDatabase.write`（`BEGIN IMMEDIATE`、版本 1～3 升到 4）。
     - 不改 `revision`、`web_edited_at`，不觸發備份。
     - 連續一致次數在同一個寫入交易裡，從寫入後的紀錄算。
  6. **不一致** → 發一則 Telegram（下面的格式）。寫入資料庫失敗時照樣發（不一致時連續一致次數一定是 0）。
  7. **一致**，而且寫入成功、連續一致次數**剛好等於** `required-days` → 發一則「可以切換」。超過之後不再發；中斷後再次達到會再發。
  8. 一致的其他情況不發 Telegram。
- 兩種訊息都沒有「🟢 買進訊號／🔴 賣出訊號」，用 `TelegramApi.sendMessage` 送出，依 `telegram.silent-non-signal` 靜音。不是買賣訊號，不交給 `SignalLog`。
- 任何例外都不能傳出排程方法。

**不一致的訊息**（美東日期 `MM/dd`）：

```
📒 帳本比對不一致｜美東 12/07
portfolio-now.xlsx 和網頁帳本（SQLite）有 3 項不同：
・AAA 持有股數：xlsx 90、網頁 100
・AAA 平均成本：xlsx 10.6773、網頁 10.6976
・現金餘額：xlsx 8,707.85、網頁 8,597.84
兩邊記的帳不同：把記錯的那一邊改好（Calc 要存檔），網頁頁首會馬上顯示新的比對結果
買賣訊號仍讀 portfolio-now.xlsx。每日比對已連續一致 0 次（建議 10 次後再切換）
```

- 項目最多列 10 項，超過時第 11 行起改成一行 `・…等 N 項`（N ＝ 沒列出的項數）。
- 倒數第二行（提示）依網頁記帳旗標：
  - 有旗標：如上。
  - 沒有旗標：`網頁帳本是台北 <MM/dd HH:mm> 匯入的：在 Calc 改過帳本，就用 ledger-reimport.bat 重新匯入`（時間是 `meta` 的匯入時間）。
- 最後一行的 10 是 `required-days`。

**可以切換的訊息**：

```
📒 帳本比對已連續 10 次一致
portfolio-now.xlsx 和網頁帳本（SQLite）的股票清單、持股與現金餘額，最近 10 次每日比對都一致。
可以切換成讀網頁帳本：在 .env.local 加 LEDGER_READ_FROM=sqlite，重新啟動主程式（TRADING_GUIDE §2.14）
```

#### 3.3 網頁的即時比對（`GET /api/ledger`）
- `read-from=xlsx` 而且 `compare.enabled=true` → 回應多一個 `compare`，其他情況是 `null`。欄位名稱是建議，網頁、測試、dev-notes 一致即可：

```json
"compare": {
  "requiredDays": 10,
  "streak": 3,
  "lastRecorded": {"date": "2026-12-04", "differences": 0},
  "live": {"status": "mismatch", "checkedAt": "<UTC>", "workbookModified": "<UTC>",
           "items": ["AAA 持有股數：xlsx 90、網頁 100", "…"], "reason": null}
}
```

- `live`：每次請求照 3.1 比對，xlsx 現在存檔的內容對上這次 `GET` 讀到的同一份資料庫快照。
  - `status` 是 `consistent`、`mismatch` 或 `unavailable`；`items` 的文字同 3.1；`unavailable` 時 `reason` 寫原因，`items` 是空陣列。
  - 效能：xlsx（路徑、修改時間、大小）與資料庫（`revision`、匯入時間）都沒變時，可以沿用上一次的結果，不重讀 xlsx。任何一個變了，這次的 `GET` 就要是新的結果。
- `streak`：連續一致次數；`lastRecorded`：最新一筆每日比對紀錄（沒有是 `null`）。版本 1～3 的資料庫沒有紀錄，是 0 與 `null`。
- 無法比對不影響其他欄位：`GET` 仍是 200。
- `GET` 照樣**只讀**：不寫入、不升級版本、不存比對紀錄。
- 2a 的「只讀 portfolio-now.xlsx 的修改時間」改成：xlsx 模式而且比對開著時，也讀 xlsx 的內容（整份讀進記憶體再解析，同 `PortfolioSheetReader`）。
- `source` 多一個 `readFrom`：`"xlsx"` 或 `"sqlite"`。

#### 3.4 log
- 每日比對每一輪剛好一行 INFO：日期、結果（consistent／mismatch／unavailable）、項數、連續一致次數。
- 不印 Ticker、股數、金額、價格（項目文字只出現在 Telegram、網頁與資料庫）。

### 4. 資料庫版本 4

- `PRAGMA user_version` 升到 **4**，新增 `parallel_checks`（名稱與欄名是建議，寫進 dev-notes）：

| 欄 | 內容 |
|---|---|
| `check_date` TEXT PRIMARY KEY | 美東日期 `yyyy-MM-dd` |
| `checked_at` TEXT | 比對時間，UTC ISO-8601 |
| `workbook_modified` TEXT | xlsx 的存檔時間，UTC ISO-8601；讀不到是 NULL |
| `differences` INTEGER | 項數，0 ＝ 一致 |
| `items` TEXT | 項目文字的 JSON 陣列（同 3.1） |

- 匯入工具直接建立版本 4，`parallel_checks` 是空的。
- 舊資料庫版本 ≥ 5 → 結束碼 1，訊息同 2b（含版本與「不認得」）。
- **換檔時帶過去**：舊資料庫是版本 4 時，`parallel_checks` 的列全部複製到新資料庫，每一欄相同。做法同 2b 的 `holdings_snapshots`（版本 3 帶快照、版本 4 帶快照與比對紀錄）。
- 讀取認得版本 1～4；版本 1～3 當作沒有比對紀錄。
- 主程式的**每一種寫入**（現價、網頁記帳、每日總資產自動記錄、持股快照、每日比對）遇到版本 1～3：在同一個交易裡補上缺的資料表、版本改成 4，其他資料表不動（同 2b 的升級）。
- 其他版本或不是 SQLite 檔：讀和寫都不碰檔案（同 2a）。錯誤訊息的「版本 1～3」跟著改成「1～4」。
- 匯出（階段 3）讀版本 4 照常，匯出檔不變（`parallel_checks` 不匯出）。

### 5. 現價排程與 CSV（`PortfolioPriceCsvScheduler`）

- **拆開 CSV 與資料庫**（2a 驗收留下）：拿掉 `@ConditionalOnProperty(stock.portfolio-now.csv-export-enabled)`，排程一定存在（`stock.scheduling.enabled=false` 時照樣不跑）。
- 每一輪：
  1. 代號清單：
     - xlsx 模式：照現在（Settings 股票清單 ∪ `stock-symbols.txt`）。
     - sqlite 模式：2.1 的股票清單（依 seq）∪ `stock-symbols.txt`，合併規則同現在。
  2. **現價一律寫進資料庫**，規則同 2a 第 3 節。
  3. **`csv-export-enabled=true` 才寫 CSV**，內容與格式同現在。
- **CSV 關掉時**：完全不碰 CSV。不讀、不建立、不修改、不刪除 `portfolio-now-prices.csv`，也不產生暫存檔。檔案原本在就留著（位元組與修改時間都不變）。
- **sqlite 模式的 CSV 備用價格**：沒有報價、CSV 裡也沒有舊價格時，現在是用 xlsx 的「即時價格」。sqlite 模式改用資料庫 `prices` 表那一檔的價格與更新時間，不讀 xlsx。
- sqlite 模式讀不到資料庫時，照 2.2 沿用上一次的代號清單。xlsx 模式的行為與 log 不變。
- 類別名稱可以不改；改名的話寫進 dev-notes。

### 6. 移除 `PortfolioPriceUpdateScheduler`
- 刪除類別與 `PortfolioPriceUpdateSchedulerTest`（需求文件「排程的讀寫」：由現價排程取代，移除）。
- `application.yml` 刪除 `stock.portfolio-now.direct-write-enabled`、`update-delay-ms`、`initial-delay-ms`。
- 有人仍設了 `direct-write-enabled=true`：主程式照常啟動，沒有任何排程寫 xlsx。
- `CALC_SETUP.md` 的「可選：恢復直接寫入活頁簿」一節刪除。

### 7. 報價中斷訊息（`QuoteOutageMonitor`）
- Finnhub 的影響清單中，`・portfolio-now-prices.csv 的現價也不會更新` 這一行依 `csv-export-enabled` 改成：
  - `true`：`・帳本網頁與 portfolio-now-prices.csv 的現價也不會更新`
  - `false`：`・帳本網頁的現價也不會更新`
- 其他行與 Yahoo 的訊息不變。

### 8. 匯出底稿（階段 3 Q32）
- `stock.ledger.export.base-file` 的設定與預設值不變（`portfolio-now.xlsx`）。
- **底稿不存在時，改用最新的匯出檔**（Q32）：
  - 只看「檔案不存在」。底稿存在但讀不到、被鎖住，照階段 3 回 503。
  - 改用 `stock.report.dir` 裡檔名符合 `portfolio-now-export-<yyyyMMdd-HHmmss>[-N].xlsx` 的最新一個：先比檔名的時間，同一個時間再比 N（沒有 `-N` 當作 1）。其他檔名不看。
  - 回應的 `base` 是那個檔；`warnings` 加一則：「找不到底稿 <設定的路徑>，改用最新的匯出檔 <檔名> 當底稿」。
  - 那個檔只讀，位元組與修改時間不變。
  - 一個都沒有 → 503，照階段 3 的訊息（含設定的底稿路徑），再加上「也可以把 LEDGER_EXPORT_BASE_FILE 指到一份之前的匯出檔」。不產生任何檔案。
- 其他流程（自我核對、延伸、核對）不變。

### 9. 網頁 `reports/portfolio-now.html`

#### 9.1 由主程式開啟（`http:`）
- **頁首狀態列**加一項：「訊號讀：portfolio-now.xlsx」或「訊號讀：網頁帳本（SQLite）」，依 `source.readFrom`。
- **xlsx 模式、`compare` 不是 `null`**：
  - `consistent`：狀態列加「和 portfolio-now.xlsx 比對：一致（每日比對已連續一致 N 次，建議 R 次後切換）」。N ＝ `streak`，R ＝ `requiredDays`。
  - `mismatch`：警告列加一則，開頭是「portfolio-now.xlsx（存檔 <本機時間>）和網頁帳本有 K 項不同：」，後面每一項一行（全部列出，不截斷），最後一行是 3.2 的提示（依網頁記帳旗標）。
  - `unavailable`：警告列加「沒辦法和 portfolio-now.xlsx 比對：<reason>」。
  - 現有的雙邊記帳提醒（`#dual`，有網頁記帳旗標時）照舊顯示。
- **sqlite 模式**：
  - 不顯示 `#dual`。
  - 第一次網頁記帳的確認拿掉「買賣訊號仍讀 portfolio-now.xlsx（在網頁記的交易也要在 Calc 記一次）」，改成「買賣訊號讀這本網頁帳本」。其他文字不變。
- 30 秒的自動更新會更新這些顯示，不能關掉或蓋掉正在填的表單（同 2b）。

#### 9.2 直接點開檔案（`file:`）
- 選檔說明改成先建議匯出檔：「選最新的匯出檔 `portfolio-now-export-*.xlsx`（裡面有匯出當時的現價）。還在用 Calc 記帳時，也可以同時選 `portfolio-now.xlsx` 和 `portfolio-now-prices.csv`。」
- 離線檢視的功能與計算器不變（Q52）。

#### 9.3 對外連線限制
- `PortfolioWebPageTest` 的規則全部不變：不新增 `fetch(` 網址，不新增 `method:`。比對資料跟著 `GET /api/ledger` 回來。

### 10. 文件

**`TRADING_GUIDE.md`**
- **新增 §2.14「切換：主程式改讀 SQLite 帳本」**，說明下列各項：
  - 三個時期（「背景與目的」的表）與各自的設定。
  - **並行期**：
    - 主要流程照 Q7 的 A 寫：網頁為主，每筆交易先在網頁記，再在 Calc 記一次並存檔，看網頁頁首的比對結果；每日比對連續 10 次一致後才切換。
    - 怎麼避免雙邊記帳出錯（Q7 的 A 列的四點）：網頁頁首的即時比對、每日比對的 Telegram、並行期訊號仍讀 xlsx、第一次網頁記帳後重新匯入會被擋下。
    - 替代做法簡短帶過：B（Calc 為主，資料庫靠 `ledger-reimport.bat` 跟上，不雙邊記帳）、C（不並行，直接切換）。
    - 開始那天的步驟：Calc 存檔 → `ledger-reimport.bat` → 網頁頁首顯示「一致」。
    - 每日比對：時間（美東 03:40，台北 16:40／夏令 15:40）、比什麼、門檻、不比總資產的理由。
    - 兩則 Telegram 訊息的意思；網頁的即時比對；連續一致次數怎麼算（沒開主程式的日子不算也不中斷）。
    - 不一致時怎麼處理：有網頁記帳時改記錯的一邊；沒有網頁記帳時重新匯入。
  - **切換**：
    - 連續一致達到建議次數 → 在 `.env.local`（或 IntelliJ 的環境變數）加 `LEDGER_READ_FROM=sqlite` → 重新啟動 → 看啟動 log 與網頁頁首確認。
    - 切換當天在網頁記一筆帳（例如當天的每日總資產）：開始每日總資產自動記錄，也讓 `ledger-reimport.bat` 不能再用 xlsx 蓋掉資料庫（Q49）。
    - 之後只在網頁記帳；`portfolio-now.xlsx` 不再被讀取。
  - **退場**：
    - 確認一段時間沒問題後設 `PORTFOLIO_NOW_CSV_EXPORT=false`；CSV 不再更新，檔案留著。
    - `portfolio-now.xlsx` 與 CSV 自己備份後處理，程式不刪。
    - 搬走 `portfolio-now.xlsx` 之後，匯出改用最新的匯出檔當底稿（第 8 節）。
    - 資料庫升到版本 4 之後，舊版程式不能讀。
  - **切回 xlsx**（Q44，兩種補法都寫）：
    1. 主要：照網頁的 Transactions，把切換後在網頁記的帳補進 Calc 並存檔，再把 `LEDGER_READ_FROM` 改回 `xlsx` 重啟；每日比對會自動恢復，可以用來確認補記完整。
    2. 緊急：用最新的匯出檔取代 `portfolio-now.xlsx`。先備份原檔；開檔後要重新設定 LivePrices 的外部連結（CALC_SETUP）。
  - 比對紀錄存在資料庫的 `parallel_checks`，重新匯入時會帶過去。
- **§1 表格**：
  - `PortfolioSignalScheduler` 那一列的「依 `portfolio-now.xlsx` 的持股與觀察清單」改成依讀取來源。
  - 新增 03:40（台北 16:40／15:40）📒 帳本比對一列（只在並行期，不一致或達到建議次數時才發）。
  - 「只有買賣訊號會響鈴」的靜音清單加上 📒 帳本比對。
- **§2.6**：
  - 標題與「程式讀哪些欄位」改成兩種讀取來源。sqlite：網頁帳本的持股（持有股數 > 0）、平均成本、股票清單；每分鐘重讀，網頁存檔後下一輪生效，不用存 Calc。xlsx：照現在。
  - 刪掉「持股仍讀 `portfolio-now.xlsx`，不讀 SQLite 帳本」那一段，改成依讀取來源說明。
- **§2.8**：
  - `holdings-snapshot.xlsx` 與「持有的標的整列塗草綠色」的「`portfolio-now.xlsx` 的 Holdings」改成依讀取來源。
  - 新增 `portfolio-now-prices.csv` 的說明：`csv-export-enabled` 關掉後不再更新、不刪除。
- **§2.9**：「`stock-symbols.txt` 與 `portfolio-now.xlsx` 的標的」改成依讀取來源。
- **§2.10「開戶」**：sqlite 模式用網頁帳本總覽的總資產 (USD)（`prices` 表的現價）；持有中的股票沒有現價時不開戶，下一輪再試。README 第 6 節同步。
- **§2.12**：開頭的「訊號仍然讀 `portfolio-now.xlsx`」改成依讀取來源；切換之後不要再用 `ledger-reimport.bat`；版本 4 與比對紀錄會帶過去。
- **§2.13**：
  - 頁首的「訊號讀」與比對結果；sqlite 模式沒有雙邊記帳提醒；第一次網頁記帳的確認文字。
  - 「現價」一段：CSV 關掉後只寫資料庫。
  - 「匯出 xlsx」的底稿：找不到時改用最新的匯出檔；409／503 表裡「找不到底稿」那一列同步。
  - 離線檢視：先建議選匯出檔。
- **§6、§7、§8**：「在 Calc 記錄並存檔」改成依讀取來源（sqlite：在網頁記帳）；§8「持股賣點／觀察買點用的是存檔時的數字」註明只在 xlsx 模式。
- **§9**：
  - 主表加 `stock.ledger.read-from`、`stock.ledger.compare.enabled`、`.cron`、`.zone`、`.required-days`、`stock.portfolio-now.csv-export-enabled`。
  - 環境變數加 `LEDGER_READ_FROM`、`PORTFOLIO_NOW_CSV_EXPORT`。
  - 預設值和 `application.yml` 一致。
  - 「修改後需要重新啟動」一段：`LEDGER_READ_FROM` 改了要重啟。

**`README.md`**
- 第 4 節：
  - `portfolio-now.xlsx` 一段註明：切換到網頁帳本（`LEDGER_READ_FROM=sqlite`）之後，程式不再讀這個檔；新使用者可以匯入範本後直接在網頁記帳。
  - 「必做：LivePrices 連結」改成「只有用 Calc 記帳（`LEDGER_READ_FROM=xlsx`）時要做」。
  - 網頁段落：「訊號讀」與比對結果、sqlite 模式不用雙邊記帳、匯出底稿找不到時用最新的匯出檔、離線檢視先選匯出檔。
- 第 5 節表格加 `LEDGER_READ_FROM`、`PORTFOLIO_NOW_CSV_EXPORT`。
- 第 6 節：
  - 模擬交易開戶依讀取來源。
  - 「帳本匯入」的「訊號仍然讀 `portfolio-now.xlsx`」改成依讀取來源。
  - 加一小段「切換到網頁帳本」指向 TRADING_GUIDE §2.14。
- 第 7 節「程式在跑」不再只靠 CSV 判斷：改成看啟動 log 的 `read-from` 那一行，或網頁「現價」分頁的更新時間。
- 第 8 節常見問題加 sqlite 模式的對應（log 出現「找不到資料庫」等）。

**`CALC_SETUP.md`**
- 開頭加一段：只有用 Calc 記帳（`LEDGER_READ_FROM=xlsx`）時需要；`PORTFOLIO_NOW_CSV_EXPORT=false` 之後 CSV 不再更新。
- 刪掉「可選：恢復直接寫入活頁簿」（第 6 節）。

**程式裡的說明**
- `application.yml` 中提到 `portfolio-now.xlsx` 的註解（便宜區、portfolio-signal 等）改成依讀取來源。
- 相關類別的 Javadoc（`PortfolioSignalScheduler`、`Watchlist`、`AfterCloseReportScheduler`、`CheapZoneScheduler`、`ReportExporter`、`PaperTradingScheduler`、`PortfolioPriceCsvScheduler`）同步。

### 11. `CLAUDE.md`（使用者已同意，Q45）

DEV 只改下列各處，其他內容不動：
1. 第 3 行的觀察清單：`（`stock-symbols.txt` ∪ `portfolio*.xlsx`）` → `（`stock-symbols.txt` ∪ `portfolio.xlsx` ∪ 帳本的股票清單與持股）`。
2. 第 6～8 行的條列加一項：
   `- 帳本：SQLite `data/portfolio-ledger.db`（`service/ledger`），網頁 `reports/portfolio-now.html` 由主程式提供（`http://localhost:8080/`，只綁 127.0.0.1）。持股、股票清單、總資產讀哪一邊由 `stock.ledger.read-from` 決定（`sqlite`，或舊做法 `xlsx` ＝ `portfolio-now.xlsx`）`
3. 「套件」那一行加 `web`（網頁與帳本介面）。
4. 「全部測試（約 25 秒，298 個）」改成實際的秒數與個數（`grep -h "Tests run:"` 的合計，取整數秒）。

## 範圍外

- 程式自動切換讀取來源、自動停 CSV（Q40、Q43：都由使用者改設定）。
- 刪除或修改使用者的 `portfolio-now.xlsx`、`portfolio-now-prices.csv`；把資料庫寫回 xlsx。
- 比對交易明細、每日與每月總資產、一般設定；比對總資產（3.1）。
- 改訊號規則（停損、停利、買點）；改 `portfolio.xlsx`、`paper-trading-settings.xlsx`、`stock-symbols.txt` 的讀法。
- 預設值改成 `sqlite`（Q41：之後另外決定）。
- 網頁離線檢視的公式計算器、Java 匯出計算器的整併（Q52）；在網頁看比對歷史。
- 每日總資產自動記錄的條件（Q49：維持 2b）；匯入 `holdings-snapshot.xlsx` 的歷史（2b Q9 已決定不匯入）。
- 匯入工具讀 `LEDGER_READ_FROM`（匯入工具不讀 `.env.local`）。
- `reports/` 既有 Excel 報表的格式；`.gitignore`（不用改）。

## 驗收條件

### 共同測試資料
- **範例帳本**：2b spec 的範例帳本，資料庫版本 3、`revision` 0、沒有 `web_edited_at`；`prices` AAA = 13、BBB = 20，更新時間 `2026-12-04T00:59:00Z`。算出來的數字：
  - AAA 持有 90 股，平均成本 10.677333…（1,601.6 ÷ 150）；BBB 0 股。
  - 股票清單 AAA、BBB。
  - 現金餘額 8,707.849；總資產 (USD) 9,877.849。
- **E1**：階段 3 的 E1（範例帳本用範本當底稿匯出的檔，`LedgerExportFixture`），當作 `portfolio-now.xlsx`。它的 Holdings、Dashboard 存檔結果和範例帳本相同（階段 3 AC-6）。需要變化時，在 E1 的副本上用 POI 改存檔結果。
- **亂碼 xlsx**：1 KB 隨機位元組、副檔名 `.xlsx` 的檔案。
- **網頁寫入**：用 2b 的寫入（`LedgerEditor` 或 `POST /api/ledger/edit`），會設定網頁記帳旗標。例如「網頁 add BUY」＝ 2b AC-5 的 `{"date":"2026-01-12","type":"buy","ticker":" aaa","shares":10,"price":11,"fee":0.011}`，之後 AAA 100 股、平均成本 10.69756875、現金餘額 8,597.838。
- **時間**：
  - 比對的 AC：`Clock` = `2026-12-07T08:40:00Z`（美東週一 03:40，台北 16:40）。
  - 訊號的 AC：`2026-12-07T15:00:00Z`（美東 10:00）。
- **Telegram** 用測試替身記錄 `sendMessage` 的文字，不連網。
- **資料庫不變** 同 2b；**檔案不變** ＝ 位元組與修改時間都不變。數字容許誤差 1e-9（另有註明的除外）。
- **log 不能有**：`AAA`、`BBB`、`CCC`、`8707.849`、`8,707.85`、`10.6773`、`8597.838`、`9877.849`（下面稱「log 檢查」）。

### 設定
- AC-1：
  - `application.yml` 的值和第 1 節相同；`direct-write-enabled`、`update-delay-ms`、`initial-delay-ms` 不在 `stock.portfolio-now` 底下。
  - `read-from` 是 `xlsx`、` SQLite `（前後空白、大寫）都能啟動；`csv` → context 啟動失敗，訊息含 `stock.ledger.read-from` 與 `csv`。
  - `compare.enabled=false` → 每日比對的 bean 不存在；`csv-export-enabled=false` → 現價排程的 bean 仍存在。
  - 啟動 log 剛好一行含 `read-from`：sqlite 模式含資料庫路徑；xlsx 模式含 xlsx 路徑與 `0 40 3 * * MON-FRI`。

### 讀取來源（sqlite 模式）
`stock.portfolio-now.file-path` 指向亂碼 xlsx；每一項都要確認 log 沒有提到這個檔案，並通過 log 檢查。
- AC-2：訊號（`PortfolioSignalScheduler`，訊號的 `Clock`，Yahoo 等外部依賴用替身）：
  - 範例帳本 → 這一輪交給 evaluator 的持股只有 AAA（90 股、平均成本 10.677333…，誤差 1e-9），候選是 BBB。
  - 網頁 add BUY 之後的下一輪 → AAA 100 股、平均成本 10.69756875。
  - 資料庫換成亂碼檔 → 沿用上一輪的持股；連續兩輪 WARN 只有一行。
  - 一開始就沒有資料庫 → 不檢查、不丟例外，沒有建立任何檔案，兩輪 INFO 只有一行。
- AC-3：關注清單（`Watchlist`，`stock-symbols.txt` 只有 `ZZZ`）：
  - `coreSymbols()` ＝ {ZZZ, AAA, BBB}，`heldSymbols()` ＝ {AAA}，`settingsSymbols()` ＝ {AAA, BBB}。
  - 股票清單直接寫入 `AB CD`、`TOOLONGTICK1`（12 字元）兩列 → 都不出現。
  - BBB 超賣成 −5 股（`allowOversell`）→ 不在 `heldSymbols()`。
- AC-4：持股快照（`AfterCloseReportScheduler`，`Clock` = `2026-12-07T21:35:00Z`，假日 K 含 2026-12-07）：
  - `holdings-snapshot.xlsx` 與 `holdings_snapshots` 都只有 AAA 一列：持有股數 90、平均成本 10.677333…。
  - 資料庫是亂碼檔 → Excel 與資料庫都沒寫，`signalLog.updateReturns` 有被呼叫，沒有丟例外。
- AC-5：模擬交易開戶（`PaperTradingScheduler`）：
  - 範例帳本 → 開戶資金 9,877.849（誤差 1e-6）。
  - 刪掉 AAA 的 `prices` 列 → 不開戶，兩輪 WARN 只有一行；補回 AAA = 13 → 下一輪開戶。
- AC-6：兩種模式結果相同：
  - E1 ＋ 範例帳本，xlsx 模式與 sqlite 模式分別跑 AC-2～AC-5 的第一個情境：持股（代號、股數、平均成本）、候選、三個代號集合、快照的列、開戶資金都相同（數字誤差 1e-6）。
  - 既有的 xlsx 模式測試（`PortfolioSheetReaderTest`、`WatchlistTest`、`AfterCloseReportSchedulerTest`、`PaperTrading*`、`PortfolioSignalEvaluatorTest`、`CheapZoneSchedulerTest` 等）全部通過。

### 比對
- AC-7：比對的內容（範例帳本 ＋ E1，直接呼叫比對的類別）。每一個情境寫出全部項目，順序與文字都要相同：

| # | 變化 | 結果 |
|---|---|---|
| a | 原樣 | 一致，0 項 |
| b | 網頁 add BUY | `AAA 持有股數：xlsx 90、網頁 100`；`AAA 平均成本：xlsx 10.6773、網頁 10.6976`；`現金餘額：xlsx 8,707.85、網頁 8,597.84` |
| c | 網頁新增股票 `ccc` | `CCC 只在網頁帳本的股票清單` |
| d | 網頁刪除股票 BBB | `BBB 只在 portfolio-now.xlsx 的股票清單` |
| e | 網頁 add `{"date":"2026-03-10","type":"SELL","ticker":"AAA","shares":90,"price":13,"fee":0}` | `AAA 持有股數：xlsx 90、網頁 0`；`現金餘額：xlsx 8,707.85、網頁 9,877.85` |
| f | E1 的 Holdings AAA 平均成本 +0.005 ／ +0.02 | 一致 ／ `AAA 平均成本：xlsx 10.6973、網頁 10.6773` |
| g | E1 的 AAA 持有股數改 90.0000005 ／ 90.00001 | 一致 ／ `AAA 持有股數：xlsx 90.00001、網頁 90` |
| h | E1 的 BBB 持有股數改 1e-12 ／ 5 | 一致 ／ `BBB 持有股數：xlsx 5、網頁 0` |
| i | E1 的 Dashboard 現金餘額 +0.009 ／ +0.011 | 一致 ／ `現金餘額：xlsx 8,707.86、網頁 8,707.85` |
| j | 網頁新增股票 C01～C12，再 add BUY | 15 項：C01～C12 的「只在網頁帳本的股票清單」，接著 b 的 3 項 |

- AC-8：無法比對，`reason` 含括號裡的文字：
  - xlsx 不存在（「找不到」與路徑）；亂碼 xlsx（「portfolio-now.xlsx」）；E1 Dashboard 的「現金餘額 (USD)」標籤改成「現金」（「現金餘額 (USD)」）。
  - 資料庫不存在（「找不到資料庫」）；`user_version` 5（版本號 5，檔案不變）。
- AC-9：每日比對的排程（比對的 `Clock`）：
  - **一致**（a）：
    - `parallel_checks` 有 2026-12-07 一列，`differences` 0、`items` 是 `[]`、`checked_at` 是 `2026-12-07T08:40:00Z`。
    - `user_version` 4；`revision`、`web_edited_at` 不變；備份資料夾沒有新檔；沒有 Telegram；INFO 一行。
  - **不一致**（b）：
    - 那一列 `differences` 3。
    - Telegram 剛好一則，全文等於 3.2 的範例；`telegram.silent-non-signal=true` 時以靜音送出。
  - **沒有網頁記帳旗標**（E1 的 AAA 持有股數改 95）：
    - 提示行是「網頁帳本是台北 <匯入時間> 匯入的：在 Calc 改過帳本，就用 ledger-reimport.bat 重新匯入」，時間依範例帳本 `meta` 的匯入時間換算。
  - **超過 10 項**（j）：
    - Telegram 列出 C01～C10，接著 `・…等 5 項`。
    - 資料庫的 `items` 有 15 項。
  - **連續一致**：
    - 先放 9 列一致的紀錄（2026-11-23～2026-12-04 的 9 個交易日）→ 這一輪後 `streak` 10，Telegram 剛好一則，全文等於 3.2「可以切換」的範例。
    - `Clock` 加一天（2026-12-08）再一致 → `streak` 11，沒有 Telegram。
  - **中間有不一致**：
    - 先放 5 列一致、2026-12-01 一列不一致、12-02～12-04 三列一致 → 這一輪一致後 `streak` 4，沒有 Telegram。
    - 再放一列 2026-12-07 不一致之後重跑一致 → 那一天只有一列（取代），`differences` 0。
  - **不做事的情況**：
    - `Clock` = `2026-12-25T08:40:00Z`（休市）、`2026-12-05T08:40:00Z`（週六）→ 沒有新列、沒有 Telegram。
    - sqlite 模式 ＋ 亂碼 xlsx → 沒有新列，log 沒有提到 xlsx。
  - **讀不到時**：
    - 資料庫不存在 → 沒有建立任何檔案，兩輪 INFO 只有一行。
    - 亂碼 xlsx → 沒有新列、沒有 Telegram，兩輪 WARN 只有一行。
    - `user_version` 5 → 檔案不變，兩輪 WARN 只有一行。
  - 以上都不丟例外，都通過 log 檢查。
- AC-10：網頁的即時比對（`GET /api/ledger`，真的 Tomcat 隨機埠，同 2a）：
  - **E1 ＋ 範例帳本，xlsx 模式**：`source.readFrom` 是 `"xlsx"`；`compare.live.status` 是 `consistent`、`items` 是 `[]`；`compare.requiredDays` 10、`streak` 0、`lastRecorded` 是 `null`。
  - **經 `POST /api/ledger/edit` 做 b 之後**：下一次 `GET` 的 `live.status` 是 `mismatch`，`items` 是 b 的 3 項。
  - **先放 3 列一致的紀錄**：`streak` 3，`lastRecorded` 是 `{"date":"2026-12-04","differences":0}`。
  - **亂碼 xlsx**：`GET` 仍是 200，`live.status` 是 `unavailable`，`reason` 含「portfolio-now.xlsx」，其他欄位照常。
  - **`compare.enabled=false`**：`compare` 是 `null`。
  - **sqlite 模式**：
    - `source.readFrom` 是 `"sqlite"`，`compare` 是 `null`，`source.workbookModified` 是 `null`，`workbookNewer` 是 `false`。
    - xlsx 修改時間比匯入晚 1 小時、沒有網頁記帳旗標 → `warnings` 沒有含「重新匯入」的那一則。
  - 上面每一次 `GET` 之後資料庫的位元組不變。

### 資料庫版本 4
- AC-11：
  - 匯入範例帳本 → `user_version` 4，`parallel_checks` 存在而且是空的（`prices`、`holdings_snapshots` 同 2b）。
  - 版本 1、2、3 的資料庫各做一次現價寫入 → `user_version` 4，缺的資料表都補上，其他資料表和寫入前相同。
  - `user_version` 5：
    - `GET` 503；
    - 現價、網頁記帳、持股快照、每日總資產、每日比對的寫入都不碰檔案；
    - 匯入工具結束碼 1，訊息含版本 5，位元組不變。
  - 換檔時帶過去：舊資料庫版本 4、沒有旗標、`parallel_checks` 2 列、`holdings_snapshots` 1 列，`replace=true` →
    - 新資料庫的這兩張表和舊的每一欄相同；
    - 備份檔單獨開啟也有這些列。
  - 階段 3 的匯出測試用版本 4 的資料庫照樣通過。

### 現價與 CSV
- AC-12：CSV 關掉（`csv-export-enabled=false`，xlsx 模式，報價替身 AAA = 13.5、BBB = 21）：
  - 一輪之後 `prices` 表 AAA 13.5、BBB 21。
  - 事先放好的 CSV（`Ticker,CurrentPrice,UpdatedAt\r\nAAA,1,\r\n`）位元組與修改時間不變，資料夾沒有 `*.tmp`。
  - CSV 原本不存在 → 跑完仍不存在。
  - `csv-export-enabled=true` 時，既有的 `PortfolioPriceCsvSchedulerTest`、`PortfolioPriceLedgerTest` 照樣通過。
- AC-13：sqlite 模式的現價排程（亂碼 xlsx，`stock-symbols.txt` 只有 `ZZZ`，報價替身 AAA = 13.5、ZZZ = 7，BBB 沒有報價，CSV 原本不存在）：
  - CSV 依序是 AAA、BBB、ZZZ 三列（`stock-symbols.txt` 的代號照現在的規則：有報價或 CSV 有舊價格才加）：AAA 13.5；BBB 的價格欄數值是 20（`prices` 表），時間欄是 `2026-12-04T00:59:00Z`；ZZZ 7。
  - `prices` 表 AAA 13.5、ZZZ 7，BBB 仍是 20 與原本的時間。
  - log 沒有提到 xlsx。
- AC-14：
  - `PortfolioPriceUpdateScheduler` 與它的測試不存在。
  - 設定 `stock.portfolio-now.direct-write-enabled=true` 啟動 context → 成功，沒有任何 bean 寫 xlsx。
- AC-15：報價中斷（`QuoteOutageMonitorTest`）：
  - `csv-export-enabled=true` → Finnhub 中斷訊息的那一行是 `・帳本網頁與 portfolio-now-prices.csv 的現價也不會更新`；
  - `false` → `・帳本網頁的現價也不會更新`；
  - 其他行和現在相同。

### 匯出底稿
- AC-16：底稿不存在（階段 3 的匯出介面與 `Clock`）：
  - **改用最新的匯出檔**：報表資料夾放 E1 的副本，檔名分別是：
    - `portfolio-now-export-20261203-235959-3.xlsx`
    - `portfolio-now-export-20261204-090029.xlsx`
    - `portfolio-now-export-20261204-090029-2.xlsx`
    - 外加一個 `notes.xlsx`

    匯出結果：
    - 200；`base` 是 `…090029-2.xlsx`；`warnings` 有「找不到底稿」與 `portfolio-now-export-20261204-090029-2.xlsx`。
    - 新檔是 `portfolio-now-export-20261204-090030.xlsx`，內容同階段 3 的 E1 檢查（AC-4 的版面、AC-6 的數字）。
    - 那四個檔不變。
  - **一個匯出檔都沒有**：503，訊息含設定的底稿路徑與 `LEDGER_EXPORT_BASE_FILE`，報表資料夾沒有新檔。
  - **底稿存在**：照階段 3，`warnings` 沒有「找不到底稿」。

### 網頁
- AC-17：`PortfolioWebPageTest` 不改規則、照樣通過。
- AC-18：網頁行為（QA 讀程式碼逐項確認第 9 節）：
  - 狀態列的「訊號讀」；
  - xlsx 模式三種比對狀態的顯示（全部項目、提示依旗標）；
  - sqlite 模式不顯示 `#dual`、第一次記帳確認的文字；
  - 自動更新不蓋表單；
  - `file:` 模式的選檔說明。

### 實測與測試
- AC-19：新測試全部離線（`@TempDir`、`Clock.fixed`、隨機埠、Telegram 替身，不連網、不含真實資料、不依賴主程式）。`mvn test` 結束碼 0。
- AC-20：既有測試的斷言只允許改這幾類：
  - 版本號 3 → 4；
  - `QuoteOutageMonitorTest` 的那一行（AC-15）；
  - 刪除 `PortfolioPriceUpdateSchedulerTest`；
  - 建構子或 bean 條件改變而要調整呼叫方式。

  其他不動。
- AC-21：補充驗測不是 AC；QA 讀程式碼確認：
  - xlsx 模式時，`PortfolioSignalScheduler`、`Watchlist`、`AfterCloseReportScheduler`、`PaperTradingScheduler`、`PortfolioPriceCsvScheduler` 的讀法和改版前相同（呼叫同樣的 `PortfolioSheetReader`／`PortfolioTickerReader` 方法、同樣的錯誤處理）。
- AC-22：**真實帳本副本**（C6：使用者已同意）：
  1. DEV 只把 `G:\ws_2026\stock\portfolio-now.xlsx` 複製到 repo 以外的暫存資料夾，不碰 `data/portfolio-ledger.db`，不啟動主程式。
  2. 用匯入工具把副本匯入暫存資料庫：`LEDGER_SOURCE_FILE` 指副本，`LEDGER_DB_FILE`、`REPORT_DIR` 指暫存資料夾。結束碼 0 或 2 都可以（2 的原因只記類別）。
  3. 副本 LivePrices 裡有價格的列，寫進暫存資料庫的 `prices`（同階段 3 AC-20 第 2 步）。
  4. 對副本與暫存資料庫跑 3.1 的比對 → 一致（0 項）。
  5. xlsx 模式與 sqlite 模式各讀一次，兩邊要相同：
     - 持有中的代號集合；
     - 每一檔的持有股數（1e-6）與平均成本（1e-6）；
     - 股票清單（**順序也相同**）；
     - 總資產（xlsx 的 Dashboard 對資料庫算的，1e-6）。
  6. dev-notes 只記結果（一致，或不一致的項數與類別），不記代號、股數、金額、檔數。用完刪除暫存資料夾。
  - 不一致時不要自己改規則，回 `NEED_CLARIFICATION`。

### 文件
- AC-23：`TRADING_GUIDE.md`：
  - §2.14 新增，涵蓋第 10 節列的每一項；§1、§2.6、§2.8、§2.9、§2.10、§2.12、§2.13、§6、§7、§8、§9 依第 10 節更新。
  - 不再有「持股仍讀 `portfolio-now.xlsx`，不讀 SQLite 帳本」這句。
  - §9 的預設值和 `application.yml` 一致。
- AC-24：`README.md` 第 4～8 節、`CALC_SETUP.md`、`application.yml` 的註解依第 10 節更新。
- AC-25：`CLAUDE.md`：
  - 照第 11 節改，只改那四處（使用者已同意，Q45）；其他內容與測試指令的 `cd` 路徑不變。
  - 第 4 處的測試數與秒數要和最後一次 `mvn test` 的結果一致。

## 補充驗測（啟動主程式，不是 AC；條件見「工作位置與啟動限制」）

由 QA（或 DEV 自測）在離線測試全部通過之後做，結果寫進 qa-report。
1. 依啟動條件 1～3：先回報主 session，等使用者同意；確認 8080 沒被佔用；設好環境變數再啟動。
2. xlsx 模式（不設 `LEDGER_READ_FROM`）：
   - 啟動 log 有 `read-from` 那一行。
   - 開 `http://localhost:8080/`，頁首顯示「訊號讀：portfolio-now.xlsx」「和 portfolio-now.xlsx 比對：一致…」。
   - 在網頁新增一筆 BUY → 30 秒內（或重新整理）警告列列出不同的項目。刪掉那一筆 → 回到「一致」。
3. 停止，設 `LEDGER_READ_FROM=sqlite` 再啟動：
   - log 與頁首顯示 sqlite；
   - 沒有比對、沒有 `#dual`。
4. 停止主程式，回報主 session 已停止，刪除暫存資料夾。

## 合併後請使用者確認（不是 AC，QA 不用做）

1. 啟動主程式：log 有一行 `read-from … xlsx …`。資料庫第一次被寫入（約 30 秒內）就升到版本 4，之後舊版程式不能讀。
2. 開網頁：頁首有「訊號讀」與比對結果。沒有網頁記帳、卻顯示不一致 → 用 `ledger-reimport.bat` 重新匯入一次。
3. 開始並行期（Q7 選 A）：Calc 存檔 → `ledger-reimport.bat` → 網頁頁首顯示「一致」；之後每筆交易先在網頁記，再在 Calc 記一次並存檔。不一致時，美東交易日 03:40（台北 16:40，夏令 15:40）收到 📒 訊息；連續一致達到建議次數時，收到「可以切換」。
4. 切換：
   - `.env.local` 加 `LEDGER_READ_FROM=sqlite`，重新啟動。
   - 確認 log 與網頁頁首。
   - 當天在網頁記一筆（例如當天的每日總資產）。
   - 之後幾天留意持股賣點、觀察買點、每日簡報的「持有」標示是否正確。
5. 退場：一段時間沒問題後設 `PORTFOLIO_NOW_CSV_EXPORT=false`；自己備份 `portfolio-now.xlsx` 與 CSV 後處理；按一次「匯出 xlsx」確認還能匯出。

## 影響範圍

- **類別**（名稱是建議）：
  - 新增：
    - 讀取來源的元件（例如 `task/LedgerHoldingsSource`）：依 `read-from` 提供持股與股票清單（`PortfolioSheetReader.PortfolioSheet` 的形狀）、總資產、現價排程的代號清單。
    - `service/ledger` 的比對（3.1，純計算）。
    - `task/LedgerCompareScheduler`（3.2）。
  - 修改：
    - `PortfolioSignalScheduler`、`Watchlist`、`AfterCloseReportScheduler`、`PaperTradingScheduler`、`PortfolioPriceCsvScheduler`：改用讀取來源。
    - `task/PortfolioSheetReader`：加讀 Dashboard 的「現金餘額 (USD)」。
    - `QuoteOutageMonitor`：第 7 節。
    - `LedgerStore`、`LedgerDatabase`、`LedgerImporter`：版本 4、`parallel_checks`、帶過去。
    - `LedgerApi`：`source.readFrom`、`compare`、sqlite 模式不讀 xlsx。
    - `LedgerExporter`：底稿找不到時改用最新的匯出檔。
  - 刪除：`PortfolioPriceUpdateScheduler`。
  - 網頁：`reports/portfolio-now.html`（第 9 節）。
  - 測試：
    - 新增：讀取來源、比對、每日比對、API 的 `compare`、版本 4、CSV 拆開、底稿改用匯出檔。
    - 修改：AC-20 允許的範圍。
- **設定**：`application.yml` 新增 `stock.ledger.read-from`、`stock.ledger.compare.*`，`csv-export-enabled` 改成可以用 `PORTFOLIO_NOW_CSV_EXPORT` 設定，刪除 `direct-write-enabled`、`update-delay-ms`、`initial-delay-ms`。其他 profile 不改。
- **訊息與報表**：
  - 新增 Telegram：📒 帳本比對不一致、📒 帳本比對已連續 N 次一致（都是靜音）。
  - 修改：報價中斷（Finnhub）的一行。
  - Excel 報表格式不變；CSV 可以關掉。
- **資料庫**：版本 4，多 `parallel_checks`。
- **文件**：`TRADING_GUIDE.md`（新增 §2.14；§1、§2.6、§2.8、§2.9、§2.10、§2.12、§2.13、§6、§7、§8、§9）、`README.md` 第 4～8 節、`CALC_SETUP.md`、`CLAUDE.md`（第 11 節的四處，使用者已同意）。

## 風險

- **並行期的雜訊**：沒有網頁記帳、又沒有重新匯入時，每天都會收到不一致。訊息的提示會請你重新匯入。
- **版本 4 不能回頭**：主程式第一次寫入就升級，舊版程式（含舊的 `ledger-import`）不能再讀這個資料庫。要回舊版只能用升級前的備份。
- **切換後資料庫是唯一的來源**：資料庫壞掉時，訊號沿用上一次讀到的持股；重啟後就沒有持股可檢查。對策：
  - 每日備份（2b）；
  - 切回 `xlsx`，但 Calc 要先補記；
  - 2.2 的 WARN。
- **切換後誤用 `ledger-reimport.bat`**：還沒在網頁記過帳時，重新匯入會用舊的 xlsx 蓋掉資料庫。對策：切換當天在網頁記一筆（Q49）；文件寫明。
- **比對的範圍有限**：只比訊號用到的股票清單、持股與現金。備註、每日與每月總資產、設定的差異抓不到。
- **雙邊記帳的錯**（Q7 選 A）：同一筆交易兩邊的手續費寫法不同（例如四捨五入），平均成本與現金會差一點。門檻 0.01 可以容許一分錢以內的差，但累積多筆後可能超過。訊息會列出差多少，你再決定改哪一邊。

## 待確認問題

階段 4 沒有未決定的問題。

**已決定**：2026-12-05 使用者回覆「全部照建議確認」（由主 session 轉述；主 session 問的是「全部照 SD 的建議確認規格（包括 Q7 選 A、Q45 同意改 CLAUDE.md、C6 同意用副本驗收）嗎？」）。
- Q7：選 **A**。並行期網頁為主，Calc 照記一次並存檔（雙邊記帳，延續 2b 的 C3）；每日比對連續 10 次一致後才切換。B、C 在 §2.14 寫成替代做法。
- Q40：手動切換。程式只發「可以切換」，由使用者設 `LEDGER_READ_FROM=sqlite` 後重啟。
- Q41：合併後預設 `read-from=xlsx`、每日比對開、CSV 開。使用者已知道資料庫第一次被寫入就升到版本 4。
- Q42：比對紀錄存進資料庫（版本 4 的 `parallel_checks`）；只在不一致、或連續一致剛好達到 `required-days` 時發 Telegram。
- Q32：底稿設定照舊；`portfolio-now.xlsx` 不存在時改用最新的匯出檔（第 8 節）。
- Q43：CSV 用獨立的開關 `PORTFOLIO_NOW_CSV_EXPORT`，確定不會切回後才關。
- Q44：切回 xlsx 的文件寫兩種補法：主要是補記 Calc；緊急是用匯出檔取代 `portfolio-now.xlsx`（第 10 節）。
- Q45：**同意** DEV 照第 11 節改 `CLAUDE.md` 的四處（觀察清單定義、帳本與網頁一行、套件加 `web`、測試數與秒數）；測試指令的 `cd` 路徑不改。
- C6：**同意** DEV 用真實 `portfolio-now.xlsx` 的副本做 AC-22，條件照「工作位置與啟動限制」與 AC-22。
- Q46～Q54（SD 決定）：使用者沒有反對，定案。
- 沿用的需求文件 Q8、Q9，C1～C5，2b C3，階段 3 Q37 不變。
- 跟著改的地方：背景與目的的表、工作位置與啟動限制（AC-22、`CLAUDE.md`）、第 10 節 §2.14 的並行期與切回 xlsx、第 11 節標題、AC-22、AC-25、合併後請使用者確認第 3 項、影響範圍、風險。其他規格內容不變。

以下是使用者確認前的原文，保留供對照：

**要使用者決定**（規格已照建議寫；選別的再改規格）

- **Q7 並行期在哪裡記帳、要比對多久**（需求文件 Q7）
  - **建議 A：網頁為主，Calc 照記一次（雙邊記帳，延續 2b 的 C3）；每日比對連續 10 次一致後才切換。**
    - 開始那天：Calc 存檔 → `ledger-reimport.bat` → 網頁頁首顯示「一致」。之後每筆交易先在網頁記，再在 Calc 記並存檔，看網頁頁首的比對結果。
    - 怎麼避免雙邊記帳出錯：
      - 網頁頁首即時比對：Calc 存檔、網頁存檔後，下一次更新（30 秒內）就會顯示一致或列出差異。
      - 每天美東 03:40（台北 16:40）再比一次，不一致就發 Telegram，列出差在哪一檔、哪一項。
      - 並行期訊號仍讀 xlsx：網頁記錯不會影響訊號。
      - 第一次網頁記帳之後，重新匯入會被擋下：網頁的帳不會被 xlsx 蓋掉。
    - 這個做法驗證得最完整：切換前就確認網頁記的帳和 Calc 一樣。代價是至少兩週雙邊記帳。
  - **B：Calc 為主，資料庫靠 `ledger-reimport.bat` 跟上，不雙邊記帳。**
    - 比對只證明「讀資料庫」和「讀 xlsx」結果相同，這點每次重新匯入的核對其實已經證明過。
    - 網頁記帳到切換那天才開始，切換前沒有驗證。
    - 忘了重新匯入時，每天會收到不一致的提醒。
    - 切換那天：Calc 存檔 → 最後一次 `ledger-reimport.bat` → `LEDGER_READ_FROM=sqlite` → 之後只在網頁記帳。
  - **C：不並行。** AC-22（真實帳本副本）一致後，照 B 的「切換那天」直接切換。最快，但沒有每日比對期；有問題就切回 xlsx。
  - 三種程式都支援，只影響 §2.14 的寫法：主要流程照你的選擇寫，其他寫成替代做法。
  - 天數：`required-days` 預設 10，你可以改。這只是提醒，切換時間由你決定。

- **Q40 切換方式**
  - 建議：**手動**。連續一致達到建議次數時，程式只發「可以切換」；你在 `.env.local` 設 `LEDGER_READ_FROM=sqlite` 後重啟，才算切換。符合需求「確認一致後才切換」。
  - 選項：連續 N 次一致就自動切換。不建議：訊號的來源會在你沒注意時改變，並行期你也可能還在調整記帳方式。

- **Q41 合併後的預設值**
  - 建議：`read-from=xlsx`、每日比對開、CSV 開。合併後訊號的行為不變，比對自動開始（資料庫存在時才比）。
  - 要知道：合併後主程式第一次寫入資料庫就升到版本 4，舊版程式不能再讀（「風險」）。
  - 選項：預設 `sqlite`，合併就切換。不建議，等於跳過並行期。全部切換、穩定之後，要不要把預設改成 `sqlite`、簡化 README 給新使用者，之後另外決定。

- **Q42 比對紀錄與提醒的方式**
  - 建議 A：**存進資料庫**（版本 4 的 `parallel_checks`）。
    - 只在不一致時發 Telegram（每個交易日最多一則，靜音），連續一致達到建議次數時發一則「可以切換」。
    - 一致的日子只在網頁顯示「已連續一致 N 次」。
    - 理由：需求文件已決定「和帳本相關的排程，產出的數據都寫進 SQLite」；存起來才算得出連續次數，重新匯入也會帶過去。
  - 選項 B：不存，每個交易日都發一則靜音訊息（一致或不一致），你自己在 Telegram 數天數。
    - 不用升資料庫版本，程式簡單一些；
    - 但沒有連續次數，主程式重啟也不知道之前的結果；
    - 並行期每天多一則訊息。

- **Q32 `portfolio-now.xlsx` 退場後的匯出底稿**（階段 3 留下）
  - 建議：**設定照舊**（預設 `portfolio-now.xlsx`）；檔案不存在時，自動改用 `reports/` 最新的匯出檔，通知裡會提醒（第 8 節）。
    - 理由：你自己備份、搬走 `portfolio-now.xlsx` 之後，匯出照樣能用，不用改設定。
    - 匯出檔的版面和底稿相同，拿匯出檔當底稿階段 3 已經測過。
    - `portfolio-now.xlsx` 還在時（就算內容已經舊了）照樣用它：匯出只拿它的版面，資料全部來自資料庫。
  - 選項：
    - 不自動改用：找不到就 503，請你設 `LEDGER_EXPORT_BASE_FILE`；
    - 固定改用一份專用的底稿檔（例如你自己複製出來的 `portfolio-now-base.xlsx`）。

- **Q43 什麼時候停 CSV**
  - 建議：**獨立的開關**。切換後確認一段時間（例如一週）、確定不會切回，再設 `PORTFOLIO_NOW_CSV_EXPORT=false`。
    - 關掉後檔案留著不刪；
    - 現價照樣寫進資料庫；
    - 報價中斷訊息不再提 CSV。
  - 選項：切到 `sqlite` 就自動停 CSV。少一個設定，但切回 xlsx 之前，Calc 的 LivePrices 都不會更新。

- **Q44 切回 xlsx 時，文件要怎麼寫**
  - 切換之後只在網頁記帳，`portfolio-now.xlsx` 會停在切換那天。切回前要先把 Calc 補齊，否則訊號會用舊的持股。
  - 建議文件寫兩種補法：
    1. **（主要）** 照網頁的 Transactions，把切換後的交易補記到 Calc 並存檔，再切回。切回後每日比對自動恢復，可以確認補得完整。
    2. **（緊急）** 用最新的匯出檔取代 `portfolio-now.xlsx`：
       - 先備份原檔；
       - 開檔後要重新設定 LivePrices 的外部連結（CALC_SETUP）。

       這是階段 3 Q37「這次不寫進文件」的做法，這次只當緊急切回的選項寫進去。
  - 選項：只寫第 1 種。

- **Q45 `CLAUDE.md` 的修改**（需要你同意，DEV 才會改）
  - 要改的四處見第 11 節：
    - 觀察清單的定義；
    - 加一行帳本與網頁的說明；
    - 套件加 `web`；
    - 測試總數（「298 個」已經過時，2b 驗收時就提過）。
  - 測試指令的 `cd /g/ws_2026/stock` 不改：那是你在 `master` 用的路徑，worktree 的 agent 由規格提醒。
  - 建議：同意。

- **C6 用真實帳本的副本驗收**（AC-22）
  - 建議：照階段 3 C5 的條件做：
    - 只複製 `portfolio-now.xlsx` 到 repo 以外，不碰 `data/portfolio-ledger.db`；
    - 不啟動主程式；
    - dev-notes 只記結果與類別；
    - 用完刪除。

    這樣在合併前就能確認：你的帳本改讀資料庫之後，持股、均價、股票清單、總資產都和現在一樣。
  - 不同意：刪掉 AC-22，合併後由網頁頁首的比對結果確認。

**SD 依需求與現有規則決定**（使用者可以反對）

- **Q46 比對的項目與門檻**（3.1）：
  - 比的項目：股票清單（集合）、持有中股票的股數（1e-6 股）與平均成本（0.01）、現金餘額（0.01）。
  - 理由：這些正是訊號、關注清單、持股快照、模擬交易開戶會讀的資料。
    - 0.01 美元可以容許一分錢以內的手續費寫法差異，漏記或打錯一筆交易一定超過。
    - 不比總資產：兩邊的現價時間不同，一定對不上。
- **Q47 「持有中」與代號格式**：
  - 資料庫那一邊的持有中 ＝ 持有股數 > 0，殘股（< 1e-8）是 0。
  - 代號格式過濾和 xlsx 相同（`isTicker`）。
  - 和現在唯一的差別是殘股：xlsx 存檔值是 1e-12 股時，現在會被當成持有中。
- **Q48 每日比對的時間**：
  - 美東交易日 03:40（台北 16:40，夏令 15:40），在每日簡報與盤前之前：你醒著，來得及在當晚開盤前改好。
  - 收盤後（台北清晨）比，你可能還沒記完當晚的交易，容易誤報。
- **Q49 每日總資產自動記錄的條件不變**：
  - 仍然要有網頁記帳旗標（2b）。
  - 切換當天在網頁記一筆就會開始自動記錄，也會擋下 `ledger-reimport.bat` 蓋掉資料庫，所以寫進切換步驟。
- **Q50 sqlite 模式完全不讀 `portfolio-now.xlsx`**：
  - 包含修改時間，所以不會再有「比資料庫匯入的版本新」的提醒。匯出底稿除外，只當版面用。
  - 這就是需求的「停用 xlsx」。
- **Q51 `read-from` 的值不認得時，主程式啟動失敗**：
  - 不默默改用 xlsx，避免你以為切換了其實沒有。
  - 改設定時你一定在場（重啟 IntelliJ），會馬上看到錯誤。
- **Q52 兩份公式計算器這次不動**：
  - 網頁離線檢視依 2a 的 Q8 保留，選檔說明改成先建議匯出檔。
  - 匯出檔的存檔結果已經是重算過的，之後如果要精簡，可以另開需求：離線檢視改成只顯示存檔結果、刪掉網頁的計算器。
- **Q53 網頁即時比對**：
  - `GET /api/ledger` 時算，xlsx 與資料庫都沒變時沿用上一次的結果。
  - 不新增按鈕或寫入介面，網頁的對外連線規則不用改。
- **Q54 資料庫版本 4**：
  - 新增 `parallel_checks`，做法沿用 2a、2b 的升級與帶過去的規則。

**已決定，沿用**
- 需求文件 Q8：保留離線唯讀檢視（2a）。
- 需求文件 Q9：舊的持股快照不匯入（2b）。
- C1～C5：2a～階段 3 已確認。
- 2b C3：雙邊記帳到階段 4 為止。切到 `sqlite` 之後網頁不再顯示雙邊記帳提醒。
- 階段 3 Q37：用匯出檔取代 `portfolio-now.xlsx`。這次只在 Q44 當緊急切回的選項。

## 變更紀錄
- 2026-12-05 初版
- 2026-12-05 使用者回覆「全部照建議確認」：
  - Q7（A：網頁為主、Calc 照記，連續 10 次一致再切換）、Q40、Q41、Q42、Q32、Q43、Q44、Q45（同意改 `CLAUDE.md` 第 11 節的四處）、C6（同意 AC-22 用真實帳本副本）定案；Q46～Q54 沒有反對，定案；沿用的 Q8、Q9、C1～C5、2b C3、Q37 不變。
  - 跟著改：背景與目的的表、工作位置與啟動限制、第 10 節 §2.14（並行期照 A 寫、切回 xlsx 寫兩種補法）、第 11 節標題、AC-22、AC-25（拿掉「待使用者同意」，加測試數要和最後一次 `mvn test` 一致）、合併後請使用者確認第 3 項、影響範圍、風險。
  - 待確認問題改為已決定，原文保留。需求與其他 AC 不變。
