# 驗收：模擬交易（paper trading）＋ TRADING_GUIDE §9 修正

驗收依據：
- 讀過 `spec.md`、`dev-notes.md`、`qa-report.md`（第 1 輪 PASS）。
- 實際打開並核對：
  - 程式：`PaperAccount`、`PaperTradingScheduler`、`PaperTradingReport`（欄位與每次全部重寫）、`SignalLog`（轉交在 `stock.report.enabled` 判斷之前）、`TelegramApi.sendSilentMessage`、`DailyBriefingScheduler`（更新清單含模擬持倉）、`TradingCalendar`（2026–2028 休市日逐日核對）。
  - 設定：`application.yml`。
  - 文件：`TRADING_GUIDE.md` 的 §1、§2.0、§2.6、§2.9、§2.10、§6、§9。
  - 測試：`PaperAccountTest`、`PaperTradingSchedulerTest` 裡和 AC 數字相關的 assert。
- QA 自述沒有逐一讀 assert，所以這些 assert 由 SD 補看。

**設定檔**
- AC-1：✅
  - `PaperSettingsReaderTest#parsesTheDefaultTable`、`#percentAsNumberOrTextGivesTheSameValue`。
  - `#projectDefaultFileMatchesTheBuiltInDefaults` 驗根目錄的預設檔；`paper-trading-settings.xlsx` 已存在，沒有被 `.gitignore` 排除。
- AC-2：✅ `reloadSettings` 缺檔時用 `defaults()`，只警告一次，不寫入設定檔。測試：`#missingSettingsFileUsesBuiltInDefaultsAndIsNotCreated`。
- AC-3：✅ 有效值改變時新增「設定變更」快照；`checkExits` 每一輪用 `effective` 算線，已持有部位跟著新設定。測試：`#settingsChangeAppliesToHeldPositionsFromTheNextRound`。
- AC-4：✅ 某組無效時只保留那一組的上一版；`settingsWarnings()` 產生「⚠️ 設定檔…沿用 MM/dd 的設定」；數值 > 1 視為錯誤有對應測試。

**開戶**
- AC-5：✅ `PortfolioSheetReader.readTotalAssetsUsd` 用完全相同的標籤「總資產 (USD)」取正下方那一格；開戶後不再讀 Dashboard。測試：`#readsTheUsdTotalAssetsBelowTheExactLabel`、`#opensWithTheUsdTotalAssetsAndNeverRereadsTheDashboard`。
- AC-6：✅ 讀不到時不開戶，`onSignals` 在 `account == null` 時直接返回。測試：`#readsNothingBeforeOpeningExceptTheDashboard` 也驗證不會建立 `reports/`。

**進場**
- AC-7：✅ `candidateGroups` 依來源與最低強度篩選，只收 BUY。被靜音的訊號不會進 `SignalLog.record`；`report.enabled=false` 仍會轉交（`SignalLogTest`）。
- AC-8：✅ assert 了 27012.01、38.6262、34.7076（`PaperAccountTest:82-89`、`PaperTradingSchedulerTest:284-293`）。
- AC-9、AC-10：✅
  - 收盤、盤後的訊號排入待成交，成交日 = `TradingCalendar.next`；成交價取 `getFirstTrade`（盤前優先、不算盤後）。
  - 測試 assert 了 37.32、12/04 → 12/07、11/25 → 11/27。
- AC-11、AC-34：✅ `voidExpired` 作廢預定成交日已過的待成交。
- AC-12：✅ 「盤前」和「盤中」同屬 `IMMEDIATE_SESSIONS`，立即成交；assert 了 2968.00 與 2.37。
- AC-13～AC-17：✅ `decide` 的檢查順序和規格 3.3 相同；assert 了 25050.44、36.3647、AT_LIMIT 不標記已加碼、FULL、NO_CASH、ZERO_SHARES。
- AC-18：✅ `inCooldown` 涵蓋賣出當天到之後第 N 個交易日；12/07 → 12/11、11/25 → 12/02 都有 assert。
- AC-19：✅ 財報差 0～14 天略過；12/16 略過、12/17 成交、當天略過、查無財報成交都有 assert。
- AC-20、AC-21、AC-22：✅ `boughtOn`、各組各自判斷、`Pending.ORDER`（時間 → 強度 → 代號）都有對應測試。

**出場**
- AC-23、AC-24：✅
  - 邊界 38.62/38.63、34.71/34.70、39.11/39.12、34.93/34.92 都有 assert。
  - `checkExits` 只在 09:30–16:00 檢查，而且報價的 session 必須是 REGULAR。
