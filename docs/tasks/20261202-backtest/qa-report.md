# QA 報告：回測（backtest）

## 第 1 輪（PASS）

### AC 檢查
這輪我跑了完整測試，也讀了 `spec.md`、`dev-notes.md`、`application-backtest.yml`、`backtest.ps1`、`backtest.bat`、`TradingCalendar` 和 `git status`。我沒有逐一展開每個測試的 assert，AC-2 到 AC-28 是依 dev-notes 的對照表加抽查判定。

- AC-1：PASS｜`application-backtest.yml` 含 web-application-type none、scheduling、paper-trading、briefing 皆 false，`telegram.enabled: false`、`run-now: true`，BACKTEST_* 預設值與 1.3 相同。測試是 `BacktestRunnerTest#backtestProfileTurnsEverythingElseOff`。
- AC-2：PASS｜`TelegramApiTest#disabledSendsNoHttpRequest`，既有 TelegramApiTest 全過。
- AC-3：PASS｜`BacktestRunnerTest#successLogsTheReportPathLastAndReturnsZero`、`#failuresReturnOne`、`#scriptsShowTheResultAndPause`、`BacktestServiceTest#invalidFirstGroupStopsBeforeAnyReport`。我讀了 `backtest.ps1` 和 `backtest.bat`：開頭訊息、綠字「完成：路徑」、紅字「失敗（結束碼 N），請看上面的錯誤訊息。」、bat 最後 `pause` 都符合 1.5。
- AC-4：PASS｜`BacktestRunnerTest#onlyTheReportAndTheCacheAreAdded`、`BacktestServiceTest#fileNameUsesTaipeiTimeAndNeverOverwrites`。
- AC-5：PASS｜`BacktestServiceTest` 的 `#initialCapitalAppliesToAllFourRows`、`#periodsStartOnTheFirstTradingDayAndEndNoLaterThanTheLastCompleteDay`、`#lastCompleteTradingDayDependsOnTheClock`。
- AC-6：PASS｜`BacktestServiceTest#thirtySymbolsOverBothDefaultPeriodsWithinAMinute`、`BarCacheTest#firstRunDownloadsFromTheWarmupStartAndDropsTheUnfinishedDay`。
- AC-7：PASS｜`BarCacheTest`，涵蓋 0 次請求、增量、0.6% 重抓與 log、0.4% 合併、起日提早重抓、失敗沿用或略過。
- AC-8：PASS｜`BacktestServiceTest#shortHistoriesAreSkippedPerPeriodAndCalendarGapsAreListed`、`BuyAndHoldTest#equalWeightKeepsUnusedAllocationAsCashUntilTheFirstBar`。
- AC-9：PASS｜`EarningsHistoryTest`、`BacktestEngineTest#fillsWithinFourteenDaysOfEarningsAreSkipped`、`#earningsExitAtTheOpenBeforePreMarketReportsOrOnTheDayOfAfterCloseReports`、`#quartersWithoutEarningsDataNeverSkipOrExitForEarnings`、`BacktestServiceTest#withoutApiKeyFinnhubIsNeverCalled`。
- AC-9A：PASS｜`BacktestRunnerTest#eachSourceUsesTheSameSymbolsAsTheMainProgram`、`MarketSignalsTest#eachSourceOnlyChecksItsOwnSymbols`。
- AC-10：PASS｜`TradingCalendarTest#coversTwentyTwentyOneToTwentyFiveForBacktests`。`TradingCalendar.java` 的 2021–2025 休市日與規格逐項一致，`FIRST_COVERED_YEAR = 2021`，`covers()` 同時檢查上下限。
- AC-11：PASS｜`MarketSignalsTest#changingTheFutureDoesNotChangeThePast`。
- AC-12：PASS｜`BacktestEngineTest#closeSignalsFillAtTheNextTradingDaysOpen`、`#goodFridayIsSkippedWhenFilling`、`#weakSignalsAndOtherSourcesAreCounted`、`#missingBarOnTheFillDayVoidsTheOrder`。
- AC-13：PASS｜`BacktestEngineTest#openFillsComeFirstAndHoldingsLimitApplies`、`#sameStrengthPendingOrdersGoBySymbol`、`#exitsAreProcessedBeforeCandidatesSoTheCashIsAvailable`。
- AC-14：PASS｜`BacktestEngineTest` 涵蓋 (a)～(i) 共 9 個測試。
- AC-15：PASS｜`BacktestEngineTest#timeStopAtTheOpenOfTheCheckDay`、`#notLosingOnTheCheckDayMarksTheTimeStopChecked`、`#stopBeatsTimeStopAtTheOpen`。
- AC-16：PASS｜`CandidateApproxTest`。
- AC-17：PASS｜`BacktestServiceTest#shortHistoriesAre…`。這條是間接驗證：`BacktestRunnerTest#onlyTheReportAndTheCacheAreAdded` 只確認既有檔案不變，沒有直接測「`muted-symbols.txt` 寫了 NKE 仍成交」。
- AC-18：PASS｜`BacktestEngineTest#positionsStillHeldAtThePeriodEndAreValuedAtTheClose`。測試把第一組停利改成 10%，原因在 dev-notes 有說明：預設停利線一定會被當天最高價碰到，部位 P 留不到期末。這個取捨合理。
- AC-19、AC-20：PASS｜`BuyAndHoldTest`。
- AC-21：PASS｜`BuyAndHoldTest#tradeStatistics`。
- AC-22：PASS｜`BacktestEngineTest#theBooksBalanceForEveryKindOfTrade`、`#takeProfitLineFillsAtTheLine`。
- AC-23、AC-24、AC-25、AC-26：PASS｜`BacktestServiceTest#reportHasSixSheetsWithNumericCellsAndBalancedBooks`、`#missingSettingsFileUsesBuiltInDefaults`、`#priceTargetSourceIsNotBacktested`、`#earningsGapsAreListedWhenQueried`、`#calendarOutsideTheHolidayListIsNoted`。
- AC-27：PASS｜`BacktestServiceTest#thirtySymbolsOverBothDefaultPeriodsWithinAMinute`。dev-notes 寫實測約 6 秒，surefire 報告的整個類別是 16.1 秒，仍遠低於 60 秒。
- AC-28：PASS｜新測試離線。我在 `service/backtest` 搜尋 `TelegramApi`、`SignalLog`、`PaperTradingScheduler`，沒有命中，回測計算程式沒有呼叫它們。
- AC-29：PASS｜`TRADING_GUIDE.md` 有 §2.11、§2.8 兩列、§9 的 `telegram.enabled`、`stock.backtest.*` 與 `BACKTEST_*` 環境變數。`README.md` 的「### 回測」我沒有逐行確認，只看了 dev-notes 的記載。

