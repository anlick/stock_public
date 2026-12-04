# QA 報告：階段 4 主程式改讀 SQLite，舊檔退場

## 第 1 輪（PASS）

### AC 檢查
(依 dev-notes 的對照加上我讀程式與 diff 的結果；測試名稱見 dev-notes「AC 對照」，我跑了全部測試，全數通過)
- AC-1：PASS｜LedgerReadSettingsTest（applicationYml、parse、startup、sqliteStartupLine、xlsxStartupLine、requiredDaysAndComparing）、PortfolioPriceCsvToggleTest#beanConditions；application.yml 第 47、71～80 行與規格相同，direct-write-enabled、update-delay-ms、initial-delay-ms 已刪（grep 確認）
- AC-2：PASS｜LedgerReadFromTest#signals、#signalsKeepTheLastHoldings、#signalsWithoutDatabase；PortfolioSignalScheduler.readLedger 沿用 lastKnownSheet
- AC-3：PASS｜LedgerReadFromTest#watchlist、#oversoldIsNotHeld、#tickerFormatAgrees
- AC-4：PASS｜LedgerReadFromTest#snapshot、#snapshotWithGarbledDatabase；AfterCloseReportScheduler.readLedger 失敗時 return（signalLog.updateReturns 的呼叫位置未動）
- AC-5：PASS｜LedgerReadFromTest#paperTradingOpens、#paperTradingWaitsForPrices；PaperTradingScheduler.ledgerCapital
- AC-6：PASS｜LedgerReadFromTest#bothModesAgree；既有 xlsx 模式測試全過
- AC-7：PASS｜LedgerComparisonTest（a～j 各情境、rules、formats）
- AC-8：PASS｜LedgerComparisonTest#workbookUnavailable、#databaseUnavailable
- AC-9：PASS｜LedgerCompareSchedulerTest 12 個；LedgerCompareScheduler.java 邏輯對照 3.2 的步驟 1～8（xlsx 才做、交易日判斷、無法比對不存不發、寫入失敗仍發不一致、streak 剛好等於 required-days 才發）；LedgerCompareSilentTest
- AC-10：PASS｜web/LedgerApiCompareTest 6 個（含 GET 後資料庫位元組不變）
- AC-11：PASS｜LedgerVersion4Test 5 個、LedgerImportVersion5Test、LedgerApiTest（版本 5 回 503）
- AC-12：PASS｜PortfolioPriceCsvToggleTest#csvOffKeepsTheFile、#csvOffCreatesNothing；PortfolioPriceCsvSchedulerTest、PortfolioPriceLedgerTest 通過
- AC-13：PASS｜PortfolioPriceCsvToggleTest#sqliteMode、#sqliteKeepsTheLastList
- AC-14：PASS｜PortfolioPriceUpdateScheduler 與其測試已刪（git status 為 D，grep 在 src 內只剩斷言它不存在的測試）；#directWriteIsGone、#directWriteSettingIsIgnored
- AC-15：PASS｜QuoteOutageMonitorTest 第 56 行改動加 finnhubLineWithCsv、finnhubLineWithoutCsv
- AC-16：PASS｜LedgerExportBaseFallbackTest#usesTheNewestExport、#noExport、#baseExists
- AC-17：PASS｜PortfolioWebPageTest 7 個通過，且該檔未被修改
- AC-18：PASS（讀程式碼）｜reports/portfolio-now.html：readsLedger 與「訊號讀：」（第 1331～1337 行）；compareStatus 三種狀態，不一致時全部項目逐行列出，提示依 webEditedAt（compareHint）；sqlite 時 #dual 隱藏（第 1343 行）；第一次記帳確認文字依讀取來源（第 1434～1436 行）；file: 模式選檔說明先建議匯出檔（第 139 行）；git diff 沒有新增 fetch(，既有 fetch 的 method 也沒有新增；自動更新邏輯未動
- AC-19：PASS｜mvn test 結束碼 0；新測試用 @TempDir、Clock.fixed、隨機埠、Telegram 替身
- AC-20：PASS｜逐檔看 -w diff，既有測試的改動只有：版本 3→4、4→5（含 DisplayName）、QuoteOutageMonitorTest 那一行、PaperTradingSchedulerTest 加 LedgerHoldingsSource bean、LedgerTestServer 與 LedgerWebServerTest 的 bean 註冊、刪除 PortfolioPriceUpdateSchedulerTest。另外有兩類規格沒明列，我判斷屬版本那一類而接受：(1) AfterCloseLedgerSnapshotTest、PortfolioPriceLedgerTest、LedgerEditTest 在比對寫入前後資料表時先拿掉升級後多出的空 parallel_checks；(2) LedgerTestDatabases.sample() 匯入後降回版本 3，toVersion2 也刪 parallel_checks。dev-notes 都有記錄。
- AC-21：PASS（讀程式碼）｜五個排程的 xlsx 分支都和改版前相同：`PortfolioSheetReader.read`、`readTotalAssetsUsd`、`PortfolioTickerReader` 的呼叫與錯誤處理不變，sqlite 判斷在最前面另走方法。Watchlist 把 try 內的組合邏輯抽成 remember()，同樣在 try 內，行為等價。舊的建構子保留並預設 LedgerHoldingsSource.xlsx()。
- AC-22：PASS（依 dev-notes 紀錄審查，我沒有重跑也沒有讀真實帳本）｜做法是只複製 xlsx 到 repo 外，匯入結束碼 2（只有 Holdings 的「配置差異」，這是帳本公式問題，與前階段相同），比對 0 項，xlsx 模式與 sqlite 模式的持有中集合、股數與均價、股票清單順序、總資產都相同，暫存資料已刪除；dev-notes 沒有個人數字。
- AC-23：PASS｜TRADING_GUIDE.md 有 §2.14（第 1098 行起，含三個時期、並行期流程、Q7 A、B、C、兩則訊息、切換、退場、切回兩種補法），§2.12、§2.13、§6～§9 已更新；「持股仍讀」那句在三份文件 grep 不到；§9 預設值（read-from=xlsx、required-days=10、csv-export-enabled=true）與 application.yml 一致。我沒有逐字核對每個小節，只做了關鍵字與數值核對。
- AC-24：PASS｜README.md、CALC_SETUP.md（「恢復直接寫入活頁簿」已刪、direct-write 全文 grep 不到）、application.yml 註解已更新。
- AC-25：PASS｜CLAUDE.md 的 diff 只有 4 處：第 3 行觀察清單、新增帳本條列、套件加 web、「約 160 秒，793 個」；測試指令的 cd 路徑沒動。數字與我這次的結果一致（793 個；約 160 秒是 DEV 的量測，我這次沒有精確計時）。

### 測試結果
- 全部測試：結束碼 0，793 個，失敗 0、錯誤 0、略過 1（既有的 PortfolioPriceCsvSchedulerTest，需真實活頁簿）。先清掉舊的 surefire 報告再跑，合計取自這次產生的報告。
- 沒有啟動主程式。沒有 AC 一定要啟動主程式才能驗。補充驗測未做，按指示留給 PM 問使用者。

### 其他發現
- 二進位檢查：`git diff --numstat` 沒有任何 "-" 列；用 grep -P '\x00' 掃 src、docs、*.md、reports/portfolio-now.html 沒有 NUL 字元，QuoteOutageMonitor 已用跳脫字元。
- 沒有提交不該提交的檔案：status 裡 reports/ 只有 portfolio-now.html；沒有 .db、xlsx、鎖檔、stock-symbols.txt 出現在改動或未追蹤清單；測試沒有在 repo 留下新檔。
- dev-notes 的改動檔案清單與 git status 一致，沒有漏列（docs/tasks/20261205-ledger-switch/ 是未追蹤的任務資料夾）。
- [建議] 無必修項。小提醒：CLAUDE.md 第 4 處的「約 160 秒」是 DEV 的量測值，機器負載不同會有出入，不影響驗收。

RESULT: PASS
