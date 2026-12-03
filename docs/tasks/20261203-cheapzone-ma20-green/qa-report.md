# QA 報告：便宜區工作表 MA20 < MA50 標綠

## 第 1 輪（PASS）

### AC 檢查
- AC-1：PASS｜ReportExporter.java briefingSheets 在 MA20 後插入 MA50。ReportExporterCheapZoneTest#ma50ColumnFollowsMa20 驗標題、凍結窗格與自動篩選。我另外產出的檔案確認便宜區共 26 欄，J1=MA20、K1=MA50。
- AC-2：PASS｜ReportExporter#bearishMa 用 double 嚴格小於比較，缺資料不標色。測試是 #onlyTheMa20CellTurnsGreenWhenMa20IsBelowMa50 和 #textInsteadOfNumbersCountsAsMissing。我沒有逐列重看 FFF 的斷言，但 316 個測試全過。
- AC-3：PASS｜ExcelReportWriter#rebuild 只對 cellHighlight 的那一欄設樣式。測試是 ExcelReportWriterTest#cellHighlightColoursOneCellAndSharesOneStyle 和 #assertColoursOfD1。
- AC-4：PASS｜MA50 的型別是 Type.DECIMAL，與 MA20 同為 0.00，欄寬預設值也相同。
- AC-5：PASS｜#movingAveragesMatchTheVolatilitySheet 從 DailyBriefingScheduler 跑到寫出 Excel。
- AC-6：PASS｜#everyDayKeepsItsOwnColour。
- AC-7：PASS｜#theMa20HeaderAlwaysHasExactlyOneHiddenNote。我另外用實際檔案確認：連寫 3 次後 J1 註解數是 1，三行內容正確，套件裡只有 1 個 comments*.xml 和 1 個 vmlDrawing*.vml。註解框是 6 欄 × 6 列，符合至少 5 × 5。
- AC-8：PASS｜ReportExporter#briefingUpdates 讓波動度的 preparedBy 先收集 `日期|代號 → MA50`，便宜區再補值。測試是 #olderRowsGetMa50FromTheVolatilitySheetOfTheSameDay。
- AC-9：PASS｜#existingMa50IsNeverOverwritten。
- AC-10：PASS｜#missingVolatilitySheetOrColumnLeavesOlderRowsBlank。
- AC-11：PASS｜#lockedFileIsBackfilledInTheDatedCopyAndMergedBack 和 #backfillReadsTheDatedCopyWhenItIsTheSource。補值放在同一次 update() 的 transform 裡，來源檔一定相同。
- AC-12：PASS｜#otherSheetsKeepTheirColumnsAndColours、#otherReportsHaveNoNotesAndNoGreen。既有建構子預設 cellHighlight 和 headerNote 都是 null。
- AC-13：PASS｜`git status` 沒有動到 CheapZone、SignalStrength、PaperAccount、各 Scheduler、backtest、application*.yml 的規格範圍。`application.yml` 的差異只有 `refresh-delay-ms: 30000 → 60000`，是使用者開工前的修改，仍在。`paper-trading-settings.xlsx` 的修改時間是 2026-12-02 13:49，早於這次實作，也沒被動過。ReportExporterTest 只有便宜區欄號 ≥ 10 的 5 處 +1，其餘斷言沒改。
- AC-14：PASS｜手動執行，檔案都放在 scratchpad 暫存資料夾，LibreOffice 用獨立的 `-env:UserInstallation`。沒有碰 reports/ 和根目錄的真實 xlsx。
  - 連寫 3 次的檔案可用 POI 開啟，LibreOffice 轉檔成功。轉出的檔案裡 J1=MA20，註解數是 1，三行內容完全相同，D0 和 D1 的 AAA 是 FFC6EFCE，BBB 沒有底色。
  - 把轉出的檔案當既有檔再寫 12/02：舊列底色不變，AAA 12/02 沒有底色，BBB 12/02 有 C6EFCE，註解數仍是 1，只剩 1 個 comments*.xml 和 1 個 vml。
  - 5 個工作表的順序由 #theMa20HeaderAlwaysHasExactlyOneHiddenNote 驗證。
- AC-15：PASS｜mvn test 結束碼 0，共 316 個測試，0 失敗、0 錯誤、0 略過，包含 ProjectTemplatesTest。新增測試離線，使用 @TempDir。
- AC-16：PASS｜TRADING_GUIDE.md §2.8：欄位表有 MA50，另有淺綠段落，寫出綠色 = MA20 < MA50 且不是買進訊號、與「持有」草綠色的差別、實際數值比較、舊列補值規則和 hover 說明。§2.9：新增綠色 MA20 一段，寫出綠色的意思、現價 < MA20 < MA50、不影響三條件、符合條件數、便宜價與強度，並請搭配便宜價看。「便宜價……不是合理價或目標價」那行仍在，也沒有牴觸。

### 測試結果
全部通過：316 個，0 失敗、0 錯誤、0 略過，結束碼 0。

### 其他發現
- [建議] 註解框 6 × 6 比規格的 5 × 5 大，不違規。
- [建議] `briefingUpdates` 的補值用 `row.get(CHEAP_ZONE_MA50)`。如果舊檔的便宜區工作表缺欄，readRows 是依表頭名稱讀並補 null，所以不會出錯。這部分已有 AC-8 和 AC-10 的測試覆蓋，不需處理。
- 沒有發現會讓功能出錯的問題。工作目錄裡沒有 lock 檔，也沒有不該提交的檔案。暫存檔都在 scratchpad。

RESULT: PASS
