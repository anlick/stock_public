# 驗收：美股帳本改用 SQLite：階段 4「主程式改讀 SQLite，舊檔退場」

驗收範圍：worktree `G:\ws_2026\stock\.claude\worktrees\sqlite-ledger`（branch `sqlite-ledger`），對照的文件如下：
- `spec.md`：含 2026-12-05 使用者「全部照建議確認」，Q7 選 A、Q45、C6 同意。
- `dev-notes.md`。
- `qa-report.md` 第 1 輪：PASS，無必修項。

SD 用 Read／Grep 打開實作與測試，逐條對照。以下幾件事 SD 沒有做：
- 沒有跑 `mvn test`。測試結果採 QA 第 1 輪：793 個，失敗 0、錯誤 0、略過 1（既有、要有真實活頁簿才跑），結束碼 0。
- 沒有啟動主程式。
- 沒有讀使用者的真實帳本。

## AC 對照

- AC-1：✅ 設定、啟動與 bean 的條件。
  - `application.yml` 第 47、71～80 行和第 1 節相同；`direct-write-enabled`、`update-delay-ms`、`initial-delay-ms` 已刪。
  - `LedgerReadSettings.parse` 會去頭尾空白、不分大小寫。其他值丟例外，訊息含 `stock.ledger.read-from`、收到的值、`xlsx 或 sqlite`。
  - 啟動時剛好一行 INFO：sqlite 模式寫資料庫路徑；xlsx 模式寫 xlsx 路徑與 cron、時區，比對關掉時寫 `disabled`。
  - `LedgerCompareScheduler` 掛 `@ConditionalOnProperty(stock.ledger.compare.enabled)`；現價排程的條件已拿掉。
  - 測試：`LedgerReadSettingsTest` 6 個、`PortfolioPriceCsvToggleTest#beanConditions`。
- AC-2～AC-5：✅ sqlite 模式的讀法。
  - `LedgerHoldingsSource.read` 用 `LedgerDatabase.readPortfolio()`：唯讀快照，算法同 `GET`。持股與股票清單轉成和 xlsx 相同的 `PortfolioSheet`，代號格式依 `isTicker` 過濾。總資產是 `null` 或 ≤ 0 時當作讀不到。
  - `LedgerPortfolio.of` 的代號都去頭尾空白、轉大寫，股票清單去重複。
  - 測試 `LedgerReadFromTest` 把 `portfolio-now.xlsx` 指向亂碼檔，逐項確認：
    - 訊號：AAA 90 股、平均成本 10.677333…；網頁 add BUY 後下一輪是 100 股、10.69756875。資料庫壞掉時沿用上一輪，WARN 只有一行；資料庫不存在時 INFO 一行，不建立檔案。
    - 關注清單：三個代號集合正確；格式不對的代號、超賣的 −5 股都不算進去。
    - 持股快照：只有 AAA；資料庫壞掉時兩邊都不寫，`updateReturns` 照樣呼叫。
    - 開戶資金：9,877.849；缺現價時不開戶，補回後下一輪開戶。
    - log 都沒有提到 xlsx，也都通過 log 檢查。
- AC-6：✅ `LedgerReadFromTest#bothModesAgree`：用 E1 ＋ 範例帳本，兩種模式的持股、候選、三個代號集合、快照的列、開戶資金都相同。既有的 xlsx 模式測試全過。
- AC-7、AC-8：✅ 比對規則與無法比對的情況。
  - `LedgerComparison.compare` 照 3.1 寫：
    - 股票清單用集合比，依代號排序；持股比兩邊持有中的聯集，同一檔先股數、再平均成本，現金放最後。
    - 門檻：股數 1e-6，平均成本與現金 0.01。殘股（< 1e-8）當 0，負數不算持有中。
    - 數字格式為 HALF_UP、千分位，不顯示 −0。
  - 現金讀 Dashboard「現金餘額 (USD)」的正下方，讀法同總資產。
  - `LedgerComparisonTest` 逐字比對：a～j 每一個情境的全部項目；AC-8 的五種無法比對與原因文字；3.2 兩則訊息的全文，也就是規格的範例。
