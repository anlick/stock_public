# 驗收：美股帳本改用 SQLite 階段 1「匯入與核對」

## 驗收方式

- SD 逐行讀了 `LedgerCalculator.java`，對照規格第 4 節與需求文件的「計算規則」，逐條相符。這是 QA 沒有逐行讀的檔案。
- SD 也讀了 `service/ledger/` 其他類別、`LedgerImportRunner`、`application-ledger-import.yml`、`ledger-import.bat`、`ledger-import.ps1`、五個帳本測試檔、`ProjectTemplatesTest`，以及文件、`pom.xml`、`.gitignore` 的相關段落。
- SD 沒有執行環境，也打不開 xlsx。下面註明「QA」「DEV」的項目，依據是他們的紀錄，SD 沒有自己重做。
- 測試結果依 QA 自己重跑的紀錄：`mvn test` 結束碼 0，共 566 個，失敗 0、錯誤 0、略過 2（需要真實活頁簿的既有測試）。

測試類別簡寫：CT = `LedgerCalculatorTest`、KT = `LedgerCheckerTest`、IT = `LedgerImporterTest`、RT = `LedgerImportRunnerTest`、PT = `ProjectTemplatesTest`。

## 驗收條件

### 計算
- AC-1：✅ `LedgerCalculator.transactions()`、`averageAfter()`、`cashFlow()` 符合規則；CT `transactionColumns` 的 13 列預期值和規格的表相同。
- AC-2：✅ `holdings()` 只算 Settings 清單裡的股票，手動價格優先；CT `holdings`。
- AC-3：✅ `dashboard()`、`LedgerData.effectiveRate()`；CT `dashboard` 含手動匯率空白與沒有交易。
- AC-4：✅ `cashFlow()` 24 個月，淨現金流是全部類型，起始月份之前不計入累計；CT `cashFlow`。
- AC-5：✅ `performance()` 期末空白時投資損益是 null、月報酬率是 0，下個月把上月期末當 0；CT `performance`。
- AC-6：✅ 1e-8 門檻；CT `fractionalShares` 四種情況都有，並先確認 double 真的有誤差。
- AC-7：✅ 依列順序處理，不用日期排序；CT `rowOrder`。
- AC-8：✅ `dailyChanges()` 扣掉（前一筆，本筆] 的 DEPOSIT、WITHDRAW，總資產空白的紀錄不當前一筆；CT `dailyChanges`。

### 匯入與儲存
- AC-9：✅ `LedgerStore`、`LedgerTable` 只有輸入欄；IT `storesTheInputsExactly`。
- AC-10：✅ 輸入格是公式時取存檔結果；IT `storesTheSavedResultOfInputFormulas`。
- AC-11：✅ 讀到最後一列，跳過空白列與預填公式的列；IT `readsToTheLastRow`。
- AC-12：✅ 一次列出全部問題，失敗時不留檔案；IT `listsEveryProblem`、`refusesBadData`、`refusesEndingAssetsWithoutMonth`、`cleansUpWhenTheFinalMoveFails`，結束碼在 RT `failuresReturnOne`、`unexpectedFailures`。
- AC-13：✅ IT `warnsWithoutStopping`、`typeCase`、`warnsAboutRowsNotImported`、`skipsMonthsWithoutStart`。
- AC-14：✅ IT `existingDatabase`（拒絕、備份後取代、失敗時舊檔不動）、RT `failuresReturnOne`。

### 核對
- AC-15：✅ KT `everythingMatches`、RT `cleanImport`、`reportFile`（摘要每一列的格數加總）。
- AC-16：✅ KT `findsWrongNumbers`、`errorsAndBlanks`、`formulaMistakes`，結束碼在 RT `differencesReturnTwo`。
- AC-17：✅ 用 Ticker、月份對應；KT `matchesRowsByKey`。
- AC-17A：✅ CT `heldWithoutPrice`、`notHeldWithoutPrice`，KT `heldStockWithoutPrice`、`unheldStockWithoutPrice`、`errorPrices`。
  - 「log 不印 AAA」沒有在「沒有現價」的情境直接測。RT `differencesReturnTwo` 用另一種無法比對的情境驗過同一段程式。SD 另外確認 `service/ledger/` 沒有任何 log，`LedgerImportRunner` 只印警告的數量、不印內容，所以判定符合。測試列入下面的「留到階段 2 開頭」。
- AC-18：✅ KT `floatingPointResidue`，均價與「檢查」欄都有。
- AC-19：✅ KT `dailyChangesAreListedSeparately`、RT `reportFile`。
- AC-20：✅ `LedgerImporter` 用 `LedgerStore.read()` 重新讀出來的資料核對；IT `checksWhatTheDatabaseReturns`。
- AC-21：✅ `LedgerChecker.uncompared()`；KT `listsUncomparedFormulas`。
- AC-22：✅ RT `reportFile`、`cleanImport`。數值儲存格在「摘要」的表格逐格驗，其他工作表是抽驗；`LedgerCheckReport.row()` 對所有數字都寫成數值。

