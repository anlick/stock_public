# 開發紀錄：美股帳本改用 SQLite：階段 4「主程式改讀 SQLite，舊檔退場」

## 進度（接續用）

- 2026-12-05 第 1 段：讀完規格與相關程式碼，開始實作。順序：資料庫版本 4 → 資料庫那一邊的讀法 → 比對 → 讀取來源 → 五個排程 → 每日比對 → `GET /api/ledger` → 現價排程與 CSV → 移除 `PortfolioPriceUpdateScheduler` → 報價中斷 → 匯出底稿 → 網頁 → 測試 → 文件 → AC-22。
- 第 2 段：主程式全部改完（可編譯）；既有測試照 AC-20 調整完（版本 3 → 4、不認得的版本 4 → 5、QuoteOutageMonitorTest 那一行、PaperTradingSchedulerTest 的 context 加 LedgerHoldingsSource、升級後多出空的 parallel_checks 表）；`LedgerTestDatabases.sample` 改回版本 3（規格的範例帳本）。
- 第 3 段：新測試 `LedgerSwitchFixture`、`LedgerComparisonTest`、`LedgerVersion4Test`、`LedgerReadSettingsTest`、`task/LedgerReadFromTest` 寫好並通過。
- 第 4 段：其餘測試全部寫完並通過（`LedgerCompareSchedulerTest`、`PortfolioPriceCsvToggleTest`、`LedgerExportBaseFallbackTest`、`web/LedgerApiCompareTest`、`LedgerImportVersion5Test`、`api/LedgerCompareSilentTest`、`QuoteOutageMonitorTest` 加兩個 AC-15 測試）。
- 第 5 段：網頁（第 9 節）、TRADING_GUIDE、README、CALC_SETUP、Javadoc、CLAUDE.md 第 1～3 處改完。
- 第 6 段：AC-22 做完（一致）；副本與暫時測試都已刪除。
- 第 7 段：換行統一 CRLF；全部測試通過（793 個）；CLAUDE.md 第 4 處；dev-notes 完整版。**實作完成。**

## 改動檔案

### 主程式（新增）

- `src/main/java/idv/anlick/stock/service/ledger/LedgerReadSettings.java`：`stock.ledger.read-from` 的解析（去頭尾空白、不分大小寫，只能是 `xlsx`／`sqlite`，其他值丟 `IllegalArgumentException` → context 啟動失敗）、`compare.*` 設定（`required-days` 小於 1 當作 1）、`comparing()`（xlsx 而且比對開著）；`@PostConstruct` 記剛好一行啟動 INFO：`Ledger read-from=sqlite: … database <絕對路徑>`／`Ledger read-from=xlsx: … from <xlsx 絕對路徑>; daily ledger comparison cron "0 40 3 * * MON-FRI" zone America/New_York`（關掉時 `disabled`）。
- `src/main/java/idv/anlick/stock/service/ledger/LedgerPortfolio.java`：規格 2.1 資料庫那一邊算好的結果（持股、股票清單、總資產 (USD)、現金餘額、`prices` 表），`side()` 給比對用；`isTicker` 的格式和 `PortfolioSheetReader.isTicker` 相同。
- `src/main/java/idv/anlick/stock/service/ledger/LedgerComparison.java`：3.1 的比對規則（股票清單集合、持股聯集、門檻、殘股 1e-8、項目順序與數字格式）、3.2 的連續一致次數、兩則 Telegram 訊息與提示；`Workbook` 介面（xlsx 那一邊由 task 套件實作）、`Unavailable` 例外（無法比對的原因）。
- `src/main/java/idv/anlick/stock/task/LedgerHoldingsSource.java`：依讀取來源給五個排程用的入口；sqlite 時用 `LedgerDatabase.readPortfolio()`，轉成和 xlsx 相同形狀的 `PortfolioSheet`（股數、均價 `BigDecimal.valueOf(double)`），總資產 `null` 或 ≤ 0 當作讀不到。
- `src/main/java/idv/anlick/stock/task/PortfolioWorkbookSide.java`：比對的 xlsx 那一邊（`PortfolioSheetReader.readForComparison`），讀不到時把原因（找不到、不是 xlsx、缺工作表／表頭／標籤、被鎖住）轉成 `LedgerComparison.Unavailable`。
- `src/main/java/idv/anlick/stock/task/LedgerCompareScheduler.java`：每日比對（`@ConditionalOnProperty stock.ledger.compare.enabled`，xlsx 模式才做；休市日、週末不做），結果寫進 `parallel_checks`，不一致或連續一致剛好達到建議次數時發 📒 訊息；一致／不一致時一行 INFO（日期、結果、項數、連續一致次數），讀不到時同一個原因只記一次（資料庫不存在 INFO，其他 WARN）。

