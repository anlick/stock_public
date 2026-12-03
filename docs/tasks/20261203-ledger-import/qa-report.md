## 第 1 輪（PASS）

## AC 檢查

說明：測試名稱取自 dev-notes 的對照表。我確認這些測試類別在 surefire 報告裡有跑到，並抽讀了 ProjectTemplatesTest 的新增內容。其他 AC 沒有逐一讀測試的 assert。

- AC-1～AC-8（計算）：PASS｜LedgerCalculatorTest 11 個全過（transactionColumns、holdings、dashboard、cashFlow、performance、fractionalShares、rowOrder、dailyChanges、heldWithoutPrice、notHeldWithoutPrice）
- AC-9～AC-14（匯入與儲存）：PASS｜LedgerImporterTest 13 個全過；LedgerImportRunnerTest 的 failuresReturnOne、unexpectedFailures 也過
- AC-15～AC-21（核對，含 17A）：PASS｜LedgerCheckerTest 11 個全過
- AC-22：PASS｜LedgerImportRunnerTest#reportFile、#cleanImport
- AC-23：PASS｜LedgerImportRunnerTest#profile；LogFileSettingsTest 參數清單多 `ledger-import`（git diff 確認只改這一行），6 個全過。application-ledger-import.yml 與規格 1.1 逐項相同，`import-file` 沒有預設值，`db-file` 與 `report.dir` 是 `./` 相對路徑。
- AC-24：PASS｜LedgerImportRunnerTest#touchesNothingElse
- AC-25：PASS｜
  - `git status` 顯示 `src/main` 底下只有新增項目：`service/ledger/`、`LedgerImportRunner.java`、`application-ledger-import.yml`。
  - `git diff --stat -- src/main` 只有 pom.xml 的 +6 行，沒有既有類別或 application.yml 的改動。
  - pom.xml 只多一個 `org.xerial:sqlite-jdbc`，沒有寫版本，也沒有 starter-jdbc 或 JPA。
  - 測試是 LedgerImportRunnerTest#mainProgramIsUnchanged，過。
- AC-26：PASS｜LedgerImportRunnerTest#emptyTemplate
- AC-26A：PASS｜
  - 兩個新測試 ProjectTemplatesTest#portfolioNowTemplateHasNoTransactionInputs、#portfolioNowTemplateRangesEndOnThePreviousRow 通過。失敗訊息只寫儲存格位址。
  - 我檢查 ProjectTemplatesTest 的 git diff，只有新增，既有測試沒動。
  - 我在 repo 外的暫存資料夾，把 `git show HEAD:portfolio-now-template.xlsx` 與目前的範本解壓後比對：
    - zip 項目 39 個，順序相同。
    - 只有 Transactions 的 sheet XML 不同，沒有 calcChain.xml，其他項目完全相同。
    - 只有規格第 8 節允許的儲存格不同，樣式編號都沒變。（本行由主 session 改為中性寫法，QA 的判定不變）
    - 非儲存格部分的 XML 相同。
  - 暫存資料夾已刪除，repo 裡沒有產生檔案。
- AC-27：PASS｜
  - `.gitignore` 含六行，`LedgerImportRunnerTest#databasesAreIgnoredByGit` 過。
  - `git check-ignore` 確認 `data/portfolio-ledger.db`、`data/portfolio-ledger.db-wal`、`data/portfolio-ledger.db.bak-20261203-091530`、`reports/ledger-check-20261203-091530.xlsx` 四個路徑都被排除。
  - `git status` 沒有資料庫檔；xlsx 只有 `portfolio-now-template.xlsx` 被修改。
- AC-28：PASS｜我讀了 `ledger-import.bat`、`ledger-import.ps1`：
  - 來源檔依序找 LEDGER_SOURCE_FILE、PORTFOLIO_NOW_FILE、腳本資料夾的 portfolio-now.xlsx，找不到時紅字加 exit 1。
  - 複製到 `GetTempPath()` 底下新建的資料夾，路徑放進 LEDGER_IMPORT_FILE。
  - 在 `finally` 刪除暫存資料夾。
  - 不讀 `.env.local`。
  - 不用 `-D` 傳路徑，只用 `-Dspring-boot.run.profiles`。
  - 用「是否有新的 ledger-check-*.xlsx」分辨結果，綠、黃、紅三種訊息文字與規格相同。
  - `.bat` 最後是 `pause`。
  - 測試是 LedgerImportRunnerTest#scripts，過。
