# 驗收：美股帳本改用 SQLite：階段 3「匯出 xlsx」

驗收範圍：worktree `G:\ws_2026\stock\.claude\worktrees\sqlite-ledger`（branch `sqlite-ledger`），對照 `spec.md`（含 Q4、Q4-5 選 B、Q4-6 起點列）、`dev-notes.md`、`qa-report.md` 第 1 輪（PASS，[必修] 無）。
SD 用 Read／Grep 打開實作與測試逐條對照；沒有跑 `mvn test`（測試結果採 QA 第 1 輪：724 個，失敗 0、錯誤 0、略過 2，結束碼 0），沒有啟動主程式，也沒有讀使用者的真實帳本。

## AC 對照

- AC-1：✅ `LocalOnlyFilter` 白名單加 `/api/ledger/export`，和寫入介面同一套檢查（POST 以外 405、Origin 不對 403、不是 JSON 415，所有回應都帶 `X-Frame-Options: DENY` 與 `frame-ancestors 'none'`）；`LedgerWebController#export` 只接受 `{}`（其他 400）。
  - 測試 `LedgerExportWebTest#urlMethodAndSecurity` 用真的 Tomcat 隨機埠，逐項測規格列出的方法、網址、Origin、Content-Type、內容與 CORS 預檢。每個被拒的請求之後都確認資料庫、底稿、報表資料夾、備份不變。最後確認 2a 的 GET 與 2b 的寫入照樣能用。
- AC-2：✅ 測試替身 `ThrowingExporter` 在 `exporting()` 掛勾（寫完資料、存檔之前）丟出 `IllegalStateException("AAA 123.45")`。
  - 回應正好是固定訊息，報表資料夾沒有任何檔案（含暫存檔）。
  - 連續兩次只有一行 WARN，含類別、不含 `123.45`（`LedgerExportWebTest#unexpected`）。
- AC-3：✅ `LedgerExporterTest#fileAndResponse` 確認：
  - 檔名與路徑、底稿、`revision` 0；報表資料夾只有一個檔；
  - 同一秒再匯出加 `-2`，第一個檔的位元組不變；
  - 報表資料夾裡的 `portfolio-now.xlsx`、`daily-briefing.xlsx` 的位元組與修改時間都不變；
  - 每次成功剛好一行 INFO。
  - 實作 `LedgerExporter.Run#save`：同一個資料夾先寫 `.portfolio-now-export-*.tmp`，再用不覆蓋的 `Files.move` 改名；失敗時刪掉暫存檔。
- AC-4：✅ `LedgerExporterTest#layout`：
  - `extended` 是空陣列；工作表、合併儲存格、條件格式、資料驗證、表格、圖表數列、欄寬、名稱都相同；
  - 每格數字格式相同；公式文字相同；
  - 拿掉公式的只有 AC-5 那 6 格手續費（I6、I10、I12～I15）；其他非輸入格的值與型別相同。
- AC-5：✅ `LedgerExporterTest#inputs`：
  - Transactions 13 列 × 13 欄和資料庫相同（日期、數字、`00123` 文字、空白），第 19 列以下和範本相同。
  - 手續費第 7、8、9、11、16、17、18 列保留公式，結果是 1、0.6、0.78、0.21、0.05、0.06、0.231；第 6、10、12～15 列資料庫是空白、公式算出 0，換成空白（dev-notes「設計取捨」有逐列說明）。
  - 一般設定 6 項、股票清單 AAA／BBB、Daily Assets 3 列（−500 數字、「加碼」文字）、Performance 2026-01／02 的期末總資產，都和規格的值相同。
- AC-6：✅ `LedgerExporterTest#results`：Transactions 13 列 × 7 個計算欄、「檢查」都空白；Holdings AAA／BBB、Dashboard 10 格、有效匯率、Cash Flow 3 個月、Performance、Settings 即時／有效價格、LivePrices 第 1～3 列，都和規格的數字相同；每一個公式格都有存檔結果。
  - Daily Assets 照範本公式算的值（dev-notes 沒有寫出來，這裡補記，範本是公開的）：
    - D6 沒有公式、空白；
    - D7 = −950、E7 = −0.095；
    - D8 = `#VALUE!`、E8 = 空字串。範本 D7:D443 的公式是 `B−B上一列+F`，F8 是文字「加碼」，所以是 `#VALUE!`；E 欄有 IFERROR，所以是空字串。