### 主程式（修改）

- `src/main/resources/application.yml`：第 1 節的設定（`read-from`、`compare.*`、`csv-export-enabled`），刪掉 `direct-write-enabled`、`update-delay-ms`、`initial-delay-ms`；便宜區、portfolio-signal、持股快照、帳本等註解改成依讀取來源。
- `service/ledger/LedgerStore.java`：版本 4（`parallel_checks` 表）；寫入時 1～3 升到 4、補缺的表；≥ 5 不認得；`readChecks`／`insertChecks`（重新匯入時帶過去）。
- `service/ledger/LedgerDatabase.java`：`readPortfolio()`（唯讀交易內讀輸入、`prices` 與比對紀錄）、`writeCheck(date, checkedAt, workbookModified, items)`（同一天取代，不改 revision、不備份）、`Snapshot` 多帶比對紀錄。
- `service/ledger/LedgerImporter.java`：`replace=true` 換檔時 `parallel_checks` 和 `holdings_snapshots` 一起帶到新資料庫；版本 5 的訊息。
- `service/ledger/LedgerApi.java`：`source.readFrom`、`source.workbookModified`（sqlite 時 `null`）、`workbookNewer`（sqlite 時 `false`）、`compare`（`requiredDays`、`streak`、`lastRecorded`、`live{status, checkedAt, workbookModified, items, reason}`；比對關掉或 sqlite 時 `null`）。
- `service/ledger/LedgerExporter.java`：底稿不存在時改用報表資料夾裡最新的匯出檔（先比檔名的時間、再比 N），一個都沒有時 503（訊息含底稿路徑與 `LEDGER_EXPORT_BASE_FILE`）。
- `service/QuoteOutageMonitor.java`：Finnhub 中斷訊息的現價那一行依 `csv-export-enabled` 換文字。
- `task/PortfolioSheetReader.java`：`readForComparison`（Holdings、Settings 股票清單、Dashboard「現金餘額 (USD)」正下方那一格），`NotWorkbookException`／`LayoutException` 區分原因；既有的 `read`／`readTotalAssetsUsd` 不變。
- `task/PortfolioSignalScheduler.java`、`task/Watchlist.java`、`task/AfterCloseReportScheduler.java`、`task/PaperTradingScheduler.java`、`task/PortfolioPriceCsvScheduler.java`：加 sqlite 分支（`LedgerHoldingsSource`、`LedgerProblemLog` 去重 log）；xlsx 分支原封不動。`PortfolioPriceCsvScheduler` 另外依 `csv-export-enabled` 決定寫不寫 CSV（關掉時完全不碰 CSV），sqlite 時 CSV 的備用價格用 `prices` 表。
- `task/PortfolioPriceUpdateScheduler.java`：刪除（第 6 節）。
- Javadoc：`task/CheapZoneScheduler.java`、`task/ReportExporter.java`、`task/BacktestRunner.java`、`task/PortfolioSignalEvaluator.java`（改成依讀取來源）。
- `reports/portfolio-now.html`：第 9 節（見「設計取捨」）。

### 測試（新增）

- `service/ledger/LedgerSwitchFixture.java`（共同測試資料：範例帳本版本 3 ＋ E1、時間、網頁寫入、改 E1 存檔結果、亂碼檔、log 檢查）
- `service/ledger/LedgerComparisonTest.java`（18）、`service/ledger/LedgerVersion4Test.java`（5）、`service/ledger/LedgerReadSettingsTest.java`（6）、`service/ledger/LedgerExportBaseFallbackTest.java`（3）
- `task/LedgerReadFromTest.java`（11）、`task/LedgerCompareSchedulerTest.java`（12）、`task/PortfolioPriceCsvToggleTest.java`（7）、`task/LedgerImportVersion5Test.java`（1）
- `web/LedgerApiCompareTest.java`（6）、`api/LedgerCompareSilentTest.java`（1）
- `service/QuoteOutageMonitorTest.java` 加 2 個（AC-15）

