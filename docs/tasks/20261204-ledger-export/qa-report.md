# QA 報告：階段 3 匯出 xlsx

## 第 1 輪（PASS）

### AC 檢查
範圍：第 1 輪，worktree `G:\ws_2026\stock\.claude\worktrees\sqlite-ledger`，branch sqlite-ledger。

- AC-1：PASS｜證據：`LedgerExportWebTest#urlMethodAndSecurity`（真的 Tomcat 隨機埠）；實作在 `LocalOnlyFilter`（白名單加 `/api/ledger/export`）和 `LedgerWebController#export`。
- AC-2：PASS｜證據：`LedgerExportWebTest#unexpected`（`ThrowingExporter` 替身）。
- AC-3：PASS｜證據：`LedgerExporterTest#fileAndResponse`。
- AC-4：PASS｜證據：`LedgerExporterTest#layout`。
- AC-5：PASS｜證據：`LedgerExporterTest#inputs`。
- AC-6：PASS｜證據：`LedgerExporterTest#results`。
- AC-7：PASS｜證據：`LedgerExporterTest#checked`。
- AC-8：PASS｜證據：`LedgerExporterTest#roundTrip`。
- AC-9：PASS｜證據：`LedgerExporterTest#templateItself`，比對 11,971 格，不同 0。
- AC-10a～h：PASS｜證據：`LedgerExporterTest` 的 `addedTransaction`、`feeRate`、`addedStock`、`deletedStock`、`addedAssets`、`deletedTransactionOnE1`、`settingsByLabel`、`settingWithoutPlace`、`monthBeforeStart`。
- AC-11：PASS｜證據：`LedgerExporterTest#prices`。
- AC-12：PASS｜證據：`LedgerExporterTest#selfCheckMismatch`、`unusableBase`。
- AC-13、AC-13A、AC-13B、AC-13C：PASS｜證據：`LedgerExporterExtendTest` 21 個測試。
  - 501 筆、3,000 筆效能（約 2.7 秒）、`extendAgain`。
  - 51 檔、來源列對調、Holdings 對不上 409。
  - 往下搬：`stocksMoveNotes`、`stocksMoveText`、`stocksMoveFormula`、`stocksMoveReferenced`、`stocksMoveValidation`、`holdingsMove`。
  - 其他：`dailyAssets`、`months`、`monthsMove`、`livePrices`、`dailyTotalRow`、`transactionGap`、`transactionGapBelow`、`notExtended`、`pivotTable`。
- AC-13D：PASS｜證據：`LedgerCalculatorTest#monthCount`、`LedgerApiTest#monthsFollowData`、`LedgerCheckerTest#missingMonths`。
- AC-14：PASS｜證據：`LedgerExportWebTest#unavailableFiles`、`lockedBase`（Windows）、`databaseVersions`。
- AC-15：PASS｜證據：`LedgerExporterTest#unchanged`；`LedgerExportFixture#fails` 檢查每個失敗情況都沒有多出檔案、資料庫與底稿不變。
- AC-16：PASS｜證據：
  - `LedgerExporterTest` 和 `LedgerExporterExtendTest` 的 `@AfterEach noSecretsInLog`。
  - `LedgerExporter.java:165` 成功只記一行 INFO，內容是路徑與筆數。
  - 第 174 行的 409 記一行 WARN，內容是類別與位址。
