# 開發紀錄：回測（backtest）

## 進度

全部完成（2026-12-02）。`mvn test` 結束碼 0，298 / 298 通過。

- [x] TradingCalendar 2021–2025 休市日、FIRST_COVERED_YEAR
- [x] DailyBar.open、YahooChartApi 解析 open、依日期區間抓日 K
- [x] TelegramApi telegram.enabled；Watchlist.settingsSymbols()；VolatilityService.compute 改 public
- [x] 日 K 快取、歷史財報、回測引擎、觀察買點近似、對照組、統計、報表
- [x] BacktestRunner、BacktestService、application-backtest.yml、backtest.bat / backtest.ps1
- [x] 測試（AC-1～AC-28）
- [x] TRADING_GUIDE（§2.0、§2.8、新增 §2.11、§8、§9）、README（§6「### 回測」）
- [x] Finnhub 歷史財報實測、手動跑一次 backtest profile

## 改動檔案

修改：
- `src/main/java/idv/anlick/stock/service/TradingCalendar.java`：補 2021–2025 NYSE 休市日（49 天），新增 `FIRST_COVERED_YEAR = 2021`，`covers()` 檢查上下限。
- `src/main/java/idv/anlick/stock/model/DailyBar.java`：新增 `open` 欄位（第二個欄位），保留舊的 5 參數建構子（open 為 null）。
- `src/main/java/idv/anlick/stock/api/YahooChartApi.java`：日 K 解析讀 `open`；新增 `getDailyBarsBetween(symbol, from, to)`（`yahoo.history-endpoint`，period1/period2 = 美東 00:00）與可測的 `historyUrl`、`parseDailyBarsBetween`。
- `src/main/java/idv/anlick/stock/api/TelegramApi.java`：新增 `telegram.enabled`（預設 true）；false 時 `post` 只寫 debug log。HTTP 送出抽成 `send(HttpRequest)` 方便測試計數。
- `src/main/java/idv/anlick/stock/task/Watchlist.java`：新增 `settingsSymbols()`（portfolio-now.xlsx Settings 的代號，觀察買點的範圍）。
- `src/main/java/idv/anlick/stock/service/VolatilityService.java`：`compute` 改成 public（回測套件要用）。
- `src/main/resources/application.yml`：新增 `telegram.enabled: true`、`yahoo.history-endpoint`。
- `src/test/java/idv/anlick/stock/service/TradingCalendarTest.java`：HOLIDAYS 筆數 29 → 78；新增 AC-10 測試。
- `src/test/java/idv/anlick/stock/api/TelegramApiTest.java`、`YahooChartApiTest.java`：新增 AC-2、open／區間測試。
- `TRADING_GUIDE.md`：§2.0「怎麼用強度」、§2.8 報表表格、新增 §2.11、§8（強度沒有回測、休市日 2021～2028、回測的限制）、§9（`telegram.enabled`、`yahoo.history-endpoint`、`stock.backtest.*` 表、`BACKTEST_*` 環境變數）。
- `README.md`：§6 新增「### 回測」。

新增：
- `src/main/java/idv/anlick/stock/service/backtest/`
  - `BacktestService`：流程（參數檢查 → 設定檔 → 日 K → 財報 → 每段期間 → 說明 → 報表）、最後一個完整交易日、檔名。
  - `BacktestEngine`：逐日處理（開盤待成交 → 出場 → 觀察買點 → 收盤），帳戶用 `PaperAccount`。
  - `MarketSignals`：用日 K 重算便宜區、收盤訊號、觀察買點（比照主程式）。
  - `CandidateApprox`：觀察買點的日 K 近似與強度。
  - `BarSeries`、`MarketData`：日 K 索引與「D 之前」波動度快取。
  - `BarCache`：日 K 快取（增量、分割偵測、失敗沿用）。
  - `EarningsHistory`、`EarningsBook`：Finnhub 逐年查詢（限速、重試、快取）、季別涵蓋、說明列。
  - `BuyAndHold`：SPY 與等權重對照組（小數股）。
  - `Summary`：摘要統計（年化、回撤、勝率、連虧、帳平）。
  - `BacktestReport`：六個工作表。
  - `Period`、`TradeRow`、`SkipStats`、`SymbolScopes`、`BacktestParams`、`BacktestException`。
- `src/main/java/idv/anlick/stock/task/BacktestRunner.java`：`ApplicationRunner`（`stock.backtest.run-now=true`），清單範圍 `scopes()`，結束碼。
- `src/main/resources/application-backtest.yml`
- `backtest.bat`、`backtest.ps1`（UTF-8 BOM，比照 export-briefing）
- 測試：`src/test/java/idv/anlick/stock/service/backtest/`（`BacktestFixtures`、`BacktestEngineTest`、`CandidateApproxTest`、`BuyAndHoldTest`、`BarCacheTest`、`EarningsHistoryTest`、`MarketSignalsTest`、`BacktestServiceTest`）、`src/test/java/idv/anlick/stock/task/BacktestRunnerTest.java`