### 測試（照 AC-20 調整）

- `LedgerTestDatabases.java`：`sample()` 改成版本 3（`toVersion3`：刪掉 `parallel_checks`、`user_version` 3），`toVersion2` 也刪 `parallel_checks`。
- 版本 3 → 4、不認得的版本 4 → 5：`LedgerDatabaseTest`、`LedgerImportWebEditsTest`、`LedgerImporterTest`、`LedgerDailyAssetSchedulerTest`、`web/LedgerApiTest`、`web/LedgerEditTest`、`web/LedgerExportWebTest`（含 `DisplayName` 的版本號與「版本是 5」）。
- 升級後多出空的 `parallel_checks`：`AfterCloseLedgerSnapshotTest`、`PortfolioPriceLedgerTest`、`web/LedgerEditTest` 比對寫入前後的資料表時先拿掉這張空表（屬於版本那一類）。
- `QuoteOutageMonitorTest` 第 56 行（AC-15）。
- 建構子／bean 條件：`PaperTradingSchedulerTest`（context 加 `LedgerHoldingsSource::xlsx`）、`web/LedgerTestServer`、`web/LedgerWebServerTest`（註冊 `LedgerReadSettings`、`PortfolioWorkbookSide`）。
- 刪除 `task/PortfolioPriceUpdateSchedulerTest.java`。

### 文件

- `TRADING_GUIDE.md`：新增 §2.14；§1、§2.1、§2.6、§2.8、§2.9、§2.10、§2.11（代號來源）、§2.12、§2.13、§6、§7、§8、§9 依第 10 節更新。
- `README.md` 第 4～8 節、`CALC_SETUP.md`（開頭一段、刪掉「可選：恢復直接寫入活頁簿」）。
- `CLAUDE.md` 依第 11 節修改（使用者已同意，Q45），只改四處：
  1. 第 3 行觀察清單 → `（`stock-symbols.txt` ∪ `portfolio.xlsx` ∪ 帳本的股票清單與持股）`；
  2. 條列加「帳本：SQLite `data/portfolio-ledger.db`…」一項（文字照第 11 節）；
  3. 套件那一行加 `web`（網頁與帳本介面）；
  4. 「全部測試（約 160 秒，793 個）」（最後一次 `mvn test` 的結果）。測試指令的 `cd` 路徑不變。

### 名稱（給 QA 對照）

- 資料表 `parallel_checks`：`check_date TEXT PRIMARY KEY`（美東日期）、`checked_at`、`workbook_modified`、`differences INTEGER`、`items TEXT`（JSON 陣列）。
- `GET /api/ledger`：`source.readFrom`、`source.workbookModified`、`source.workbookNewer`；`compare.requiredDays`、`compare.streak`、`compare.lastRecorded{date, differences}`、`compare.live{status: consistent|mismatch|unavailable, checkedAt, workbookModified, items, reason}`。
- log 主詞（`LedgerProblemLog` 的 `failed`／`skipped`／`resumed`）：`Ledger holdings read for portfolio signals`、`Ledger tickers read for the watchlist`、`Ledger holdings read for the snapshot`、`Paper trading account opening`、`Ledger ticker list read`、`Ledger compare`、`Ledger compare record`；每日比對的 INFO：`Ledger compare for <日期>: consistent|mismatch, <n> item(s), streak <s>`（寫入失敗時 `streak unknown (not recorded)`）。

## AC 對照