- AC-29：PASS｜
  - `mvn test` 結束碼 0。
  - 文件：TRADING_GUIDE §2.8、§2.12、§9 與 README 第 6 節都有更新，§9 預設值與 yml 一致。
  - `git diff CLAUDE.md` 只有「不要提交」那行多了 `data/`、`*.db`（這項由主 session 改）。
- AC-30：PASS｜dev-notes 有紀錄：
  - 各工作表的比對格數、不一致與無法比對的格數都有。
  - 12 格不一致，原因歸為「帳本公式問題」（Holdings 配置差異沒有公式），並有用暫存小程式確認的說明。
  - 每日增減 10 筆差異有原因分類。
  - 註明副本、資料庫、報表、小程式都已刪除。
  - 內文沒看到 Ticker、金額、股數、日期。

## 測試結果

- 我自己重跑，確認 branch 是 sqlite-ledger，先清掉 `target/surefire-reports` 再跑。
- `mvn -q -B test` 結束碼 0。surefire 報告加總 566 個，失敗 0、錯誤 0、略過 2，與 DEV 回報一致。略過的 2 個是需要真實活頁簿的既有測試。
- 新測試確實有跑到：
  - LedgerCalculatorTest 11
  - LedgerCheckerTest 11
  - LedgerImporterTest 13
  - LedgerImportRunnerTest 11
  - ProjectTemplatesTest 7（新增 2）
  - LogFileSettingsTest 6
- 沒有啟動主程式，沒有讀真實帳本或 reports。

## 其他發現

- 沒有 [必修] 項目。
- [建議] dev-notes.md 開頭的狀態和「沒有完成的項目」還寫著 CLAUDE.md 沒改。現在主 session 已經改了，AC-29 也核對過，可以順手更新這兩處。
- [建議] dev-notes 提到的規格缺口（已知差異只涵蓋均價欄與「檢查」，浮點殘股造成「未實現報酬」「配置比例」不為 0 時會列為不一致）請 SD 決定要不要納入規則。真實帳本沒有遇到。
- [建議] 階段 2 要用 WAL 時，`replace=true` 換檔要一起處理舊資料庫的 `-wal`、`-shm`。DEV 已在 dev-notes 記下。
- 未驗證項目：`.bat` 沒有實際雙擊過，我也沒有執行 ps1。我只檢查了 ps1 的內容和 `scripts` 測試，DEV 說他實際跑過三種結果。

RESULT: PASS

## 第 1 輪補充（PASS）

主 session 要求 QA 補做「逐條讀測試的 assert 與實作」，以下是 QA 的回覆。

### 補做第 1 輪：逐條讀測試的 assert 與實作

這次我讀了五個測試檔的完整原始碼，以及 `LedgerImporter`、`LedgerImportRunner` 全文，並用 grep 檢查 `LedgerWorkbookReader`、`LedgerCheckReport`。目錄是 `G:\ws_2026\stock\.claude\worktrees\sqlite-ledger\src\...`，以下簡寫：

- CT = `test/.../service/ledger/LedgerCalculatorTest.java`
- KT = `LedgerCheckerTest.java`
- IT = `LedgerImporterTest.java`
- RT = `test/.../task/LedgerImportRunnerTest.java`

計算類 AC 的實作都在 `LedgerCalculator.java`（我沒有逐行讀）。我用測試的 assert 對照 spec 的數字，沒有再重跑全部測試。

### AC 檢查（逐條，含測試行號）

