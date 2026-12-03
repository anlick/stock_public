# 開發紀錄：美股帳本改用 SQLite 階段 1「匯入與核對」

> 狀態：實作完成，QA 判 PASS，SD 驗收 ACCEPT。`CLAUDE.md`（Q14）由主 session 修改，見「沒有完成的項目」。

## 需求 0：範本核對結果

對象是公開範本 `portfolio-now-template.xlsx`，直接讀 xlsx 的 XML（公式與存檔結果），沒有重算。

### 表頭與輸入欄

| 工作表 | 表頭列 | 輸入欄 | 公式欄 |
|---|---|---|---|
| Transactions | 5（公式到 505） | 日期、帳戶、類型、Ticker、Exchange、股數、成交價 (USD)、其他金額/股息 (USD)、稅額 (USD)、成交匯率 TWD/USD、備註、Order ID | 手續費 (USD)（依規格當輸入，取存檔結果）、股數變動、交易前股數、交易前均價、交易後均價、已實現損益 (USD)、現金流 (USD)、交易後股數、檢查 |
| Holdings | 5（6～55） | 無 | Ticker、Exchange、名稱/分類、持有股數、平均成本 (USD)、現價 (USD)、成本基礎 (USD)、市值 (USD)、未實現損益、實質未實現損益、未實現報酬、已實現損益、股息淨額、總損益、配置比例、目標配置、配置差異、策略、台幣市值、備註 |
| Cash Flow | 5（6～29） | 無 | 月份、入金、出金、買入支出、賣出收入、股息淨額、費用與稅、淨現金流、累計淨投入 |
| Performance | 5（6～29） | 期末總資產 (USD) | 月份、當月入金、當月出金、淨投入、投資損益、月報酬率、累計淨投入 |
| Daily Assets | 5 | 日期、收盤總資產 (USD)、收盤總資產 (TWD)、備註 | 較前一日增減 (USD)、較前一日增減 (%) |
| Settings 股票清單 | 13（表格 A13:J63） | Ticker、Exchange、名稱/分類、策略、目標配置、手動價格、備註 | Google Ticker、即時價格、有效價格 |

- Settings 一般設定：表頭在第 5 列（設定項目、值），第 6～11 列是基準幣別、換算幣別、USD/TWD 目前匯率（`B8`，範本是空白的輸入格）、USD/TWD 手動匯率（`B9`）、績效起始月份（`B10`）、手續費率（單邊）（`B11`）。有效匯率在 `F5` ＝ `IF(B9<>"",B9,B8)`。
- Dashboard 標籤：持倉市值 (USD)、現金餘額 (USD)、總資產 (USD)、累計淨投入、總損益（第 4 列）；未實現損益、已實現損益、股息淨額、總報酬率、總資產 (TWD)（第 8 列）。值在正下方。
- 結果是空字串的公式，Calc 存成空的 `<v>`；範本沒有「公式沒有存檔結果」的格子，兩者分得出來。

### 和規格相同

- 第 3 項：淨現金流 24 列都沒有類型條件，是全部類型加總。
- 第 4 項：投資損益、月報酬率 24 列寫法一致（第一個月另外寫），期末空白時存檔結果是空白與 0。
- 第 5 項：用到市值的 Holdings 欄位與 Dashboard 項目，和 5.0「受影響的格子」相同。Dashboard 的「主要持倉」與圖表資料區也引用市值，但不在比對範圍。
- 第 6 項：Transactions 第一列與其他列、Holdings、Dashboard、Cash Flow、Performance 的規則，除了下面列出的，都和需求文件相同。
- 用臨時的 Python 小程式（不是之後的 Java 實作）算過：共同範例 13 筆交易、AAA 持股、Dashboard、三個月的資金流、2026-02 的績效、AC-6 四種情況、AC-7 對調後的情況，都和規格的預期值一致。其他 AC 的數字沒有另外算。

### 和規格不同或規格沒寫到

1. Transactions 的輸入欄與公式範圍：見 Q15、Q16，範本依第 8 節處理。
2. `Daily Assets` 只有備註的列：見 Q17，規則在 3.1。
3. 「配置差異」沒有公式的列、沒有表頭的公式格、`Daily Assets` 各列公式不一致：範本這次不改，見規格「範圍外」；核對時依第 5 節處理。