- AC-1：`application.yml`、`LedgerReadSettings`、`LedgerCompareScheduler` 的 `@ConditionalOnProperty` ｜ 測試：`LedgerReadSettingsTest#applicationYml`、`#parse`、`#startup`、`#sqliteStartupLine`、`#xlsxStartupLine`、`#requiredDaysAndComparing`；`PortfolioPriceCsvToggleTest#beanConditions`
- AC-2：`PortfolioSignalScheduler#readLedger`、`LedgerHoldingsSource#read` ｜ 測試：`LedgerReadFromTest#signals`、`#signalsKeepTheLastHoldings`、`#signalsWithoutDatabase`
- AC-3：`Watchlist`（sqlite 分支）、`LedgerPortfolio.isTicker` ｜ 測試：`LedgerReadFromTest#watchlist`、`#oversoldIsNotHeld`、`#tickerFormatAgrees`
- AC-4：`AfterCloseReportScheduler`（sqlite 分支） ｜ 測試：`LedgerReadFromTest#snapshot`、`#snapshotWithGarbledDatabase`
- AC-5：`PaperTradingScheduler`（開戶資金依讀取來源） ｜ 測試：`LedgerReadFromTest#paperTradingOpens`、`#paperTradingWaitsForPrices`
- AC-6：同上 ｜ 測試：`LedgerReadFromTest#bothModesAgree`；既有的 xlsx 模式測試全部通過
- AC-7：`LedgerComparison.compare`、`PortfolioWorkbookSide`、`LedgerPortfolio.side` ｜ 測試：`LedgerComparisonTest#unchanged`、`#webBuy`、`#webAddsStock`、`#webDeletesStock`、`#webSellsAll`、`#averageCostThreshold`、`#sharesThreshold`、`#residualShares`、`#cashThreshold`、`#manyItems`（另有 `#rules`、`#formats`）
- AC-8：`PortfolioWorkbookSide`、`LedgerDatabase.readPortfolio` ｜ 測試：`LedgerComparisonTest#workbookUnavailable`、`#databaseUnavailable`
- AC-9：`LedgerCompareScheduler`、`LedgerDatabase.writeCheck`、`LedgerComparison.mismatchMessage`／`readyMessage`／`streak` ｜ 測試：`LedgerCompareSchedulerTest`（12 個：`#c`、`#mismatch`、`#mismatchWithoutWebEdits`、`#manyItems`、`#ready`、`#interrupted`、`#skips`、`#missingDatabase`、`#garbledWorkbook`、`#unknownVersion`、`#writeFailureStillSends`、`#rereadsTheWorkbook`）；`LedgerComparisonTest#streak`、`#mismatchMessage`、`#mismatchMessageVariants`、`#readyMessage`；靜音：`api/LedgerCompareSilentTest#compareMessagesAreSilent`
- AC-10：`LedgerApi`（`compare`、`source`） ｜ 測試：`web/LedgerApiCompareTest#liveComparison`、`#recorded`、`#unavailable`、`#disabled`、`#sqliteMode`、`#rereadsTheWorkbook`（每次 GET 後資料庫位元組不變）
- AC-11：`LedgerStore`、`LedgerDatabase`、`LedgerImporter` ｜ 測試：`LedgerVersion4Test#importCreatesVersion4`、`#upgradesOnWrite`、`#leavesVersion5Alone`、`#carriesChecksAndSnapshots`、`#exportsVersion4`；`LedgerImportVersion5Test#refusesVersion5`；GET 503：`web/LedgerApiTest`（版本 5）
- AC-12：`PortfolioPriceCsvScheduler`（`csv-export-enabled`） ｜ 測試：`PortfolioPriceCsvToggleTest#csvOffKeepsTheFile`、`#csvOffCreatesNothing`；`true` 時既有的 `PortfolioPriceCsvSchedulerTest`、`PortfolioPriceLedgerTest` 通過
- AC-13：`PortfolioPriceCsvScheduler`（sqlite 分支） ｜ 測試：`PortfolioPriceCsvToggleTest#sqliteMode`、`#sqliteKeepsTheLastList`
- AC-14：刪除 `PortfolioPriceUpdateScheduler` ｜ 測試：`PortfolioPriceCsvToggleTest#directWriteIsGone`、`#directWriteSettingIsIgnored`
- AC-15：`QuoteOutageMonitor` ｜ 測試：`QuoteOutageMonitorTest`（第 56 行與最後兩個測試）
- AC-16：`LedgerExporter`（底稿 fallback） ｜ 測試：`LedgerExportBaseFallbackTest#usesTheNewestExport`、`#noExport`、`#baseExists`
- AC-17：`PortfolioWebPageTest` 沒改，7 個通過
- AC-18：`reports/portfolio-now.html`：`readsLedger`、`renderApiStatus`（「訊號讀：」、`#dual` 在 sqlite 隱藏）、`compareStatus`／`compareHint`（三種狀態，全部項目，提示依 `webEditedAt`）、`firstEdit(a)`（確認文字依讀取來源）、離線選檔說明；自動更新沿用既有的不蓋表單邏輯（沒有改） ｜ QA 讀程式碼
- AC-19：全部新測試用 `@TempDir`、`Clock.fixed`、隨機埠、Telegram 替身，不連網、不含真實資料 ｜ `mvn test` 結束碼 0
- AC-20：見上面「測試（照 AC-20 調整）」
- AC-21：五個排程的 xlsx 分支沒有改（`readSheet`／`readPortfolioNow`／開戶／代號清單都還是同樣的 `PortfolioSheetReader`／`PortfolioTickerReader` 呼叫與錯誤處理；sqlite 分支在最前面判斷後另走一個方法） ｜ QA 讀程式碼
- AC-22：見下面「AC-22：真實帳本副本」
- AC-23：`TRADING_GUIDE.md`（§2.14 新增；§1、§2.6、§2.8、§2.9、§2.10、§2.12、§2.13、§6、§7、§8、§9 更新；「持股仍讀 `portfolio-now.xlsx`，不讀 SQLite 帳本」已刪；§9 預設值和 `application.yml` 一致）
- AC-24：`README.md` 第 4～8 節、`CALC_SETUP.md`、`application.yml` 註解
- AC-25：`CLAUDE.md` 四處（見上）

