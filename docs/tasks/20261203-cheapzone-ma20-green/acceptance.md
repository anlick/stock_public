# 驗收：便宜區工作表 MA20 < MA50 時 MA20 儲存格標成綠色

驗收方式：讀 `spec.md`、`dev-notes.md`、`qa-report.md`，再打開 dev-notes 列出的 6 個檔案逐條核對程式與測試斷言，並查 `target/surefire-reports`。SD 沒有執行測試、git 或 LibreOffice；依靠 QA 結果的地方會寫明。

下面的測試沒寫類別時，都是 `ReportExporterCheapZoneTest`。

- AC-1：✅ `ReportExporter#briefingSheets` 在 MA20 後插入 MA50。`#ma50ColumnFollowsMa20` 比對完整 26 個標題、凍結窗格，以及自動篩選 `A1:Z2`。
- AC-2：✅ `ReportExporter#bearishMa` 用 double 嚴格小於比較，不四捨五入。`#onlyTheMa20CellTurnsGreenWhenMa20IsBelowMa50` 的 7 檔輸入與預期都和規格表相同。FFF 的核對見下方。
- AC-3：✅ 同一測試逐格檢查 AAA、ABB 除 MA20 外的 25 格沒有底色，整個便宜區沒有 `92D050`。
- AC-4：✅ 同一測試檢查 AAA（有標色）、BBB（沒有標色）的 MA20、MA50 是數值、格式 `0.00`，兩欄欄寬都是 13 × 256。
- AC-5：✅ `#movingAveragesMatchTheVolatilitySheet` 用 60 根假日 K 從排程跑到寫出 Excel：90 / 96 有標色，100 / 94 沒有底色，誤差 1e-9，日 K 日期 = D1。波動度與便宜區兩邊都檢查。
- AC-6：✅ `#everyDayKeepsItsOwnColour`，數字與規格相同，含 D2 重寫後仍是 4 列、D1 不變。
- AC-7：✅ `ExcelReportWriter#addNote`。`#theMa20HeaderAlwaysHasExactlyOneHiddenNote` 在三次寫入後各檢查一次：J1 文字與型別、註解數、三行內容、隱藏、框的大小、其他工作表 0 則、`comments*.xml` 與 `vmlDrawing*.vml` 各 1 個。
- AC-8：✅ `ReportExporter#briefingUpdates`。`#olderRowsGetMa50FromTheVolatilitySheetOfTheSameDay` 涵蓋 4 檔、其他 25 欄寫入前後相同、D2 再寫後不變。
- AC-9：✅ `#existingMa50IsNeverOverwritten`（波動度 100，便宜區維持 90、沒有底色）。
- AC-10：✅ `#missingVolatilitySheetOrColumnLeavesOlderRowsBlank`，「沒有工作表」與「沒有 MA50 欄」兩種舊檔都測。
- AC-11：✅ `#lockedFileIsBackfilledInTheDatedCopyAndMergedBack`，測試報告顯示有執行、沒有略過。另有 `#backfillReadsTheDatedCopyWhenItIsTheSource` 確認來源是備用檔時從備用檔補值。
- AC-12：✅ `#otherSheetsKeepTheirColumnsAndColours`、`#otherReportsHaveNoNotesAndNoGreen`、`ExcelReportWriterTest#headerNoteIsRecreatedOnEveryWriteAndOffByDefault`。既有建構子保留，其他報表的呼叫端都沒有傳標色或註解。
- AC-13：✅ 依檔案修改時間排序，規格定稿後 `src/` 只有 dev-notes 列出的 5 個 Java 檔有變動；列為不可改的類別、`service/backtest/`、`application*.yml` 都比規格舊。`application.yml` 的 `refresh-delay-ms: 60000` 仍在。`ReportExporterTest` 便宜區 ≥ 10 的欄號是 13、15、17、23、13 共 5 處，與新欄位順序相符；「其他既有斷言沒改」依 QA 的 git 差異檢查。
- AC-14：✅ POI 重新開啟與 5 個工作表的順序在 `#theMa20HeaderAlwaysHasExactlyOneHiddenNote`。LibreOffice 轉檔、轉檔後再寫入一天，依 QA 手動執行的結果。
- AC-15：✅ `target/surefire-reports` 各類別加總 316 個，0 失敗、0 錯誤、0 略過，含 `ProjectTemplatesTest` 5 個。結束碼 0 依 QA 報告。新測試用 `@TempDir`、假的 Yahoo 與 Telegram、`Clock.fixed`。
- AC-16：✅ 見下一條。
- TRADING_GUIDE.md 同步：✅
  - §2.8：便宜區欄位表含 MA50；新增淺綠色一段，寫出 MA20 < MA50、不是買進訊號、和「持有」草綠色的差別、舊列補值規則、標題說明。
  - §2.9：新增「Excel『便宜區』工作表的綠色 MA20」一段，寫出意思、不影響三個條件、符合條件數、便宜價與強度、請搭配便宜價看。
  - 原本「便宜價……不是合理價或目標價」那一行仍在，沒有牴觸。沒有新參數，§9 不用改。

## AC-2 的 FFF 核對

QA 註明沒有逐列重看 FFF 的斷言，SD 已自行核對，測試有涵蓋規格的數字：

- 輸入：`new Ma("FFF", "99.996", "99.999")`，和規格相同。
- 斷言：`assertMa(sheet, D1, "FFF", 99.996, 99.999, true)`。它檢查 MA20、MA50 是數值且等於規格值（誤差 1e-9，小於兩者的差 0.003）、MA20 是實心 `C6EFCE`、MA50 沒有底色。
- 檢查兩次：D1 寫入後（`BigDecimal`），以及 D2 重寫後（從檔案讀回的 `Double`）。
- 能抓到錯誤：如果先四捨五入到 0.01，兩邊都是 100.00，就不會標色，這個斷言會失敗。
- 「畫面上兩格都顯示 100.00」沒有直接斷言顯示文字。FFF 的 MA20 和 AAA 共用同一個樣式（有斷言），格式是 `0.00`；MA50 整欄同型別、同樣式，AAA、BBB 已驗為 `0.00`。所以顯示結果可以推得，不需要補測試。

## 結論與備註

16 條 AC 都有對應的實作與驗證，QA 第 1 輪 PASS，文件已同步，沒有發現超出範圍的改動。

不影響驗收的備註：

- 沒有用 Microsoft Excel 實際開啟過（Q3 已定案）。使用者手邊有 Excel 時，可以再自己開一次確認。
- `reports/daily-briefing.xlsx` 會在下一次寫入每日簡報時，才出現 MA50 欄、底色與註解。
- `CLAUDE.md` 寫的測試數「298 個」已經過時，現在是 316 個。不在這次範圍，可以另外更新。
- 提交時請注意：`application.yml`、`paper-trading-settings.xlsx` 的差異是使用者開工前自己的修改，不屬於這個需求。

RESULT: ACCEPT