## 改動檔案

新增：
- `src/main/java/idv/anlick/stock/service/ledger/`（純 Java 類別，沒有 `@Component`）
  - `LedgerTable`：資料表、欄位與活頁簿表頭的對照。
  - `LedgerData`：給計算用的資料模型。
  - `LedgerCalculator`：第 4 節的純計算。
  - `SavedCell`、`LedgerWorkbook`、`LedgerWorkbookReader`：讀輸入資料與存檔結果，一次列出全部問題。
  - `LedgerStore`：SQLite 建表、寫入、讀回。
  - `LedgerChecker`、`LedgerCheckResult`、`LedgerCheckReport`：核對、結果、報表。
  - `LedgerImporter`、`LedgerImportException`：流程（暫存資料庫 → 核對 → 報表 → 換檔名）。
- `src/main/java/idv/anlick/stock/task/LedgerImportRunner.java`：一次性模式、結束碼、log。
- `src/main/resources/application-ledger-import.yml`、`ledger-import.bat`、`ledger-import.ps1`
- 測試：`service/ledger/LedgerFixtures`（共同範例帳本）、`LedgerCalculatorTest`、`LedgerCheckerTest`、`LedgerImporterTest`、`task/LedgerImportRunnerTest`

修改：
- `pom.xml`：加 `org.xerial:sqlite-jdbc`，沒有寫版本（Spring Boot 管理的是 3.49.1.0）。
- `.gitignore`：需求 6 的六行。
- `portfolio-now-template.xlsx`：依規格第 8 節修正。
- `LogFileSettingsTest`（多一個 profile）、`ProjectTemplatesTest`（多兩個測試，既有的沒動）。
- `TRADING_GUIDE.md` §2.8、§2.12（新增）、§9；`README.md` 第 6 節。
- `CLAUDE.md`：「不要提交」清單加上 `data/` 與 `*.db`，由主 session 修改，不是 DEV 改的。

沒有改：`src/main/java` 既有的類別、`application.yml`、`portfolio-now.html`、`PortfolioWebPageTest`。

## AC 對照