- AC-9：✅ 每日比對排程。
  - `LedgerCompareScheduler` 依序：sqlite 模式不做事（不讀 xlsx）→ 不是交易日不做事 → 比對 → 無法比對時不存紀錄、不發訊息、同一個原因只記一次 log → `writeCheck` → 不一致就發訊息；連續一致次數剛好等於 `required-days` 時發「可以切換」。例外都不會傳出排程方法。
  - `LedgerCompareSchedulerTest` 12 個測試涵蓋：
    - 規格每個情境：一致、不一致、沒有網頁記帳旗標、超過 10 項、連續 9→10→11、中間有不一致時 streak 4 與同一天取代、休市／週六／sqlite 模式、資料庫不存在、亂碼 xlsx、版本 5。
    - 另外兩項：寫入失敗仍發不一致、每一輪都重讀 xlsx。
    - 確認 `revision`、`web_edited_at` 不變，沒有產生備份；log 都通過 log 檢查。
  - 靜音：`api/LedgerCompareSilentTest`，訊息不交給 `SignalLog`。
- AC-10：✅ `GET /api/ledger`。
  - `LedgerApi` 只在 xlsx 模式且比對開著時才有 `compare`（含 `requiredDays`、`streak`、`lastRecorded`、`live`），否則是 `null`。
  - `live` 的快取鍵是 xlsx 的路徑、修改時間、大小，加上資料庫的 `revision` 與匯入時間。`unavailable` 的結果不快取。
  - sqlite 模式不讀 xlsx 的修改時間：`workbookModified` 是 `null`、`workbookNewer` 是 `false`，沒有「重新匯入」的提醒（匯出用的 warnings 也一樣）。
  - 測試：`web/LedgerApiCompareTest` 6 個，用真的 Tomcat，確認每次 GET 後資料庫位元組不變。
- AC-11：✅ 資料庫版本 4。
  - `LedgerStore`、`LedgerDatabase`、`LedgerImporter`：寫入時版本 1～3 升到 4，≥ 5 不碰檔案；`replace=true` 換檔時帶過 `parallel_checks` 與 `holdings_snapshots`。
  - 測試：`LedgerVersion4Test` 5 個、`LedgerImportVersion5Test`、`web/LedgerApiTest`（版本 5 回 503）；階段 3 的匯出測試照樣通過。
- AC-12、AC-13：✅ 現價排程與 CSV。
  - `PortfolioPriceCsvScheduler` 只在 `csvExportEnabled` 時讀寫 CSV；關掉時代號清單用 `Map.of()` 決定，完全不碰 CSV。資料庫每一輪照寫。
  - sqlite 模式的代號清單：帳本股票清單 ∪ `stock-symbols.txt`。CSV 的備用價格取 `prices` 表的價格與時間。
  - 測試：`PortfolioPriceCsvToggleTest`。CSV 關掉時檔案的位元組與修改時間都不變、沒有暫存檔、不會新建；sqlite 模式的 CSV 是 `AAA,13.5` → `BBB,20,<prices 表時間>` → `ZZZ`，log 沒有提到 xlsx。
- AC-14：✅ `PortfolioPriceUpdateScheduler` 與它的測試已刪，src 和文件裡 grep 不到 `direct-write`。設 `direct-write-enabled=true` 時 context 照常啟動（`PortfolioPriceCsvToggleTest`）。
- AC-15：✅ `QuoteOutageMonitor` 依 `csv-export-enabled` 換那一行，兩種文字和規格相同。`QuoteOutageMonitorTest` 改了第 56 行，另外新增 2 個測試。
- AC-16：✅ `LedgerExporter.latestExport` 只看底稿「不存在」的情況。
  - 依檔名的時間、再依 N（沒有 `-N` 當 1）挑最新的匯出檔，其他檔名不看。
  - 改用匯出檔時 warnings 寫「找不到底稿 …，改用最新的匯出檔 … 當底稿」；一個匯出檔都沒有時回 503，訊息含 `LEDGER_EXPORT_BASE_FILE`。
  - 測試：`LedgerExportBaseFallbackTest` 3 個。