- AC-17：PASS｜證據：`LedgerFormulaEngineTest` 18 個，含範本自我核對 7,148 格。
- AC-17A：PASS｜證據：`LedgerRegionRulesTest` 7 個。
- AC-18：PASS｜證據：`PortfolioWebPageTest#onlyPostsToTheEditApi`（7 個測試全過）。既有測試被刪掉的斷言，只有 `method:` 規則和建構子呼叫方式，符合 AC-21 允許的範圍。
- AC-19：PASS（QA 讀 `reports/portfolio-now.html` 第 11 節）：
  - 按鈕預設 `hidden`，只在 `startServed()` 才顯示；`file:` 模式不顯示，選檔說明有加匯出檔那一句。
  - `exportXlsx()` 進入時停用按鈕並顯示「匯出中…」，`finally` 還原。
  - 請求固定是 `fetch('/api/ledger/export', {method:'POST', headers:{'Content-Type':'application/json'}, body:'{}'})`。
  - 200 時顯示檔名、完整路徑、底稿、`extended` 每區域一行、warnings、differences（總數加最多 20 格，API 已截到 20）和單向說明。
  - 錯誤時顯示 `error`；連不上顯示「連不上主程式，沒有匯出」。
  - 通知只由 `showNotice` 寫入，30 秒自動更新（`pull`）不碰 `#notice`，也不碰記帳表單，只有關閉鈕、下一次匯出或記帳會換掉它。
  - 小備註：differences 為 0 時不顯示「0 格」那一行。規格寫「總數」，影響很小，列為建議。
- AC-20：PASS（審查 dev-notes，未重跑）：
  - 做法符合規矩：只複製 `portfolio-now.xlsx` 到 repo 外，用暫時 JUnit 呼叫 `LedgerImporter`，不啟動主程式。
  - 結果：自我核對 7,149 格不一致 0、不支援 0；逐格比對 12,719 格不同 0；結構數量與副本相同；differences 13 格，都是已知的「配置差異」沒有公式。
  - 第 5 步成功沒有 409，「沒有延伸」提醒 0 處；Settings 搬移 5 列、往下移 3 列；多出的 26 格 differences 都有原因說明。
  - dev-notes 只寫格數與類別，沒有個人資料；副本、資料庫、匯出檔、暫時測試都已刪除。
- AC-21：PASS｜證據：全部測試結束碼 0；`ProjectTemplatesTest` 7 個通過；`git status` 沒有範本被修改。
- AC-22：PASS｜證據：
  - `TRADING_GUIDE.md`：§2.8 加匯出檔一列；§2.12 加月份列不夠；§2.13 有月份數與「匯出 xlsx」整段（通知怎麼讀、會長大的區域、往下搬、409／503 表、單向、個人資料）；§9 加 `stock.ledger.export.base-file` 與 `LEDGER_EXPORT_BASE_FILE`。
  - `README.md` 第 4、5 節已更新。
  - 預設值與 `application.yml`（`${LEDGER_EXPORT_BASE_FILE:${stock.portfolio-now.file-path}}`）一致。

### 測試結果
- 清掉舊的 surefire 報告後完整跑 `mvn -q -B test`，結束碼 0。
- 總計 724 個，失敗 0、錯誤 0、略過 2（`PortfolioPriceCsvSchedulerTest`、`PortfolioPriceUpdateSchedulerTest`，原本就略過）。
- 新增類別都通過：`LedgerExporterTest` 20、`LedgerExporterExtendTest` 21、`LedgerFormulaEngineTest` 18、`LedgerRegionRulesTest` 7、`LedgerExportWebTest` 5。

### 其他發現
- dev-notes 的改動檔案清單和 `git status` 一致，沒有漏列。範本、`reports/` 的個人檔、資料庫都沒有被改或加入。
- `reports/portfolio-now.html` 有被修改，是例外可提交的那個檔。
- 新類別沒有直接取系統時間（沒有 `now()`、`currentTimeMillis`），時間走注入的 `Clock`。
- 沒有啟動主程式，也沒有讀使用者的真實帳本。補充驗測（啟動主程式）未做，不是 AC，依規格要先由主 session 問使用者。
- [必修] 無。
- [建議] differences 為 0 時，網頁通知也顯示「和網頁的數字不同的格子：0 格」，和規格「總數」更一致。
- [建議] 離線測試無法驗證 Calc 開啟匯出檔後條件格式、資料驗證、圖表是否正常，要靠規格「合併後請使用者確認」第 2、5 項。

RESULT: PASS