- AC-1：PASS｜CT:84-115 `transactionColumns`。13 列 × 7 欄的預期值與 spec 表逐格相同（含第 6 列 `—` 的 null、第 12～15 列 null），每列 `assertNull(check)`。股數變動 +100、−60、0 都在表內。
- AC-2：PASS｜CT:127-136。AAA 14 個數字與 BBB 14 個數字都和 spec 相同，並驗只有 AAA、BBB 兩檔（沒有 CCC）。BBB 現價 21（手動優先）、未實現報酬 0 都有驗到。
- AC-3：PASS｜CT:150-161。
  - Dashboard 11 項（含 8707.849、316091.168）。
  - 手動匯率空白 → 31。
  - 沒有交易 → 全 0，且沒有 NaN（assertEquals 0.0）。
- AC-4：PASS｜CT:172-191。
  - 24 個月、前三月的 8 欄數字與 spec 表相同。
  - 4 月以後各欄 0、累計 9500。
  - 起始月份改 2026-02 → 累計 −500。
- AC-5：PASS｜CT:199-213。
  - 0.02、0.010309278、第三月 null 與 0。
  - 2026-02 期末空白、2026-03 為 9900 的情況，也驗了投資損益 9900、月報酬率 0、淨投入 0。
- AC-6：PASS｜CT:224-251。四種情況都有驗，並先 assert 確認 double 誤差真的存在（0.1×3−0.3>0、0.1×8−0.8<0）。實作的 1e-8 門檻另有 textMatching 等間接驗證。
- AC-7：PASS｜CT:253-263。損益 20，對調後為「⚠ 超賣」且損益 120。
- AC-8：PASS｜CT:269-288。空白、+50、+50；兩筆 → +100；加一筆空白總資產 → 空白，且 2026-02-17 仍是 +50。備註是數字 −500 或文字「加碼」都不影響結果。
- AC-9：PASS｜IT:107-165。
  - 各表筆數 13/2/6/3/2，且 `user_version` = 1。
  - 順序、`==` 完全相等（0.1+0.2）、空白讀回 null。
  - 備註 −500 讀回數字、「加碼」讀回文字、Order ID `00123` 讀回文字。
  - 用 `typeof` 驗存的型別；`pragma_table_info` 驗 transactions 沒有計算欄。
  - 其他資料表沒有逐一驗「無計算欄」，影響不大。
- AC-10：PASS｜IT:167-191。H12 存 500、手續費存 0.78；費率改 0.002 後手續費仍是 0.78、已實現損益仍是 138.56、AAA 實質未實現損益 206.70。
- AC-11：PASS｜IT:193-214。600 筆、第 10 列空白、之後預填公式的空白列不算，並逐筆驗順序（金額 i+1）。
- AC-12：PASS｜
  - IT:218-232：三格（C8 缺類型、F9 文字、H10 無存檔結果）一次列出，H10 含「請用 Calc 開啟並存檔」，訊息不含「abc」，沒有任何殘留檔（`failure()` 驗只剩來源檔）。
  - IT:234-257：缺工作表、缺表頭、日期文字、日期帶時間、#REF!、Settings 重複 Ticker、每日日期重複、只填其他金額、有總資產沒日期，各測一次，全部都有。
  - IT:259-277：績效起始月份空白但有期末總資產，以及月份序號 0（1899）的情況，都中止並提示「請在 Settings 填績效起始月份」。
  - IT:279-301：換檔失敗後，報表曾存在、結束後資料庫、暫存檔與報表都沒有；`replace=true` 時舊檔留在原位且位元組相同。
  - RT:110-143：結束碼 1。
- AC-13：PASS｜IT:305-373。
  - SPLIT 現金流 0 並列警告；CCC 警告（「CCC（2 筆交易）」）；多一張「隨手記」工作表也列警告。
  - `buy` 無警告；`BUY ` 股數變動 0、現金流 0 並列警告。
  - 只有備註的每日總資產、沒有 Ticker 的股票列、只有備註的交易列，都列警告且筆數不變。
  - 起始月份與期末總資產都空白 → 匯入成功，Cash Flow／Performance 比對格數 0。