- AC-17：✅ `PortfolioWebPageTest` 沒改，7 個測試照樣通過。
- AC-18：✅ SD 也讀了 `reports/portfolio-now.html`：
  - 頁首「訊號讀：」依 `source.readFrom`（第 1332、1337 行）。
  - 一致、不一致、無法比對三種顯示（第 1357～1363 行）；不一致時全部列出，最後是提示。
  - 第一次記帳確認的文字依讀取來源（第 1436 行）；sqlite 模式隱藏 `#dual`。
  - `file:` 模式的選檔說明先建議匯出檔（第 139 行）。
  - 沒有新增 fetch 或寫入方法。
- AC-19：✅ 新測試都用 `@TempDir`、`Clock.fixed`、隨機埠、Telegram 替身，資料都是虛構的。`mvn test` 結束碼 0（QA）。
- AC-20：✅ 既有測試的改動都在允許範圍內。
  - 允許範圍：版本號、`QuoteOutageMonitorTest` 那一行、刪除 `PortfolioPriceUpdateSchedulerTest`、bean 註冊。
  - 規格沒有明列的兩類，SD 同意 QA 的判斷，算在「版本 3 → 4」那一類：
    1. 比對寫入前後時，先拿掉升級後多出的空表 `parallel_checks`；
    2. `LedgerTestDatabases.sample()` 降回版本 3，維持規格的範例帳本。
- AC-21：✅ 五個排程的 xlsx 分支，呼叫的 `PortfolioSheetReader`／`PortfolioTickerReader` 與錯誤處理都和改版前相同（QA 逐檔看了 diff）。SD 讀 `PortfolioPriceCsvScheduler#workbookTickers`，確認是原本的程式碼搬成方法。
- AC-22：✅ 依 dev-notes 的紀錄。
  - 做法：只把 xlsx 複製到 repo 外；匯入結束碼 2，原因只有 Holdings「配置差異」沒有公式，和前面幾個階段同一類。
  - 結果：比對 0 項；兩種模式的持有中集合、股數、均價、股票清單（含順序）、總資產都相同。
  - 暫存資料都已刪除，dev-notes 沒有任何個人數字。
- AC-23：✅ 見下面「TRADING_GUIDE.md 同步」。
- AC-24：✅ README、CALC_SETUP、`application.yml` 都已更新。
  - README 第 4 節：切換後不讀 xlsx；LivePrices 只有 Calc 記帳時要做；網頁頁首。
  - README 第 5 節：兩個環境變數。
  - README 第 6 節：開戶、帳本匯入、切換。
  - README 第 7 節：改看啟動 log 與「現價」分頁。
  - README 第 8 節：新增四列。
  - CALC_SETUP：開頭加一段，刪掉「恢復直接寫入活頁簿」。
  - `application.yml`：註解改成依讀取來源。
- AC-25：✅ `CLAUDE.md` 只改了四處（使用者已同意，Q45）：
  - 第 3 行觀察清單；
  - 第 7 行套件加 `web`；
  - 第 9 行帳本說明（文字照第 11 節）；
  - 第 16 行「約 160 秒，793 個」。

  測試指令的 `cd` 路徑沒動。

## TRADING_GUIDE.md 同步：✅

- §2.14（第 1098～1202 行）新增，涵蓋第 10 節列的每一項：
  - 三個時期；並行期照 Q7 的 A 寫，含「怎麼避免雙邊記帳出錯」四點，B、C 列為替代做法。
  - 每日比對的時間、項目、門檻，以及不比總資產的理由；兩則訊息的全文；連續一致次數怎麼算。
  - 不一致時怎麼處理。
  - 切換（含當天在網頁記一筆）、sqlite 模式讀不到時的行為、退場、切回 xlsx 的兩種補法。