## AC 對照

- AC-1：`application-backtest.yml` ｜ 測試：`BacktestRunnerTest#backtestProfileTurnsEverythingElseOff`
- AC-2：`TelegramApi#post` ｜ `TelegramApiTest#disabledSendsNoHttpRequest`（既有 TelegramApiTest 全過）
- AC-3：`BacktestRunner#execute`、`BacktestService#run` 的檢查 ｜ `BacktestRunnerTest#successLogsTheReportPathLastAndReturnsZero`、`#failuresReturnOne`、`#scriptsShowTheResultAndPause`；`BacktestServiceTest#invalidFirstGroupStopsBeforeAnyReport`、`#badPeriodsAndMissingDataAreErrors`
- AC-4：`BacktestService#reportFile`（台北時間、-2） ｜ `BacktestRunnerTest#onlyTheReportAndTheCacheAreAdded`、`BacktestServiceTest#fileNameUsesTaipeiTimeAndNeverOverwrites`
- AC-5：`BacktestService#capital/#period/#lastCompleteTradingDay` ｜ `BacktestServiceTest#initialCapitalAppliesToAllFourRows`、`#periodsStartOnTheFirstTradingDayAndEndNoLaterThanTheLastCompleteDay`、`#lastCompleteTradingDayDependsOnTheClock`、`#blankValidationStartSkipsTheValidationPeriod`
- AC-6：`BacktestService`（needStart）、`BarCache` ｜ `BacktestServiceTest#thirtySymbolsOverBothDefaultPeriodsWithinAMinute`（起日 ≤ 2019-02-01）、`BarCacheTest#firstRunDownloadsFromTheWarmupStartAndDropsTheUnfinishedDay`、`YahooChartApiTest#historyParsesTheOpenAndKeepsOnlyTheRequestedDates`
- AC-7：`BarCache#load` ｜ `BarCacheTest` 全部（0 次請求、增量 ≤ 11/15、0.6% 重抓與 log、0.4% 合併、起日提早重抓、失敗沿用／略過）
- AC-8：`BacktestService`（MIN_BARS、晚上市說明）、`BuyAndHold` ｜ `BacktestServiceTest#shortHistoriesAreSkippedPerPeriodAndCalendarGapsAreListed`、`BuyAndHoldTest#equalWeightKeepsUnusedAllocationAsCashUntilTheFirstBar`
- AC-9：`EarningsHistory`、`EarningsBook`、引擎的財報判斷 ｜ `EarningsHistoryTest`（說明列、間隔、429 重試、兩次失敗不寫快取、第二次只查今年明年）；`BacktestEngineTest#fillsWithinFourteenDaysOfEarningsAreSkipped`、`#earningsExitAtTheOpenBeforePreMarketReportsOrOnTheDayOfAfterCloseReports`、`#quartersWithoutEarningsDataNeverSkipOrExitForEarnings`；`BacktestServiceTest#withoutApiKeyFinnhubIsNeverCalled`、`#earningsGapsAreListedWhenQueried`
- AC-9A：`BacktestRunner#scopes`、`MarketSignals` ｜ `BacktestRunnerTest#eachSourceUsesTheSameSymbolsAsTheMainProgram`、`MarketSignalsTest#eachSourceOnlyChecksItsOwnSymbols`、`BacktestServiceTest#shortHistoriesAre…`（等權重檔數）
- AC-10：`TradingCalendar`、`BacktestService#calendarMismatch/#calendarCoverage` ｜ `TradingCalendarTest#coversTwentyTwentyOneToTwentyFiveForBacktests`、`BacktestServiceTest#shortHistoriesAre…`（2025-03-12）、`#calendarOutsideTheHolidayListIsNoted`
- AC-11：`MarketSignals`（視窗）、`BarSeries#window/#windowBefore` ｜ `MarketSignalsTest#changingTheFutureDoesNotChangeThePast`、`#signalsMatchTheMainProgramsDetectors`
- AC-12：`BacktestEngine#openFills/#queue/#accepts` ｜ `BacktestEngineTest#closeSignalsFillAtTheNextTradingDaysOpen`、`#goodFridayIsSkippedWhenFilling`、`#weakSignalsAndOtherSourcesAreCounted`、`#closeSignalSourceFillsNextOpenWhenSelected`、`#missingBarOnTheFillDayVoidsTheOrder`
- AC-13：`BacktestEngine#run` 的順序 ｜ `#openFillsComeFirstAndHoldingsLimitApplies`、`#sameStrengthPendingOrdersGoBySymbol`、`#exitsAreProcessedBeforeCandidatesSoTheCashIsAvailable`
- AC-14：`BacktestEngine#exits` ｜ (a) `#takeProfitLineFillsAtTheLine`、(b) `#bothLinesTouchedCountsAsStop`、(c) `#gapBelowTheStopSellsAtTheOpen`、(d) `#gapAboveTheTakeProfitSellsAtTheOpenEvenIfTheLowHitsTheStop`、(e) `#justMissingBothLinesKeepsThePosition`、(f) `#positionsBoughtAtTheOpenAreCheckedTheSameDay`、(g) `#atrLinesMoveWithTheDailyAtr`、(h) `#candidateFillsAreNotCheckedForExitsOnTheSameDay`、(i) `#sameDayStopThenCandidateIsInCooldown`
- AC-15：同上 ｜ `#timeStopAtTheOpenOfTheCheckDay`、`#notLosingOnTheCheckDayMarksTheTimeStopChecked`、`#stopBeatsTimeStopAtTheOpen`
- AC-16：`CandidateApprox` ｜ `CandidateApproxTest` 全部
- AC-17：不讀 `muted-symbols.txt`、說明第 3 項 ｜ `BacktestServiceTest#shortHistoriesAre…`（NKE 照常交易、說明）、`BacktestRunnerTest#onlyTheReportAndTheCacheAreAdded`（檔案不變）
- AC-18：`BacktestEngine#endHoldings`、`Summary` ｜ `BacktestEngineTest#positionsStillHeldAtThePeriodEndAreValuedAtTheClose`
- AC-19、AC-20：`BuyAndHold` ｜ `BuyAndHoldTest#spyBuysFractionalSharesAtTheFirstOpen`、`#equalWeightKeepsUnusedAllocationAsCashUntilTheFirstBar`、`#fillStepsDownWhenRoundingLeavesNegativeCash`
- AC-21：`Summary` ｜ `BuyAndHoldTest#tradeStatistics`
- AC-22：`TradeRow.grossPnl`、`Summary#balanced` ｜ `BacktestEngineTest#theBooksBalanceForEveryKindOfTrade`、`#takeProfitLineFillsAtTheLine`（30,099.94 的例子）、`BacktestServiceTest#reportHasSixSheets…`（每列帳平）
- AC-23：`BacktestReport` ｜ `BacktestServiceTest#reportHasSixSheetsWithNumericCellsAndBalancedBooks`
- AC-24：`SkipStats#balanced`、引擎每段期間的 info log ｜ `BacktestServiceTest#reportHasSixSheets…`、`BacktestEngineTest#openFillsComeFirstAndHoldingsLimitApplies`（log 有「檔數已滿 2」）
- AC-25：`BacktestReport#approximationNotes/#dataNotes/#closingNotes`、`BacktestService` 的說明 ｜ `BacktestServiceTest#reportHasSixSheets…`、`#shortHistoriesAre…`、`#earningsGapsAreListedWhenQueried`、`#calendarOutsideTheHolidayListIsNoted`
- AC-26：`BacktestService#settings` ｜ `BacktestServiceTest#missingSettingsFileUsesBuiltInDefaults`、`#priceTargetSourceIsNotBacktested`、`#reportHasSixSheets…`（設定檔位元組不變）
- AC-27：效能 ｜ `BacktestServiceTest#thirtySymbolsOverBothDefaultPeriodsWithinAMinute`（30 檔 × 2019-02-01～2026-12-01 兩段期間，實測約 6 秒）
- AC-28：所有新測試離線（假 Yahoo／Finnhub／等待器、`Clock.fixed`），`mvn test` 結束碼 0
- AC-29：TRADING_GUIDE §2.0、§2.8、§2.11、§8、§9；README「### 回測」