- AC-14：PASS｜IT:377-402；RT:128-132。
  - `replace=false` → 訊息含「資料庫已存在」與路徑，位元組不變。
  - `replace=true` → 舊檔變 `.bak-20261203-091530`，內容相同，新檔是新資料。
  - 匯入有問題時舊檔不變、沒有 `.bak-`，也沒有暫存檔。
- AC-15：PASS｜KT:95-109；RT:79-93。
  - 全部一致；Transactions 計算結果 13×8=104；其他表格數也都有驗。
  - `assertSummary` 驗每一列「比對格數 = 一致 + 不一致 + 已知差異 + 無法比對」，且合計列正確。
- AC-16：PASS｜KT:111-152；RT:95-108。
  - 138.57 vs 138.56 → 剛好 1 列不一致，且儲存格位址、存檔值、計算值、差額都有驗。
  - 5e-7 → 一致，2e-6 → 不一致。
  - `#VALUE!` → 不一致；無存檔結果 → 無法比對。
  - Java 空白 vs 存檔 0（O12）與 Java 0 vs 存檔空白（G8，2026-03）都有驗。
  - O8 改 0 → 計算值 100；Q6 空白 → 計算值 0.4 且備註「這格沒有公式」。
  - 結束碼 2：`isClean()` 為 false 對應的結束碼在 RT:95-108 驗過，資料庫與報表保留。
- AC-17：PASS｜KT:156-169。
  - Holdings 順序相反 → 全一致。
  - Holdings 少 BBB → 剛好 1 格，key 是 BBB。
  - Cash Flow 少 2027-12 → 剛好 1 格，key 是 2027-12。
- AC-17A：PASS｜KT:184-224；CT:290-310。
  - 持有中的 AAA 沒有現價 → 無法比對 10+6=16、原因都是「沒有現價」，警告含「AAA（持有中）」與「在 Settings 填手動價格」。
  - 未持有的 BBB → 16 格；存檔結果與 Java 相同時全部一致，警告仍在。
  - `#N/A` → 17 格（Holdings 11）；都有現價時 `#VALUE!` 是不一致。
  - log 不印 AAA：RT:95-108 有驗，但是在 Holdings!H6 無存檔結果的情境下，不是「沒有現價」的情境。實作上 `LedgerImportRunner` 本來就不印任何 Ticker 或警告內容，所以不影響結論。
- AC-18：PASS｜KT:228-276。5.6e-17 股且均價 10 → 已知差異（Q9），不一致 0；存檔股數 0 且均價 10 → 不一致；「檢查」欄的已知差異也有驗。
- AC-19：PASS｜KT:280-296；RT:185-189。存檔 −950 與 Java +50 列在每日增減，不計入不一致（`isClean`，且 tally 沒有每日增減的計算結果）。
- AC-20：PASS｜IT:406-428。`imported()` 鉤子在匯入後改 `shares=101`，核對報告輸入資料 F7 不一致，且「交易後股數」也不一致。
- AC-21：PASS｜KT:298-315。Holdings「測試欄」、W21 儲存格位址、Settings 的 Google Ticker、Settings 的有效價格都列出。
- AC-22：PASS｜RT:157-194、RT:79-93。
  - 檔名 `ledger-check-20261203-091530`，用 `Clock.fixed` 和台北時區（`LedgerCheckReport.java:40,74`）；同秒再跑 → `-2`，第一個檔位元組不變。
  - 四個工作表名稱正確；不一致與每日增減的儲存格是 NUMERIC；摘要全是數字。
  - log 最後一行是 `Ledger check report ready: <絕對路徑>`；整段 log 不含 138.56、8707.849、10.677，也不含 AAA、BBB、CCC。
  - 小缺口：「所有數字都是數值儲存格」只抽驗上述儲存格，沒有全表掃描。