- §1：第 26 行新增 📒 列，第 37 行的靜音清單加上 📒。
- §2.6：寫兩種讀取來源；「持股仍讀 `portfolio-now.xlsx`，不讀 SQLite 帳本」grep 不到了。
- §2.8：CSV 那一列（第 429 行）。
- §2.11（DEV 多改的）：回測的代號來源依讀取來源，符合實際行為。
- §2.12：開頭的提醒（第 883 行）。
- §2.13：頁首比對（第 967 行）、現價（第 969 行）。
- §7：例行流程加並行期一項（第 1329 行）。
- §9：
  - 主表加 `read-from`、`compare.*`、`csv-export-enabled`（第 1428、1437～1441 行），預設值和 `application.yml` 一致；
  - 環境變數加兩項（第 1489 行）；
  - 「`LEDGER_READ_FROM` 改了一定要重新啟動」（第 1491 行）。
- §2.9、§2.10、§6、§8 的細部文字：SD 只做關鍵字抽查，和 QA 相同；README 第 6 節的開戶說明已對上。

## 結論與備註

每一條 AC 都有對應的實作與測試，QA 判 PASS，`TRADING_GUIDE.md`、README、CALC_SETUP、`CLAUDE.md` 都已同步。**驗收通過。**

不影響驗收的小地方（不退回）：
1. **3.4「每一輪剛好一行 INFO」**：無法比對的那一輪不另記 INFO，只照 2.2 去重記一次 INFO 或 WARN。這是為了符合 AC-9「兩輪只有一行」，dev-notes 有寫，SD 接受。
2. **寫入比對紀錄失敗時**：不一致照樣發，「可以切換」不發，因為沒有紀錄就算不出連續次數。規格沒寫到這種情況，這個做法合理。
3. **兩則 📒 訊息的換行**：用 `System.lineSeparator()`，和既有的訊息（簡報、便宜區等）一致。
4. **`CLAUDE.md` 的「約 160 秒」**：是 DEV 那台機器的量測值，負載不同會有出入。

留給合併後或之後的事項：
- **合併前**：改動都還沒有 commit（照指示不 commit），任務資料夾 `docs/tasks/20261205-ledger-switch/` 也要一起提交。
- **合併後第一次啟動前（建議）**：使用者自己複製一份 `data/portfolio-ledger.db`。
  - 合併後的主程式約 30 秒內第一次寫入現價，就會把資料庫升到版本 4，之後舊版程式不能讀。
  - 現價寫入不觸發備份，`data/backups/` 不一定有升級前的檔。
- **合併後請使用者確認**（規格同名一節第 1～5 項）：
  1. 啟動 log 有 `Ledger read-from=xlsx: …` 那一行。
  2. 網頁頁首有「訊號讀：portfolio-now.xlsx」與比對結果。沒有在網頁記過帳、卻顯示不一致時，先跑一次 `ledger-reimport.bat`。
  3. 照 Q7 的 A 開始並行期：Calc 存檔 → `ledger-reimport.bat` → 頁首顯示「一致」，之後每筆交易網頁與 Calc 都記。不一致時，台北 16:40（夏令 15:40）會收到 📒 訊息；連續 10 次一致時收到「可以切換」。
  4. 切換：`.env.local` 加 `LEDGER_READ_FROM=sqlite`，重啟主程式，確認 log 與頁首；當天在網頁記一筆帳。之後幾天留意持股賣點、觀察買點、簡報的「持有」標示。切換之後不要再用 `ledger-reimport.bat`。
  5. 退場：確定不會切回後設 `PORTFOLIO_NOW_CSV_EXPORT=false`；自己備份 `portfolio-now.xlsx` 與 CSV 後再處理；按一次「匯出 xlsx」確認還能匯出。
- **補充驗測沒有做**：要啟動主程式，不是 AC。要做的話，先由主 session 問過使用者，再照規格「補充驗測」一節的條件做：8080 沒被佔用、關掉推播與排程、所有路徑指向暫存資料夾、驗完停掉。
- **之後另外決定**（範圍外）：
  - 預設值改成 `sqlite`、簡化新使用者的 README（Q41）；
  - 離線檢視只顯示存檔結果，刪掉網頁的計算器（Q52）；
  - 退場穩定之後，要不要移除 xlsx 模式的程式碼；
  - 在網頁看比對歷史。

RESULT: ACCEPT