## 設計取捨

- **便宜區強度含「同日收盤賣出 −1」**：工作目錄裡（另一個進行中的改動，不是這次任務）`CheapZoneScheduler` 已經用 `CheapZone.strength(reading, inputs, sameDaySells)`，TRADING_GUIDE §2.9 也已寫好。規格寫「比照 CheapZoneScheduler」，所以 `MarketSignals` 也帶同一天的收盤賣出訊號（同一套 `breakout-days`、`ma-periods`）。如果那個改動最後不採用，把 `MarketSignals#afterClose` 改回 `CheapZone.strength(reading, inputs)` 即可。
- **AC-18 測試把第一組停利改成 10%**：期末那天收盤 40.00 時最高一定 ≥ 40.00，預設 3.5% 的停利線 38.6262 一定被碰到而賣掉，部位 P 留不到期末。測試其他數字（80 股、損益 +212.01、報酬率 7.10%、淨值含市值 3,200）都照 AC。
- **AC-13 第 4 點（現金 2,000）**：用手續費 0、每筆 15.5% 讓 6 檔後現金剛好 2,100，驗證「先出場、再觀察買點」：停損賣出後同一天的觀察買點成交，不會略過檔數已滿或現金不足。
- **「沒有財報資料」以日曆季判斷，判斷的是查詢日期所在的季**：成交日、出場判斷日、訊號日所在的季沒有資料時，財報將至、財報前出場、強度扣分都不算（即使下一季有資料）。季有沒有資料 = 那一季有沒有任何一筆財報。
- **財報查詢年份**依規格從抓取起日那一年（含暖身年份）到最後一年的隔年；暖身年份其實用不到，但照規格查，之後就有快取。第一次 30 檔約 9 分鐘。
- **重試的等待** = max(finnhub-retry-delay, finnhub-pause)，確保「每兩次呼叫之間至少間隔 finnhub-pause」。
- **期間中才上市的判斷**：第一根日 K 比抓取起日晚 7 天以上才列入說明（起日可能是週末或 2021 年以前不在清單的假日）。
- **日 K 沒有開盤價時用收盤**（Yahoo 偶爾缺 open；快取也保留空的 open）。正常資料不會發生。
- **報表直接用 POI 寫新檔**（`CREATE_NEW`），不用 `ExcelReportWriter`：回測報表每次新開、不累積，而且「設定」工作表有四段不同欄位的表格。數字格式沿用 `ExcelReportWriter.Type`。
- **`BacktestRunner` 有兩個建構子**：Spring 用的（`@Autowired`）在執行時才讀觀察清單；測試用的只注入 `Job`，驗證結束碼與最後一行 log。
- **`application-backtest.yml` 也覆蓋 `finnhub.api-key`、`telegram.token`、`telegram.chat-id` 為可空白**：主設定的 `${FINNHUB_API_KEY}` 沒有預設值，沒有金鑰時 Spring 會啟動失敗；規格要求沒有金鑰也照常跑。
- **每日簡報關掉後沒有其他 bean 依賴它**：唯一依賴 `DailyBriefingScheduler` 的是 `BriefingExportRunner`，只在 `stock.briefing.export-now=true` 時建立。
- 引擎的逐筆 log（略過、賣出、作廢）用 trace，每段期間每組跑完寫一行 info（各略過原因的次數），避免 5 年回測洗版。

