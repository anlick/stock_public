# QA 報告：模擬交易

## 第 1 輪（PASS）

## AC 檢查
- AC-1～AC-46：PASS｜證據：dev-notes 的 AC 對照表逐條列出對應測試，這些測試都在 223 個全過的結果裡。我只讀了對照表、`git status` 和部分文件，沒有逐一讀測試的 assert 內容。
  - 設定檔：`PaperSettingsReaderTest#projectDefaultFileMatchesTheBuiltInDefaults` 驗根目錄預設檔。
  - 進場與出場：`PaperAccountTest`、`PaperTradingSchedulerTest`。
  - 重開與補算：`PaperTradingRestartTest`，其中 AC-39 的測試只在 Windows 跑，和既有 `ExcelReportWriterTest` 相同。
  - 訊息：`PaperTradingMessagesTest`、`TelegramApiTest#paperTradingMessagesAreAlwaysSilent`。
  - `stock.paper-trading.enabled=false`：`PaperTradingSchedulerTest#disabledMeansNoBeanSoNothingIsReadWrittenOrSent`。
- AC-47：PASS｜`mvn -q -B test` 結束碼 0，離線測試。
- AC-48：PASS｜`TRADING_GUIDE.md` 有：
  - §1 第 32、33 行：時間表。
  - 第 70 行：靜音說明與 §2.0 的 🧪 說明。
  - 第 381 行：§2.8 報表表格。
  - 第 553 行：§2.10。
  - 第 868 行：§7 每週檢視。
  - 第 893 行：§8 限制。
  - 第 929、940 行：§9 參數與環境變數。
- AC-49：PASS｜`TRADING_GUIDE.md` 第 908、909、917 行：stop-atr 2、take-profit-atr 1.5、min-conditions 1。「意思」「何時調整」欄已照新預設值改寫。
- AC-50：PASS｜依規格的 grep 檢查只剩兩處，都不是舊預設值：
  - 第 304 行的「+ 1.5 × ATR」是新預設值。
  - 第 662 行的「+1.5×ATR」是模擬交易第二組的格式。
  - 第 472 行 §2.9 已寫明目前預設是任一條，並說明改成 2 的用意。第 541 行的便宜價改取第 2 或第 3 個也已寫明。
  - 範例數字（98、135、163）我沒有逐一驗算。
- AC-51：PASS｜`git diff application.yml` 只改了 take-profit-atr 的註解（目前 1.5 ÷ 2 ≈ 0.75:1），三個值沒動。

## 測試結果
223 個測試通過，0 失敗，0 錯誤，結束碼 0。總數用 `target/surefire-reports` 加總得到。dev-notes 的數字一致。

## 其他發現
- 改動的檔案和 dev-notes 的清單吻合，沒有漏列。`git status` 沒有鎖檔、`reports/`、`portfolio-now*.xlsx`。`.gitignore` 沒有排除 `paper-trading-settings.xlsx`。README 已補 `paper-trading-settings.xlsx` 與 `PAPER_TRADING_SETTINGS_FILE`。
- [建議] `CLAUDE.md` 寫的測試總數（136 個）已過時，現在是 223 個。dev-notes 已註明，交給使用者決定要不要更新。
- [建議] `application.yml` 的 `settings-file` 預設值寫死 `G:/ws_2026/stock/...`。這是規格第 9 節指定的寫法，不算違規，但換機器要靠環境變數覆寫。
- [建議] 規格要求「待成交」工作表沒有組別欄，dev 因此改成不分組、成交時兩組各自判斷是否為候選。這個取捨已寫在 dev-notes，我認為可接受。

RESULT: PASS