- AC-25：✅ assert 了 3096.00、2.48、+105.53、0.0353、2 天、30105.53。
- AC-26：✅ 12/02 買進 → 12/30 檢查；11/27 買進 → 12/28 檢查。沒有虧損就標記已檢查，之後不再檢查。scheduler 層也有測試。
- AC-27：✅ 盤前、盤後、時段未定、盤中的出場日都有 assert，11/27 → 11/25、12/21 → 12/18 也有；財報已公布就不補賣。
- AC-28、AC-29：✅ `exitReason` 的判斷順序是「停損 > 停利 > 財報 > 時間停損」；只收 🟢、不讀靜音清單。

**重開**
- AC-30：✅ `PaperTradingReport.read` 加 `PaperAccount.restore`。
- AC-31～AC-33、AC-35：✅
  - `backfill` 的範圍、跳過最後買進日以前的日 K、同一天兩條都碰到記停損、用線價成交、ATR 用 `atrBefore`、補寫每日淨值都有實作。
  - assert 了 +99.94（+3.34%）、持有 6 天、-213.41、12/08 補寫後現金 30099.94。

**報表**
- AC-36：✅ 五個工作表的欄位和規格 6.4 相同；每次 `updates` 都忽略舊列、用記憶體中的帳戶重寫。
- AC-37、AC-38：✅ `closeDay` 的回撤四天表全部 assert（+1.00/+2.31/-5.00/+3.57 等）。
- AC-39：✅ `#lockedReportFallsBackToDatedCopiesWithTheFullHistory`（只在 Windows 跑，這台開發機就是 Windows）；`newestReport` 依修改時間挑最新的一份。
- AC-40：✅ `afterClose` 在休市日直接返回。

**Telegram**
- AC-41：✅ 第一行格式的測試 assert 在 `PaperTradingMessagesTest` 與 scheduler 測試。
- AC-42：✅ `sendSilentMessage` 一律 `post(text, true)`；訊息不建立 `TradeSignal`，也不呼叫 `sendMessage`。
- AC-43：✅ 收盤摘要，含沒有交易的日子。
- AC-44：✅ 略過的訊號只寫 log 並計入統計。

**資料與開關**
- AC-45：✅ `DailyBriefingScheduler.refreshData` 把 `trackedSymbols()` 加進更新清單；`poll` 會 `ensure` ATR。
- AC-46：✅ `@ConditionalOnProperty`；`ApplicationContextRunner` 測試驗證 false 時沒有這個 bean。
- AC-47：✅ 測試都離線，用 `Clock.fixed`（逐步更換）；223/223 通過，結束碼 0。

**文件與 §9 修正**
- AC-48：✅ TRADING_GUIDE 各章節都已補上：
  - §1：第 32–33 行時間表，第 35 行一律靜音。
  - §2.0：第 70 行。
  - §2.8：第 381 行。
  - §2.10：第 553–721 行，內容和規格逐節相符。
  - §7：第 868 行。
  - §8：第 891 行起。
  - §9：第 929–942 行。
- AC-49：✅ §9 第 908、909、917 行改成 2 / 1.5 / 1，「何時調整」欄也改寫了。
- AC-50：✅ 範例數字 SD 逐一驗算過：
  - §2.0：102 − 2×2 = 98.00。
  - §2.6：100 − 2×3 = 94.00，現價 93 ≤ 94 會觸發停損。
  - 觀察買點：151 − 2×8 = 135.00。
  - 情境 D：135 / 163。
  - 便宜區：改成「符合任一條」；便宜價取最高的那個價位（第 1 個）。
- AC-51：✅ `application.yml` 的三個值不變，只改註解（「目前 1.5 ÷ 2 ≈ 0.75:1」）；`@Value` 的 1.5 / 3.0 / 2 與 `CheapZone.Rules.DEFAULT` 沒有動。
- TRADING_GUIDE.md 同步：✅ 見 AC-48～AC-50。README §4、§5 也已補上。

## 結論與備註

51 條 AC 都有實作與測試或文件對應，QA 判 PASS，TRADING_GUIDE 也已同步，驗收通過。

以下是不影響驗收的備註：

1. **規格允許範圍內的實作取捨，已寫進 TRADING_GUIDE §2.10**：
   - 待成交不分組。成交時用當時的設定重新判斷來源與最低強度。設定沒改時，結果和排入時判斷相同。
   - 交易明細的「時間」記處理成交的時間；成交價仍是第一根 1 分鐘 K 的價格。
   - 補算時，停利停損線用重開當下的有效設定計算。
2. **給使用者參考**：
   - `CLAUDE.md` 寫的測試數（約 136 個）已經過時，目前是 223 個。要不要更新由使用者決定，SD 不能修改這個檔。
   - `paper-trading-settings.xlsx` 是新檔案，commit 時要記得一起加入。
   - 休市日清單只到 2028 年，每年要補。到期時程式會 log 提醒。
3. **AC-51 保留的不一致**：程式的 `@Value` 備用預設值（1.5 / 3.0 / 2）和 `application.yml` 仍不同。這是 Q12 決定這次不改的部分，可以另開需求處理。

RESULT: ACCEPT