## Finnhub 歷史財報實測（2026-12-02，免費方案，手動 curl，金鑰沒有印出）

- 查詢 `/calendar/earnings?from=<年>-01-01&to=<年>-12-31&symbol=<代號>`，每次 HTTP 200。
- AAPL、NKE 2017、2019～2025 各年：全部回 `{"earningsCalendar":[]}`。
- AAPL 2025-10-01～2025-12-31：空。AAPL 2026 全年：只回 2026-11-02（amc）一筆。
- MSFT 2026 全年：空（10 月下旬那次已經查不到）。NVDA 2026：只有 2026-11-17。NKE 2026：只有未來的 2026-12-16。
- 查到未來：AAPL 2026-09-01～2027-03-31 回 2027-01-27（hour 空白）與 2026-11-02。
- **結論**：免費方案只拿得到大約最近一個月（約 2026-11 起）以及未來的財報，2021～2025 幾乎拿不到。
  回測照規格把這些季列為「沒有財報資料」，財報將至／財報前出場／強度財報扣分在這些季都不會發生。
  依 Q8(b)，要補歷史財報需另開需求找其他來源。TRADING_GUIDE §2.11「財報資料的限制」已寫明。

## 手動驗證（網路，不發 Telegram、不查 Finnhub）

- 用環境變數把 `BACKTEST_SYMBOLS_FILE`、`BACKTEST_CACHE_DIR`、`REPORT_DIR` 指到暫存資料夾，`mvn spring-boot:run -Dspring-boot.run.profiles=backtest`：
  AAPL、NKE、SPY 各抓 1 次 Yahoo，結束碼 0，最後一行 log 是 `Backtest report ready: <路徑>`，報表六個工作表都有資料。沒有 FINNHUB_API_KEY 時照常跑、說明有寫原因。
- 只放 SPY、用預設期間（2021-01-01～2025-12-31、2026-01-01～）再跑一次：「說明」沒有任何交易日曆與 SPY 日期不一致的列，表示 2021～2026 的休市日清單和 Yahoo 的 SPY 日 K 完全一致。

## 測試結果

`mvn test` 結束碼 0：298 / 298 通過（原有 226 個 + 新增 72 個）。

## 修正紀錄

（尚無）