### 執行模式、相容與安全
- AC-23：✅ yml 和規格 1.1 相同；RT `profile`、`failuresReturnOne`，`LogFileSettingsTest` 多了 `ledger-import`。
- AC-24：✅ RT `touchesNothingElse`。
- AC-25：✅ `src/main` 只有 `service/ledger/` 與 `LedgerImportRunner` 會用到帳本類別，都沒有 `@Component`（除了有條件的 runner）；`pom.xml` 只多 `sqlite-jdbc`，沒有版本；RT `mainProgramIsUnchanged`。既有類別與 `application.yml` 沒有改動，依 QA 的 `git diff`。
- AC-26：✅ RT `emptyTemplate`，結束碼 0。
- AC-26A：✅ PT `portfolioNowTemplateHasNoTransactionInputs`、`portfolioNowTemplateRangesEndOnThePreviousRow`，失敗訊息只有儲存格位址。和 HEAD 的逐項比對由 DEV、QA 各做一次，結果都是符合。
- AC-27：✅ `.gitignore` 六行；RT `databasesAreIgnoredByGit`；`git check-ignore` 依 QA。SD 確認 worktree 裡沒有 `*.db` 檔，也沒有 `data/`、`reports/` 的檔案。
- AC-28：✅ SD 讀過兩個腳本，符合規格 1.2；RT `scripts`。DEV 實際跑過三種結果，`.bat` 沒有人雙擊過。
- AC-29：✅ 測試全過（QA 重跑）；文件見下一節；`CLAUDE.md` 只有「不要提交」清單多了 `data/` 與 `*.db`（差異依 QA 的 `git diff`）。
- AC-30：✅ dev-notes 有各工作表的格數與原因類別，副本、資料庫、報表都註明已刪除。
  - 結束碼是 2。唯一的不一致類別是 Holdings「配置差異」有幾列沒有公式，歸為「帳本公式問題」，依據是 DEV 用小程式確認 Java 的結果等於同一列存檔的「配置比例 − 目標配置」。
  - 這一類**還要使用者確認**，並在 Calc 把公式往下填滿。填滿、存檔後重跑，才會是結束碼 0。

## 文件同步

- TRADING_GUIDE.md 同步：✅ §2.8（報表表格）、§2.12（新增）、§9（`stock.ledger.*` 與環境變數），預設值和 yml 一致。
- README.md：✅ 第 6 節「帳本匯入 SQLite 並核對」。
- CLAUDE.md：✅ 由主 session 修改。主 session 轉述：使用者在對話中直接同意。dev-notes 裡「沒有改」的敘述是舊的。

## 對 DEV、QA 留下事項的判斷

1. **浮點殘股時的「未實現報酬」「配置比例」**：階段 1 不擴大「已知差異」。真實帳本沒有遇到；列為不一致比較保守，也看得見。真的遇到再改規則。已寫進 spec 第 5 節。
2. **DEV 選擇中止的情況**（Ticker 或類型是數字、邏輯值、缺四個設定項目、Dashboard 缺標籤）：接受，符合 3.2「中止，不猜」。設定項目只要求存在，值可以空白，不會擋到正常的帳本。已補進 spec 3.2。
3. **DEV 另外加的處理**（買進後合計股數小於 1e-8 時均價是 0；只填備註等欄位的交易列列進警告）：接受，和既有原則一致。已補進 spec 3.1、3.2、第 4 節。
4. **QA 的 [建議]**：見下面兩節。

## commit 前要補的（只改文件，由 DEV 做，不用重跑 QA）

- `dev-notes.md`：
  - 更新過期的敘述：開頭的狀態、AC-29 那一行、「沒有完成的項目」。
  - 「改動檔案」與 AC-26A 關於範本的敘述，改成和 qa-report 相同的中性寫法，只留「符合」與 zip 項目數（規格第 8 節、AC-26A）。
- `TRADING_GUIDE.md` §2.12：
  - 「停止匯入」的清單補上第 2 點的情況。
  - 「警告」的說明補上「沒有績效起始月份」。

## 留到後面的階段

- 階段 2 開頭補測試：
  - 「沒有現價」時 log 沒有 Ticker。
  - 欄位順序對調後仍能匯入與核對。
  - 來源檔讀不到（被鎖住）時結束碼是 1。
  - Ticker 是數字、邏輯值、缺設定項目時中止；買進後合計股數小於 1e-8 時均價是 0。這幾項目前只有讀程式碼確認。
- 階段 2 啟用 WAL 時，`replace=true` 換檔要一起處理舊資料庫的 `-wal`、`-shm`。
- 階段 2 的規格要問使用者 C1，階段 3 的規格要問 C2。
- 階段 3 匯出時，不能覆寫「值和底稿存檔結果相同」的格子，否則輸入格的公式會變成固定數字。
- `master` 與公開 repo 的範本還沒有處理，這次的範圍只有 `sqlite-ledger` branch。

## 備註

- DEV 收尾時列了一次 `G:\ws_2026\stock\reports` 的檔名，沒有讀內容。這超出規格「工作位置」的範圍。DEV 主動回報，主 session 表示已告知使用者；不影響成果。
- 匯入失敗時可能留下空的 `data/` 或 `reports/` 資料夾。規格只要求不留下檔案，可以接受。

## 結論

32 條 AC 都有對應的實作與測試或檢查紀錄，QA 判 PASS，沒有需要退回的實作問題。

RESULT: ACCEPT