- AC-7：✅ `LedgerExporterTest#checked`：
  - E1 讀回核對：輸入不一致 0、無法比對 0、「這格沒有公式」0 格，和 `differences.count` 0 一致。
  - 拿掉 AAA 的配置差異公式之後，多一格 Holdings!Q7，網頁的值 0.4，備註「這格沒有公式」，JSON 欄位也對。
- AC-8：✅ `LedgerExporterTest#roundTrip`：E1 匯入 DB2，五種輸入資料完全相同；E2 和 E1 每一格（型別、值、公式、數字格式）與結構都相同。
- AC-9：✅ `LedgerExporterTest#templateItself`：比對 11,971 格，不同 0。不比 LivePrices 工作表與 `Dashboard!N3`（範本唯一用到 `TODAY()` 的格子，需求 0 第 2 項）。
- AC-10a～h：✅ `LedgerExporterTest` 的 `addedTransaction`、`feeRate`、`addedStock`、`deletedStock`、`addedAssets`、`deletedTransactionOnE1`、`settingsByLabel`、`settingWithoutPlace`、`monthBeforeStart`：每一項的列號與數字都照規格寫。g 的兩種情況都有測：範本沒有空列時提醒「沒有位置」；副本有空列時放進第一個空列。
- AC-11：✅ `LedgerExporterTest#prices`：
  - 刪 AAA 的價格：LivePrices 只有 BBB，即時價格是空字串，warnings 有「AAA（持有中）」，`differences` 0。
  - AAA 改成 14 之後，Holdings 與 Dashboard 的 4 個數字都對。
  - 排序是 AAA、BBB、CCC、ZZZ；更新時間是 NULL 的那一列 `UpdatedAt` 空白。
- AC-12：✅ `LedgerExporterTest#selfCheckMismatch`、`#unusableBase`：自我核對（`Dashboard!G5`）、`INDIRECT`、循環參照、缺表頭「類型」、25 格只列 20 個加「等 5 格」，都是 409。每一個都經 `LedgerExportFixture#fails` 確認沒有多出檔案（含暫存檔），資料庫與底稿不變。
- AC-13：✅ `LedgerExporterExtendTest`：
  - `transactions501`：501 筆 → `extended` 505 → 506、1,296 處；第 506 列是第 505 列往下移；找不到結束列 505 的範圍；範本每一個公式格都等於「505 換成 506」的範本公式；Dashboard 4 個數字與 Cash Flow 入金對；500 筆不延伸。
  - `transactions3000`：3,000 筆 → 第 3,005 列有公式，約 2.7 秒（門檻 30 秒）。
  - `extendAgain`：E3 → DB3 → E4 和 E3 完全相同；E3 當底稿再加 1 筆，延伸到第 507 列（表格、兩個資料驗證、條件格式都到 507）。
- AC-13A：✅ `LedgerExporterExtendTest`：
  - `stocks51`：股票清單 63 → 64（3 處）、Holdings 55 → 56（58 處）。
  - `holdingsSourceNotLast`：Holdings 第 54、55 列對調後，第 56 列從第 54 列複製，引用 Settings 第 64 列。
  - `holdingsMismatch`：Holdings 對不上時，51 檔 409、50 檔 200。
  - 往下搬（Q4-5 B）：
    - `stocksMoveNotes`：範本 52 檔不搬；53 檔「資料來源與限制」移到第 69～73 列，值、格式、列高、合併儲存格 A69:D69 都照原樣，第 67、68 列空白；E5 原樣重來相同。
    - `stocksMoveText`：A65 只有文字時，51 檔不搬、52 檔搬。
    - `stocksMoveFormula`、`stocksMoveReferenced`、`stocksMoveValidation`：有公式、被其他工作表引用、上面有資料驗證時，都是 409。
    - `holdingsMove`：Holdings A57 是文字時搬到 A59；是公式時 409。
- AC-13B：✅ `LedgerExporterExtendTest`：
  - `dailyAssets`：492 筆跳過第 67 列，延伸 496 → 498；條件格式 `D7:D498`、`E7:E498`（起點列）；副本加的折線圖兩個範圍都到 498，引號不變；4 處範圍跟著延伸。
  - `months`：期末總資產 2028-06 → 兩張表都到第 35 列，表格、條件格式跟著延伸，核對沒有月份差異；只有一筆 2028-02 的交易 → 到第 31 列。
  - `monthsMove`：Performance A30 是文字時往下移 6 列；B30 是公式時 409。
  - `livePrices`：120 檔 → 引用延伸到 `$C$121`（50 處）；108 檔不變。