- AC-1：`LedgerCalculator` ｜ 測試：`LedgerCalculatorTest#transactionColumns`
- AC-2：同上 ｜ 測試：`LedgerCalculatorTest#holdings`
- AC-3：同上 ｜ 測試：`LedgerCalculatorTest#dashboard`
- AC-4：同上 ｜ 測試：`LedgerCalculatorTest#cashFlow`
- AC-5：同上 ｜ 測試：`LedgerCalculatorTest#performance`
- AC-6：同上 ｜ 測試：`LedgerCalculatorTest#fractionalShares`
- AC-7：同上 ｜ 測試：`LedgerCalculatorTest#rowOrder`
- AC-8：同上 ｜ 測試：`LedgerCalculatorTest#dailyChanges`
- AC-9：`LedgerStore`、`LedgerWorkbookReader` ｜ 測試：`LedgerImporterTest#storesTheInputsExactly`
- AC-10：`LedgerWorkbookReader` ｜ 測試：`LedgerImporterTest#storesTheSavedResultOfInputFormulas`
- AC-11：`LedgerWorkbookReader` ｜ 測試：`LedgerImporterTest#readsToTheLastRow`
- AC-12：`LedgerWorkbookReader`、`LedgerImporter` ｜ 測試：`LedgerImporterTest#listsEveryProblem`、`#refusesBadData`、`#refusesEndingAssetsWithoutMonth`、`#cleansUpWhenTheFinalMoveFails`；結束碼在 `LedgerImportRunnerTest#failuresReturnOne`、`#unexpectedFailures`
- AC-13：`LedgerWorkbookReader`、`LedgerChecker` ｜ 測試：`LedgerImporterTest#warnsWithoutStopping`、`#typeCase`、`#warnsAboutRowsNotImported`、`#skipsMonthsWithoutStart`
- AC-14：`LedgerImporter` ｜ 測試：`LedgerImporterTest#existingDatabase`、`LedgerImportRunnerTest#failuresReturnOne`
- AC-15：`LedgerChecker` ｜ 測試：`LedgerCheckerTest#everythingMatches`、`LedgerImportRunnerTest#cleanImport`、`#reportFile`
- AC-16：`LedgerChecker` ｜ 測試：`LedgerCheckerTest#findsWrongNumbers`、`#errorsAndBlanks`、`#formulaMistakes`、`LedgerImportRunnerTest#differencesReturnTwo`
- AC-17：`LedgerChecker` ｜ 測試：`LedgerCheckerTest#matchesRowsByKey`
- AC-17A：`LedgerCalculator`、`LedgerChecker` ｜ 測試：`LedgerCalculatorTest#heldWithoutPrice`、`#notHeldWithoutPrice`、`LedgerCheckerTest#heldStockWithoutPrice`、`#unheldStockWithoutPrice`、`#errorPrices`
- AC-18：`LedgerChecker` ｜ 測試：`LedgerCheckerTest#floatingPointResidue`
- AC-19：`LedgerChecker` ｜ 測試：`LedgerCheckerTest#dailyChangesAreListedSeparately`、`LedgerImportRunnerTest#reportFile`
- AC-20：`LedgerImporter` ｜ 測試：`LedgerImporterTest#checksWhatTheDatabaseReturns`
- AC-21：`LedgerChecker` ｜ 測試：`LedgerCheckerTest#listsUncomparedFormulas`
- AC-22：`LedgerCheckReport`、`LedgerImportRunner` ｜ 測試：`LedgerImportRunnerTest#reportFile`、`#cleanImport`
- AC-23：`application-ledger-import.yml` ｜ 測試：`LedgerImportRunnerTest#profile`、`#failuresReturnOne`、`LogFileSettingsTest#oneOffProfiles`
- AC-24：`LedgerImporter` ｜ 測試：`LedgerImportRunnerTest#touchesNothingElse`
- AC-25：`LedgerImportRunner`、`pom.xml` ｜ 測試：`LedgerImportRunnerTest#mainProgramIsUnchanged`；`git diff` 已確認既有類別與 `application.yml` 沒有改動
- AC-26：測試：`LedgerImportRunnerTest#emptyTemplate`；另外用 `ledger-import.ps1` 實際跑過範本，結束碼 0
- AC-26A：測試：`ProjectTemplatesTest#portfolioNowTemplateHasNoTransactionInputs`、`#portfolioNowTemplateRangesEndOnThePreviousRow`。和 HEAD 的範本逐項比對：**符合**，zip 項目 39 個
- AC-27：測試：`LedgerImportRunnerTest#databasesAreIgnoredByGit`；`git check-ignore` 四個路徑都被排除
- AC-28：測試：`LedgerImportRunnerTest#scripts`；實際跑過綠字、黃字、紅字（資料庫已存在）三種結果，暫存資料夾都有刪除。`.bat` 沒有雙擊測試
- AC-29：文件已更新，`mvn test` 通過。`CLAUDE.md` 那一項由主 session 修改，見「沒有完成的項目」
- AC-30：見下面「真實帳本核對」

## 設計取捨

- **欄位定義集中在 `LedgerTable`**：讀活頁簿、建表、寫入、讀回、輸入資料比對都用同一份，不會漏欄。
- **備註、Order ID 等欄位在 SQLite 不設型別**：設成 NUMERIC 會把 `00123` 變成 123。
- **負零**：SQLite 不保存 `-0`，輸入資料用 `==` 比較，所以 0 和 -0 視為相同。
- **買進後合計股數小於 1e-8 時，均價是 0**：規格只列了三個地方，這裡是同一個原則，避免超賣後補回時除以極小的數字。
- **規格沒寫到、照「中止，不猜」處理**：Ticker 或類型是數字、輸入格是邏輯值（TRUE / FALSE）、缺少手續費率等四個設定項目、Dashboard 缺標籤，都會中止。
- **多一種警告**：Transactions 只填了備註、帳戶等欄位的列，不是交易，但也列進警告，避免手動輸入的內容悄悄消失。
- **即時價格列在「未比對欄位」**：它有公式、沒有直接比對，只拿來算現價。
- **log 不印未預期例外的訊息**，只印類別與呼叫位置，因為訊息可能帶有儲存格內容。
- **暫存資料庫檔名是 `ledger-importing-<隨機>.db`**，符合 `.gitignore` 的 `*.db`。
- **給階段 2**：開始用 WAL 之後，`replace=true` 換檔時要一起處理舊資料庫的 `-wal`、`-shm`。
- **給 SD 參考（沒有擴大規則）**：5 的「已知差異」只涵蓋均價欄與「檢查」。真的有浮點殘股時，活頁簿的「未實現報酬」「配置比例」也可能不是 0，照規格會列為不一致。真實帳本這次沒有遇到。