## AC-22：真實帳本副本

做法：只把 `G:\ws_2026\stock\portfolio-now.xlsx` 複製到 scratchpad 底下新建的資料夾（repo 以外）；資料庫、核對報表都放在那個資料夾。`data/portfolio-ledger.db` 與原檔沒有開啟寫入，沒有啟動主程式。用一個不提交的暫時 JUnit 類別（只在設了環境變數時執行，只印結果與類別，不印代號、股數、金額、檔數）：

1. 匯入：直接呼叫 `LedgerImporter`（`ledger-import.ps1` 經 `spring-boot:run` 執行的就是它；不經 ps1 是為了資料庫與報表都放在暫存資料夾，同階段 3 AC-20）。**結束碼 2**：不一致全部是 Holdings「配置差異」、備註「這格沒有公式」（帳本公式問題，和階段 1、階段 3 相同的那一類），無法比對 0。
2. 副本 LivePrices 有價格的列寫進暫存資料庫的 `prices`（`LedgerDatabase.writePrices`）。
3. 3.1 的比對（`PortfolioWorkbookSide` 對 `LedgerDatabase.readPortfolio().side()`）：**一致，0 項**。
4. xlsx 模式（`PortfolioSheetReader.read`、`readTotalAssetsUsd`）與 sqlite 模式（`LedgerHoldingsSource.read`）各讀一次：
   - 持有中的代號集合：**相同**；
   - 每一檔的持有股數與平均成本（1e-6）：**全部相同**；
   - 股票清單（含順序）：**相同**；
   - 總資產（xlsx 的 Dashboard 對資料庫算的，1e-6）：**相同**。
5. 副本、暫存資料庫、核對報表、暫時測試類別（含編譯檔與 surefire 報告）與暫存資料夾都**已刪除**。

## 設計取捨