- AC-13C：✅ `LedgerExporterExtendTest`：
  - `dailyTotalRow`：跳過第 67、497 列，第 497 列不補公式。
  - `transactionGap`：Transactions 第 12 列跳過；E1′ 匯入再匯出每格相同，也沒有「跳過」的提醒。
  - `transactionGapBelow`：第 507 列跳過，延伸 505 → 509。
  - `notExtended`：`隨手記!A1` 的範圍沒有延伸，501 筆提醒、500 筆不提醒。
  - `pivotTable`：底稿有樞紐分析表時提醒。
- AC-13D：✅ 實作是 `LedgerCalculator.months`：至少 24 個月，延伸到最晚的交易或期末總資產所在的月份，早於起始月份的不算。
  - `LedgerCalculatorTest#monthCount`：24、30、26，以及 2025-12 不算。
  - `LedgerApiTest#monthsFollowData`：`cashFlow`、`performance` 各 30 個月，最後一個是 2028-06，期末總資產 9,900。
  - `LedgerCheckerTest#missingMonths`：兩張表各缺 2028-01、2028-02，共 4 格不一致。
- AC-14：✅ `LedgerExportWebTest`：
  - `unavailableFiles`：底稿不存在、是隨機位元組、報表資料夾其實是檔案，都回 503，訊息含路徑。
  - `lockedBase`：Windows 上用 `FileChannel.lock` 鎖住底稿，503。
  - `databaseVersions`：版本 1、2 回 200，版本與內容都不變；版本 4 回 503，位元組不變；資料庫不存在時訊息含「請先執行 ledger-import.bat」。
- AC-15：✅ `LedgerExporterTest#unchanged`；每個失敗都經 `LedgerExportFixture#fails` 檢查資料庫（含 meta）、備份資料夾、底稿的位元組與修改時間不變。
- AC-16：✅ 兩個匯出測試類別的 `@AfterEach noSecretsInLog` 檢查 log 沒有規格列的 10 個字串。
  - 成功只有一行 INFO（`LedgerExporter.java:165`，內容是路徑、筆數、延伸數、差異數、提醒數）。
  - 409 一行 WARN，只有原因類別與位址（`:174`）；503 照 2a、2b 的 `LedgerProblemLog` 處理。
- AC-17：✅ `LedgerFormulaEngineTest`（18 個）涵蓋規格列的每一項：運算子、浮點、比較、錯誤、SUMIFS（含陣列條件）、LOOKUP、VLOOKUP、日期與 1904、TEXT、ROUND、共用與陣列公式、不支援與循環、`TODAY()` 標記。範本自我核對 7,148 格，不一致 0、不支援 0。
- AC-17A：✅ `LedgerRegionRulesTest`（7 個）：其他工作表、引號、自己的逐列範圍、往下複製、Holdings 來源列、套用範圍、起點列，另加 LivePrices。
- AC-18：✅ `PortfolioWebPageTest#onlyPostsToTheEditApi`：`method:` 只能出現在 edit 與 export 兩處 POST JSON 的 fetch 裡，匯出固定是 `body: '{}'`。其他規則照舊。
- AC-19：✅ QA 讀程式碼確認；SD 也看過 `reports/portfolio-now.html` 第 11 節：
  - 按鈕預設 `hidden`，只有 `startServed()` 會顯示；按下時停用、顯示「匯出中…」，`finally` 還原。
  - 請求固定是 POST `{}`；通知內容依第 8.1 節；連不上時顯示「連不上主程式，沒有匯出」。
  - 通知只用 `showNotice` 以 DOM 節點寫入，自動更新不會清掉；`file:` 模式的選檔說明加了匯出檔那一句。
- AC-20：✅ DEV 依規矩用真實帳本的副本做（只複製 xlsx 到 repo 外，不啟動主程式，用完刪除），dev-notes 只記格數與類別：
  - 自我核對 7,149 格，不一致 0、不支援 0；逐格比對 12,719 格，不同 0；結構數量相同；`differences` 13 格，都是已知的「配置差異」沒有公式。
  - 第 5 步延伸實測成功：沒有 409，「沒有延伸」0 處，Settings 搬 5 列；多出的 26 格都是同一個原因（新的列在範本 Q 欄就沒有公式的範圍），有結論。