## 測試結果

- `mvn test` 結束碼 0：共 566 個，通過 564，失敗 0，略過 2。
- 略過的 2 個是既有測試（`PortfolioPriceCsvSchedulerTest`、`PortfolioPriceUpdateSchedulerTest` 各 1 個），要有真實活頁簿才會跑，worktree 裡沒有。
- 這次新增 48 個：`LedgerCalculatorTest` 11、`LedgerCheckerTest` 11、`LedgerImporterTest` 13、`LedgerImportRunnerTest` 11、`ProjectTemplatesTest` 2；`LogFileSettingsTest` 另外多 1 個參數化案例。
- 故意改壞程式確認測試會失敗（改完都已還原）：拿掉 1e-8、把門檻放寬到 1e-2、核對改用記憶體裡的資料。

## 真實帳本核對（AC-30）

用 `ledger-import.ps1` 對副本跑一次，程式的結束碼是 2。

| 工作表 | 比對格數 | 不一致 | 已知差異 | 無法比對 |
|---|---|---|---|---|
| Transactions | 4,074 | 0 | 0 | 0 |
| Holdings | 364 | 12 | 0 | 0 |
| Dashboard | 11 | 0 | 0 | 0 |
| Cash Flow | 192 | 0 | 0 | 0 |
| Performance | 72 | 0 | 0 | 0 |
| Settings | 194 | 0 | 0 | 0 |
| Daily Assets | 216 | 0 | 0 | 0 |
| 合計 | 5,123 | 12 | 0 | 0 |

- **12 格不一致，原因類別：帳本公式問題。** 全部是 Holdings 的「配置差異」，那幾格沒有公式。用暫存的小程式確認：12 格都沒有公式也沒有值，而且 Java 的結果都等於同一列存檔的「配置比例 − 目標配置」。要由使用者確認，並把公式往下填滿。
- **每日增減（不算不一致）**：54 筆裡有 10 筆和存檔結果不同。用暫存的小程式從 Transactions 另外算一次，53 筆增減全部和 Java 相同。這 10 筆的公式都是「− 備註」，差異來自備註和 Transactions 的出入金對不上：5 筆是這段期間有出入金但備註空白，3 筆是備註有數字但這段期間沒有出入金，2 筆是兩邊的數字不同。
- 原始帳本的內容、大小與修改時間都沒有變。
- 副本、這次的資料庫、核對報表與分析用的小程式都**已刪除**。

## 沒有完成的項目

- DEV 這邊沒有。
- `CLAUDE.md` 的「不要提交」清單加上 `data/` 與 `*.db`（Q14、AC-29 的一部分）：DEV 的執行規則不允許依 agent 轉述的同意修改 `CLAUDE.md`，所以 DEV 沒有改。主 session 說明使用者在對話中直接同意後，由主 session 修改，只改了那一行。
- AC-30 的 12 格「配置差異」要由使用者確認，並在 Calc 把公式往下填滿；填滿、存檔後重跑，結束碼才會是 0。

## 修正紀錄

- 2026-12-03 需求 0 的疑問定案（Q15～Q18）後完成實作。
- 2026-12-04 SD 驗收後只改文件（程式、測試、範本都沒動）：本檔關於範本的敘述改成中性寫法（只寫規則、「符合」與 zip 項目數）；更新開頭狀態、AC-29、「沒有完成的項目」；`TRADING_GUIDE.md` §2.12 的「停止匯入」補上規格 3.2 的四種情況，「警告」補上「沒有績效起始月份」。
