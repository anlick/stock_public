# 開發紀錄：便宜區工作表 MA20 < MA50 時 MA20 儲存格標成綠色

## 改動檔案

- `src/main/java/idv/anlick/stock/service/ExcelReportWriter.java`：
  - 新增 `CellHighlight`（條件成立的列只塗一格）、`HeaderNote`（標題註解）。`SheetData`、`SheetUpdate` 多了這兩個欄位，既有的 3、4 參數建構子都保留，預設為 null（不標色、不加註解）。
  - 新增 `SheetUpdate.replaceDay`（原本寫在 `write()` 裡的「取代同一天的列」）與 `SheetUpdate.preparedBy`（先處理讀回的資料列，再做原本的轉換）。`write()` 改用 `replaceDay`，行為不變。
  - `rebuild` 依 `CellHighlight` 標色，整個工作表共用一個樣式；依 `HeaderNote` 加上預設隱藏的註解，註解框 6 欄 × 6 列。
- `src/main/java/idv/anlick/stock/task/ReportExporter.java`：
  - 便宜區在 MA20 後面插入 MA50 欄，值取自 `Briefing.movingAverages`。
  - 新增 `BEARISH_MA_COLOR`（`C6EFCE`）、`BEARISH_MA_NOTE`，以及標色條件 `bearishMa`。
  - 新增 `briefingUpdates`（舊列補 MA50）；`exportBriefing` 改用 `writer.update`。
- `src/test/java/idv/anlick/stock/task/ReportExporterCheapZoneTest.java`：新增，13 個測試。
- `src/test/java/idv/anlick/stock/service/ExcelReportWriterTest.java`：新增 2 個測試，既有斷言沒改。
- `src/test/java/idv/anlick/stock/task/ReportExporterTest.java`：便宜區 ≥ 10 的欄號 +1（5 處），其他斷言沒改。
- `TRADING_GUIDE.md`：§2.8（欄位表、淺綠色說明）、§2.9（綠色 MA20 的意思）。沒有新參數，§9 不用改。

## AC 對照

測試類別沒寫時都是 `ReportExporterCheapZoneTest`。

- AC-1：`ReportExporter#briefingSheets` ｜ 測試：`#ma50ColumnFollowsMa20`
- AC-2、AC-3、AC-4：`ReportExporter#bearishMa`、`ExcelReportWriter#rebuild` ｜ 測試：`#onlyTheMa20CellTurnsGreenWhenMa20IsBelowMa50`（當天寫入後、隔天重寫後各檢查一次）、`ExcelReportWriterTest#cellHighlightColoursOneCellAndSharesOneStyle`
- AC-5：`ReportExporter#briefingSheets` ｜ 測試：`#movingAveragesMatchTheVolatilitySheet`（假的 Yahoo 日 K、固定 `Clock`，從 `DailyBriefingScheduler#exportBriefingNow` 跑到寫出 Excel）
- AC-6：`ExcelReportWriter#rebuild` ｜ 測試：`#everyDayKeepsItsOwnColour`
- AC-7：`ExcelReportWriter#addNote` ｜ 測試：`#theMa20HeaderAlwaysHasExactlyOneHiddenNote`、`ExcelReportWriterTest#headerNoteIsRecreatedOnEveryWriteAndOffByDefault`
- AC-8：`ReportExporter#briefingUpdates` ｜ 測試：`#olderRowsGetMa50FromTheVolatilitySheetOfTheSameDay`
- AC-9：同上 ｜ 測試：`#existingMa50IsNeverOverwritten`
- AC-10：同上 ｜ 測試：`#missingVolatilitySheetOrColumnLeavesOlderRowsBlank`
- AC-11：同上 ｜ 測試：`#lockedFileIsBackfilledInTheDatedCopyAndMergedBack`；另外 `#backfillReadsTheDatedCopyWhenItIsTheSource` 讓原檔與備用檔的波動度不同，確認是從備用檔補值
- AC-12：既有建構子預設不標色、不加註解 ｜ 測試：`#otherSheetsKeepTheirColumnsAndColours`、`#otherReportsHaveNoNotesAndNoGreen`、`ExcelReportWriterTest#headerNoteIsRecreatedOnEveryWriteAndOffByDefault`
- AC-13：沒有改到列出的檔案；`application.yml`、`paper-trading-settings.xlsx` 是使用者原本的修改，沒有動。
- AC-14：POI 重新開啟與工作表順序在 `#theMa20HeaderAlwaysHasExactlyOneHiddenNote`。LibreOffice 的部分由 QA 手動執行；DEV 先在暫存資料夾跑過一次（見下方）。
- AC-15：見「測試結果」。
- AC-16：TRADING_GUIDE.md §2.8、§2.9。
- 需求 0「缺資料」（不是數值）：`#textInsteadOfNumbersCountsAsMissing`

## 設計取捨

- **標色用條件函式**（`Predicate<List<Object>>`），沒有寫死成「A 欄 < B 欄」：寫檔程式不用知道均線。當天的列是 `BigDecimal`、舊列是讀回的 `Double`，條件一律轉成 double 再比，所以當天寫入和之後重寫的結果相同。
- **沒有用 Excel 的條件式格式**：規格要求儲存格底色本身是 `C6EFCE`，而且同一個檔案的「持有」底色也是依資料重新塗的。
- **補值放在 `update()` 的 transform 裡**：波動度排在便宜區前面，先讀到既有列的 MA50，再拿來補便宜區。來源檔一定相同，也包含備用檔。
- **代號比對不分大小寫**：`movingAverages` 的鍵是大寫；便宜區的代號照原樣寫入。
- **便宜區 MA50 是文字時不覆寫**（視為使用者自己改過），也不標色；空白或空字串才補。
- **註解框 6 × 6**：比規格的 5 × 5 大一點。便宜區的欄寬下約 540 × 120 px，第一行（最長）不會折行。
- **註解不設作者**：內容才會剛好是規格的三行。LibreOffice 轉檔後作者會顯示「作者不明」，內容不變。
- **新測試放在新類別**：`ReportExporterTest` 原本的測試資料是給摘要、持股快照用的，混在一起不好讀。

## 測試結果

`mvn test` 結束碼 0，316 / 316 通過，0 略過（新增 15 個）。

LibreOffice 手動檢查（暫存資料夾的假資料，獨立的 `-env:UserInstallation`）：
- 連續寫 3 次的檔案用 `soffice --headless --convert-to xlsx` 轉檔成功；J1 文字、1 則隱藏註解、三行內容、D1 AAA 的 `C6EFCE` 都還在。
- 轉出的檔案再寫入 12/02：舊列底色正確，註解仍是 1 則，LibreOffice 產生的註解與繪圖檔都已移除。

## 修正紀錄

（尚無）