- AC-21：✅ 新測試全部離線（`@TempDir`、`Clock.fixed`、隨機埠、範本先複製再用）。
  - QA 確認既有測試的斷言只改了允許的三類（`method:` 規則、白名單、建構子）；`ProjectTemplatesTest` 通過，範本沒有被改。
  - SD 沒有工具看 git diff，這一項採 QA 的檢查結果。
- AC-22：✅ 見下一節。

## TRADING_GUIDE.md 同步：✅

- §2.8：表格加 `reports/portfolio-now-export-<時間>.xlsx`（第 422 行）。
- §2.12：「月份列不夠」（第 916 行）。
- §2.13：
  - 「看到什麼」寫了月份數（第 953 行）。
  - 「只有本機的網頁能寫入」加上匯出與離線選匯出檔（第 1008、1010 行）。
  - 新的「匯出 xlsx」段（第 1012～1082 行）涵蓋第 10 節要求的每一項：按鈕、位置與檔名、舊檔不刪、底稿、內容、每日增減（Q2）、單向、個人資料、通知怎麼讀、會長大的區域、往下搬、409／503 表、`differences`、log。
- §9：主表加 `stock.ledger.export.base-file`（第 1312 行），環境變數加 `LEDGER_EXPORT_BASE_FILE`（第 1362 行）。預設值和 `application.yml` 第 67 行的 `${LEDGER_EXPORT_BASE_FILE:${stock.portfolio-now.file-path}}` 一致。
- README 第 4 節（第 151、152、161 行）、第 5 節（第 196 行）已更新；`CLAUDE.md` 沒改。

## 結論與備註

每一條 AC 都有對應的實作與測試，QA 判 PASS，文件已同步。**驗收通過。**

不影響驗收的小地方（之後順手修即可，不退回）：
1. dev-notes 沒有寫 AC-6 要求的「Daily Assets 三列的值」，已補記在上面 AC-6。
2. QA 的建議：`differences` 是 0 時，網頁通知沒有「和網頁的數字不同的格子：0 格」那一行。規格寫「總數」，顯示 0 會更一致；影響很小。
3. TRADING_GUIDE 寫的「不能自動往下搬」條件多了一項：「合併儲存格跨過區域的最後一列」。這是實作比規格嚴格的地方，符合規格「寧嚴勿寬」，文件和實作一致。

留給合併後或下一階段的事項：
- **合併後請使用者確認**（規格同名一節第 1～5 項；離線測試驗不了 Calc 的畫面）：
  - 按「匯出 xlsx」，看通知與 `reports/` 的新檔。
  - 用 Calc 開匯出檔：圖表、條件格式、下拉選單正常，Dashboard 的數字和網頁相同。照通知的 `differences` 去修 `portfolio-now.xlsx`（目前預期是 13 格「配置差異」沒有公式）。
  - 離線檢視只選匯出檔，看得到帳本。
  - 不要在匯出檔裡記帳。
  - 第一次有區域超過底稿的列時，在 Calc 確認延伸的列涵蓋了圖表、條件格式、下拉選單與數字。
- **要讓使用者知道的行為**：
  - Daily Assets「較前一日增減」照底稿的公式算，公式會把備註欄加進去。備註是文字（例如「加碼」）的那一列，匯出檔會是 `#VALUE!`，和在 Calc 開 `portfolio-now.xlsx` 相同（Q2）。網頁用自己的算法，不受影響。
  - 月份數會延伸到最晚的交易或期末總資產（Q4-2）。日期打錯成很多年以後的話，網頁與匯出檔的 Cash Flow、Performance 會跟著多出很多個月；把日期改回來就會恢復。
- **補充驗測沒有做**：啟動主程式的驗測不是 AC，要先由主 session 問過使用者。要做的話，照規格「補充驗測」一節的條件。
- **下一階段（階段 4）**：
  - `portfolio-now.xlsx` 退場後要用哪一份當底稿（Q32）；
  - 主程式改讀 SQLite、停用 CSV 與 xlsx；
  - 之後有網頁、Java 兩份公式計算器要一起維護（Q38 的代價）。
- 改動都還沒有 commit（照指示不 commit）。

RESULT: ACCEPT