- **每一輪一行 INFO（3.4）與「讀不到」**：一致／不一致的那一輪記剛好一行 INFO（日期、結果、項數、連續一致次數）。讀不到的那一輪不存紀錄，只經過 `LedgerProblemLog` 去重（資料庫不存在 INFO、其他 WARN，同一個原因連續發生只記一次，AC-9 要求「兩輪只有一行」），所以讀不到時不另外再記一行 INFO。
- **寫入比對紀錄失敗**：不一致照樣發 Telegram（連續一致次數算 0），INFO 寫 `streak unknown (not recorded)`，例外不傳出排程方法；可以切換的訊息不發（沒有紀錄就不能確定連續次數）。
- **AC-5 開戶資金**：讀到的總資產是 9,877.849（`LedgerHoldingsSource` 給 `PaperTradingScheduler` 的值，測試誤差 1e-6）；`PaperAccount.open` 原本就把資金四捨五入到 0.01，帳戶裡是 9,877.85。這是既有行為，xlsx 模式也一樣，沒有改；AC-6 比的是兩種模式相同。
- **範例帳本是版本 3**：匯入工具現在建立版本 4，所以 `LedgerTestDatabases.sample()` 匯入後用 `toVersion3` 回到規格說的版本 3（刪掉空的 `parallel_checks`）；`toVersion2` 也一併刪。升級後多出的空 `parallel_checks` 在既有的「寫入前後資料表相同」比對裡先拿掉，屬於 AC-20 的版本那一類。
- **代號格式在兩個地方**：`service.ledger` 不能依賴 `task`，所以 `LedgerPortfolio.isTicker` 複製了 `PortfolioSheetReader.isTicker` 的正規式；`LedgerReadFromTest#tickerFormatAgrees` 確認兩者對同一批字串的判斷相同。
- **比對的 xlsx 那一邊用介面反轉**：`LedgerComparison.Workbook` 在 `service.ledger`，實作 `PortfolioWorkbookSide` 在 `task`（重用 `PortfolioSheetReader` 的讀法），網頁 API 與每日比對共用同一個實作。
- **`GET /api/ledger` 的即時比對**：每次 GET 都依 xlsx 的修改時間與大小、資料庫的 revision 與匯入時間判斷要不要重算，沒變就沿用上一次的結果（網頁每 30 秒拿一次，不用每次都讀 xlsx；`checkedAt` 是真正讀 xlsx 比對的時間）；`unavailable` 不沿用，下一次 GET 再讀。Calc 存檔或網頁存檔後下一次 GET 就是新結果。GET 不存比對紀錄，資料庫位元組不變。
- **網頁**：
  - 不一致的項目每一項前面加「・」，和 Telegram 相同；警告列加 `white-space: pre-line` 讓每一項一行。
  - 離線選檔說明的標題改成「選取檔案就能看帳本」，先建議選匯出檔（第 9 節）。
  - 「匯出 xlsx」按鈕的提示加上「找不到時改用最新的匯出檔」。
  - 沒有新增任何 fetch 或寫入方法；`compare` 是 `null` 時（比對關掉、sqlite 模式）不顯示比對。
- **Telegram 靜音**：📒 兩則訊息沒有 🟢買進／🔴賣出，`SignalStrength.containsTradeSignal` 判斷不是買賣訊號，依 `telegram.silent-non-signal` 靜音；`api/LedgerCompareSilentTest` 直接測 `TelegramApi.isSilent`。
- **規格沒列但跟著改的說明**：§2.11 的回測代號來源與 `BacktestRunner` 的 Javadoc（回測用 `Watchlist`，會跟著讀取來源）；`PortfolioSignalEvaluator` 的類別說明。README 第 8 節加了啟動失敗、找不到資料庫、資料庫讀不懂、📒 不一致四列。
- **`QuoteOutageMonitor` 的占位字串**：之前寫成檔案裡的 NUL 字元，git 會把整個檔當成二進位；改成 Java 跳脫字元 `"\0prices"`，行為不變。
- 換行：新增與修改的檔案都統一成 CRLF（和工作目錄其他檔案相同，`core.autocrlf=true`）。

## 測試結果

- `mvn -q -B -o test` 結束碼 0：共 **793** 個，失敗 0、錯誤 0、略過 1（既有的 `PortfolioPriceCsvSchedulerTest` 那一個，要有真實活頁簿才跑），約 160 秒。
- 這次新增 72 個（新類別 70 個 ＋ `QuoteOutageMonitorTest` 2 個），刪除 `PortfolioPriceUpdateSchedulerTest` 3 個。
- `PortfolioWebPageTest` 7 個照樣通過（AC-17）。

## 修正紀錄

- （尚無）