- AC-23：PASS｜RT:275-300（yml 逐項比對 spec 1.1）；`LogFileSettingsTest` 加了 `ledger-import`；RT:110-133（空白與檔案不存在 → 1，訊息指出原因）。
- AC-24：PASS｜RT:225-249。來源、csv、portfolio.xlsx、reports/holdings-snapshot.xlsx 的位元組與修改時間都不變，新增檔案剛好是資料庫與一份報表。
- AC-26：PASS｜RT:251-262。範本匯入為 0 筆交易、0 檔股票，結束碼 0；Cash Flow 192、Performance 72 格全部一致。
- AC-26A：PASS｜上次已逐項比對範本 zip，這次不重複。
- AC-27：PASS｜RT:330-335 驗 `.gitignore` 六行；上次已用 `git check-ignore` 驗四個路徑，`git status` 沒有資料庫檔。
- AC-28：PASS｜RT:337-354。上次也讀了腳本全文；測試只驗字串存在，不驗腳本實際執行。

### 邊界情況（步驟 5）

- **資料不足或空白**：空白範本（AC-26）、沒有起始月份（AC-13）、沒有現價（AC-17A）、整張空白的列、公式沒有存檔結果，都有測試覆蓋。
- **Excel 被鎖住**：
  - 來源只用 `Files.readAllBytes` 整份讀入，沒有寫入來源，也沒有產生 `.~lock`。
  - ps1 先複製再匯入；若來源被獨占鎖住，`Copy-Item` 會在 `ErrorActionPreference=Stop` 下丟錯，`finally` 仍刪暫存資料夾，結束碼不是 0。
  - 沒有針對這個情況的測試，列為 [建議]。
- **欄位順序不同**：`LedgerWorkbookReader` 用表頭名稱找欄（行 135-149），在實作上滿足。沒有任何測試把欄位順序打亂，列為 [建議]。
- **日期與時區**：
  - 報表檔名與備份檔名都用注入的 `Clock`（`LedgerImporter.java:45`）轉台北時間，沒有 `Instant.now()`。
  - 測試用 `Clock.fixed` 的 UTC 01:15:30 驗出 09:15:30。
  - `meta` 存 UTC 並可讀回。
- **匯入中途失敗，既有資料庫是否不變**：
  - 成功路徑：流程是先寫暫存庫、核對、寫報表，最後才換名（`LedgerImporter.java:47-71`）。
  - 失敗路徑：任何例外都刪暫存檔、`-journal` 與當次報表（行 63-69）。
  - 換檔失敗 → 舊檔從 `.bak` 改回（行 104-111）。
  - `replace=false` 時目標存在 → 先拒絕，換檔前再檢查一次。
  - 測試驗證：IT:279-301、IT:377-402。
  - 小瑕疵：失敗時 `data/` 與 `reports/` 可能留下空資料夾，不是檔案，不影響 AC。
- **其他**：沒有網路、Finnhub 限流與 Telegram 的問題。這個模式不呼叫外部 API；程式碼裡也沒有 `Instant.now()`。

### log 與報錯訊息是否印出金額、股數、價格

- 沒有。
  - 錯誤訊息只有工作表、儲存格位址、表頭名稱、重複位置、列號。
  - 我檢查了 `LedgerWorkbookReader` 的 `problems.add` 與警告文字，沒有放進儲存格內容。
  - `LedgerImportRunner` 只印格數、筆數、路徑；Ticker 與警告不進 log，警告只寫在報表裡。
  - 未預期例外（含 SQLException）只印類別與堆疊（RT:135-143 驗證 "138.56" 不外洩）。
  - IOException 只印路徑與原因。
- 缺口：「錯誤訊息不含內容」只對文字 "abc" 驗證過；日期、`#REF!` 等其他訊息靠讀程式碼確認，沒有測試。

### 其他發現

- [必修] 無。
- [建議] 加一個測試：Transactions 或 Holdings 欄位順序對調後仍能匯入與比對。
- [建議] 補上來源被鎖住（無法讀取）時，結束碼 1 與訊息的測試。
- [建議] 補上「沒有現價」情境下 log 沒有 Ticker 的測試。
- [建議] dev-notes 中「CLAUDE.md 沒改」的敘述已過期，主 session 已改，請更新。
- 結論：沒有 AC 失敗，也沒有找到會讓功能出錯的問題。

RESULT: PASS