### 測試結果
`mvn -q -B test` 結束碼 0。surefire 報告加總 298 個測試、0 失敗、0 錯誤。新增的 `BacktestEngineTest` 25 個、`BacktestServiceTest` 15 個、`BacktestRunnerTest` 6 個都通過。

### 其他發現
- 沒有 [必修] 項目。
- [建議] 同日收盤賣出 −1 這組改動影響本任務。`MarketSignals#afterClose` 用的是 3 參數的 `CheapZone.strength(reading, inputs, sameDaySells)`，不是 spec 3.3 寫的 2 參數版本。dev-notes 已記錄，並說明如果那組改動不採用，要改回 2 參數版本。只有當天同時有收盤賣出訊號時，強度才會和 spec 不同，AC 的測試情境都沒碰到。那組改動若被撤回，回測要跟著改。
- [建議] 文件和 yml 的預設值不一致。`TRADING_GUIDE.md` §2.11 和 §9 把 `cache-dir` 預設寫成 `reports/backtest-cache`，`application-backtest.yml` 實際是絕對路徑 `G:/ws_2026/stock/reports/backtest-cache`。這個絕對路徑照 spec 1.3 寫，行為沒錯，但 AC-29 要求 §9 預設值和 yml 一致，文字上有出入。
- [建議] 真實 Finnhub 免費方案拿不到 2021–2025 的歷史財報（dev-notes 實測）。回測在這些季都不會有財報略過、財報前出場和強度扣分，報表因此偏樂觀。這是 Q8(b) 已接受的限制，§2.11 有寫。
- [建議] `.gitignore` 多了一行 `00-note.txt`，不在 dev-notes 的改動清單裡，推測屬於另一組未提交的改動。commit 前請確認是否要一起提交。
- 提交衛生：`git status` 沒有看到鎖檔、`reports/`、個人 xlsx 或 txt 被列為待提交的新檔。`backtest.ps1` 讀 `.env.local` 但不印出內容，沒有寫死金鑰。

RESULT: PASS
