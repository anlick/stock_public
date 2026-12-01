# 開發紀錄：模擬交易（paper trading）

## 改動檔案

**新增（main）**
- `src/main/java/idv/anlick/stock/service/TradingCalendar.java`：NYSE 交易日（2026–2028 休市日常數、`next` / `previous` / `onOrAfter` / `plusTradingDays`、`covers`）。
- `src/main/java/idv/anlick/stock/service/PaperGroup.java`：第一組 / 第二組。
- `src/main/java/idv/anlick/stock/service/PaperSettings.java`：一組的規則（record，BigDecimal 正規化後可直接 equals 比對）、內建預設值、停利線 / 停損線、訊息用的標籤。
- `src/main/java/idv/anlick/stock/service/PaperSettingsReader.java`：讀 `paper-trading-settings.xlsx`（依標題找欄、依項目找列、百分比數值 / 文字、> 1 視為錯誤、所有驗證、不認得的來源與多出的欄位警告）。
- `src/main/java/idv/anlick/stock/service/PaperAccount.java`：虛擬帳戶與純計算（成交前檢查與部位大小、買進 / 加碼 / 賣出、出場判斷與優先順序、時間停損日、財報出場日、冷卻、盤中淨值、每日淨值與回撤、從報表還原）。不做 I/O。
- `src/main/java/idv/anlick/stock/service/PaperTradingMessages.java`：🧪 買進 / 加碼 / 賣出 / 補算 / 收盤摘要訊息。
- `src/main/java/idv/anlick/stock/service/TradeSignalListener.java`：接收實際送出訊號的介面。
- `src/main/java/idv/anlick/stock/service/TrackedSymbolSource.java`：觀察清單外仍要更新 ATR / 財報日的代號來源。
- `src/main/java/idv/anlick/stock/task/PaperTradingReport.java`：`paper-trading.xlsx` 五個工作表的欄位、帳戶 → 列（每次全部重寫）、列 → 帳戶（還原）。
- `src/main/java/idv/anlick/stock/task/PaperTradingScheduler.java`：每一輪（設定、開戶、作廢 / 處理待成交、出場）、16:36 收盤（每日淨值、摘要）、訊號轉交入口、啟動還原與補算；`@ConditionalOnProperty(stock.paper-trading.enabled)`；所有狀態在同一把鎖下。

**修改（main）**
- `api/TelegramApi.java`：新增 `sendSilentMessage`（一律 `disable_notification: true`）；`post` 改成 package-private 方便測試。
- `api/YahooChartApi.java`：新增 `getFirstTrade` / `parseFirstTrade`（指定日期第一根有成交價的 1 分鐘 K，盤前優先，不算盤後），與 `getQuote` 共用快取。
- `service/ExcelReportWriter.java`：新增 `Type.DECIMAL4`（平均成本、線價 4 位小數）與靜態 `read(file, sheets)`（還原用）。
- `service/VolatilityService.java`：新增 `atrBefore(symbol, bars, date)`（補算時「當天簡報會顯示的 ATR」）。
- `task/SignalLog.java`：`record` 一開始就轉交給 `TradeSignalListener`（在 `stock.report.enabled` 判斷之前、不做同日去重；轉交失敗只記 log）；listener 用 `@Autowired(required = false)` setter 注入，原建構子不變。
- `task/PortfolioSheetReader.java`：新增 `readTotalAssetsUsd`（Dashboard 文字完全等於「總資產 (USD)」的儲存格正下方那一格，公式讀快取值；讀不到、非數值、≤ 0 丟 IOException）。
- `task/DailyBriefingScheduler.java`：`refreshData` 用「觀察清單 ∪ 模擬持倉」更新 ATR 與財報日（簡報的波動度仍只列觀察清單）；`TrackedSymbolSource` 用 setter 注入。
- `src/main/resources/application.yml`：新增 `stock.paper-trading.*`（規格 9 節）；`take-profit-atr` 註解改成「目前 1.5 ÷ 2 ≈ 0.75:1」，三個值不變。

**新增檔案**
- `paper-trading-settings.xlsx`（專案根目錄）：依規格 1 節產生的預設檔（工作表「設定」、含說明欄、百分比格式），不含個人資料，沒有被 `.gitignore` 排除。

**文件**
- `TRADING_GUIDE.md`：§1 時間表與靜音說明、§2.0、§2.8 報表表格、新增 §2.10、§7、§8、§9（新參數、`PAPER_TRADING_SETTINGS_FILE`、不用重啟清單）；需求 10 的 §9 三列與 §2.0、§2.1、§2.6、§2.9、§6 情境 D。
- `README.md`：§4「其他可選檔案」加 `paper-trading-settings.xlsx`，§5 環境變數加 `PAPER_TRADING_SETTINGS_FILE`。

**測試**
- 新增：`service/TradingCalendarTest`、`service/PaperSettingsReaderTest`、`service/PaperAccountTest`、`service/PaperTradingMessagesTest`、`task/PaperTradingFixture`（共用測試環境，不是測試類別）、`task/PaperTradingSchedulerTest`、`task/PaperTradingRestartTest`。
- 修改：`api/YahooChartApiTest`、`api/TelegramApiTest`、`task/PortfolioSheetReaderTest`、`task/SignalLogTest`、`task/CheapZoneSchedulerTest`、`task/DailyBriefingSchedulerTest`。

## AC 對照

- AC-1：`PaperSettingsReader.parse` / `PaperSettings.defaults` ｜ 測試：`PaperSettingsReaderTest#parsesTheDefaultTable`、`#percentAsNumberOrTextGivesTheSameValue`、`#projectDefaultFileMatchesTheBuiltInDefaults`、`#rowsCanBeReorderedAndTheFirstSheetIsUsedWithoutASettingsSheet`
- AC-2：`PaperTradingScheduler.reloadSettings`（缺檔 → 預設值、警告一次、不建立檔案） ｜ 測試：`PaperTradingSchedulerTest#missingSettingsFileUsesBuiltInDefaultsAndIsNotCreated`
- AC-3：`reloadSettings` 快照 + `checkExits` 用目前設定算線 ｜ 測試：`PaperTradingSchedulerTest#settingsChangeAppliesToHeldPositionsFromTheNextRound`
- AC-4：`PaperSettingsReader.parseGroup` 驗證、`reloadSettings` 沿用上一版、`settingsWarnings` ｜ 測試：`PaperSettingsReaderTest#bothTakeProfitFieldsMakeOnlyThatGroupInvalid`、`#percentNumberAboveOneIsAnInputError`、`#validatesEveryRule`、`#unknownSourcesAreSkippedWithAWarningAndExtraColumnsIgnored`、`#missingHeaderMakesBothGroupsInvalid`、`PaperTradingSchedulerTest#invalidGroupKeepsItsPreviousSettingsAndIsFlaggedInTheSummary`
- AC-5：`PortfolioSheetReader.readTotalAssetsUsd`、`PaperTradingScheduler.openAccount` ｜ 測試：`PortfolioSheetReaderTest#readsTheUsdTotalAssetsBelowTheExactLabel`、`PaperTradingSchedulerTest#opensWithTheUsdTotalAssetsAndNeverRereadsTheDashboard`
- AC-6：同上（讀不到不開戶、警告一次、訊號不處理） ｜ 測試：`PortfolioSheetReaderTest#failsWhenTheUsdTotalCannotBeRead`、`PaperTradingSchedulerTest#withoutADashboardNothingHappensUntilItCanBeRead`、`#readsNothingBeforeOpeningExceptTheDashboard`
- AC-7：`SignalLog.record` 轉交、`PaperTradingScheduler.candidateGroups` ｜ 測試：`PaperTradingSchedulerTest#onlyConfiguredSourcesWithEnoughStrengthAreCandidates`（a～e）、`CheapZoneSchedulerTest#onlySentSignalsReachPaperTrading`（f）、`SignalLogTest#forwardsSentSignalsEvenWhenReportsAreDisabled`（report.enabled=false）
- AC-8：`PaperAccount.decide` / `buy`、`PaperSettings` 線 ｜ 測試：`PaperAccountTest#newPositionSizeFeeAndLines`、`PaperTradingSchedulerTest#intradaySignalFillsBothGroupsAndWritesEverySheet`
- AC-9：`onSignals` 排入待成交、`processPending`、`YahooChartApi.parseFirstTrade` ｜ 測試：`YahooChartApiTest#firstTradeOfTheDayIsTheFirstPreMarketBarWithAPrice`、`PaperTradingSchedulerTest#closeSignalIsQueuedAndFilledAtTheFirstTradeOfTheNextTradingDay`、`#queuedOrderProcessedLateStillUsesTheFirstTradeOfTheDay`、`#postMarketSignalBeforeAHolidayFillsAfterIt`、`TradingCalendarTest#nextAndPreviousSkipWeekendsAndHolidays`
- AC-10：`parseFirstTrade`、`processPending`（盤前沒成交先等） ｜ 測試：`YahooChartApiTest#withoutPreMarketTradesTheFirstRegularBarIsUsed`、`#postMarketTradesAreNotTheFirstTrade`、`PaperTradingSchedulerTest#withoutPreMarketTradesTheOrderWaitsForTheFirstRegularBar`
- AC-11：`voidExpired` ｜ 測試：`PaperTradingRestartTest#ordersWhoseFillDateHasPassedAreVoided`
- AC-12：`onSignals`（盤前比照盤中） ｜ 測試：`PaperAccountTest#preMarketPriceSizing`、`PaperTradingSchedulerTest#preMarketSignalFillsImmediatelyAtTheSignalPrice`
- AC-13：`PaperAccount.decide` / `buy`（加碼） ｜ 測試：`PaperAccountTest#addOnUsesTheSingleNameCapAndOnlyOnce`、`PaperTradingSchedulerTest#addOnOnALaterDayAndOnlyOnce`
- AC-14：`decide`（已達上限不標記已加碼） ｜ 測試：`PaperAccountTest#atLimitDoesNotUseTheAddOn`
- AC-15：`decide`（檔數已滿、加碼不占檔數） ｜ 測試：`PaperAccountTest#maxHoldingsBlocksNewNamesButNotAddOns`
- AC-16：`decide`（現金不足） ｜ 測試：`PaperAccountTest#notEnoughCashIsSkippedInsteadOfBuyingFewerShares`
- AC-17：`decide`（股數為 0） ｜ 測試：`PaperAccountTest#zeroSharesIsSkipped`
- AC-18：`PaperAccount.inCooldown`、`TradingCalendar.plusTradingDays` ｜ 測試：`PaperAccountTest#cooldownCountsTradingDays`、`TradingCalendarTest#onOrAfterRollsForwardAndPlusTradingDaysCountsTradingDays`
- AC-19：`decide`（財報）、`nextEarningsOnOrAfter` ｜ 測試：`PaperAccountTest#earningsWithinNDaysOfTheFillDateBlocksTheBuy`、`PaperTradingSchedulerTest#skippedSignalsAreOnlyLoggedAndCountedInTheSummary`
- AC-20：`PaperAccount.boughtOn` ｜ 測試：`PaperAccountTest#secondBuyOnTheSameDayIsSkippedAndAtrIsRequiredOnlyForAtrGroups`、`PaperTradingSchedulerTest#sameDayBuyIsSkippedAndAddOnWaitsForTheNextTradingDay`
- AC-21：每組各自 `decide` ｜ 測試：`PaperAccountTest#secondBuyOnTheSameDayIsSkippedAndAtrIsRequiredOnlyForAtrGroups`、`PaperTradingSchedulerTest#groupsDecideIndependently`
- AC-22：`Pending.ORDER`、`processPending` ｜ 測試：`PaperTradingSchedulerTest#queuedOrdersAreFilledBySignalTimeThenStrengthThenSymbol`
- AC-23：`PaperAccount.exitReason` ｜ 測試：`PaperAccountTest#takeProfitAndStopBoundaries`、`PaperTradingSchedulerTest#onlyRegularSessionQuotesTriggerExits`
- AC-24：`checkExits`（只看盤中報價） ｜ 測試：`PaperTradingSchedulerTest#onlyRegularSessionQuotesTriggerExits`
- AC-25：`PaperAccount.sell` ｜ 測試：`PaperAccountTest#sellComputesRealizedProfitReturnAndHoldingDays`、`PaperTradingSchedulerTest#takeProfitSellComputesTheRealizedResult`
- AC-26：`timeStopDate` / `timeStopDue`、`markTimeStopChecked` ｜ 測試：`PaperAccountTest#timeStopChecksOnceOnTheCheckDate`、`PaperTradingSchedulerTest#timeStopIsCheckedOnceOnTheCheckDate`
- AC-27：`earningsExitDate` / `published` / `nextUnpublished` ｜ 測試：`PaperAccountTest#earningsExitDateDependsOnTheReportingHour`、`PaperTradingSchedulerTest#sellsBeforeEarnings`、`TradingCalendarTest#nextAndPreviousSkipWeekendsAndHolidays`
- AC-28：`exitReason` 的判斷順序 ｜ 測試：`PaperAccountTest#stopWinsOverEveryOtherReason`、`PaperTradingSchedulerTest#stopWinsWhenTheTimeStopIsDueToo`
- AC-29：`onSignals` 只收 🟢；排程不讀靜音清單 ｜ 測試：`PaperTradingSchedulerTest#sellSignalsDoNotTouchPaperPositions`
- AC-30：`PaperTradingReport.read`、`PaperAccount.restore` ｜ 測試：`PaperTradingRestartTest#restartRestoresTheWholeAccount`
- AC-31：`PaperTradingScheduler.backfill` ｜ 測試：`PaperTradingRestartTest#backfillsATakeProfitHitWhileTheProgramWasOff`（另 `#backfillUsesEachDaysAtrForAtrLines` 驗 ×ATR 每天的 ATR）
- AC-32：`backfill`（兩條都碰到記停損） ｜ 測試：`PaperTradingRestartTest#backfillRecordsTheStopWhenBothLinesWereHit`、`PaperAccountTest#stopAtTheLinePriceWhenBothLinesAreHit`
- AC-33：`backfill`（最後買進日以前不檢查） ｜ 測試：`PaperTradingRestartTest#theDayOfTheLastBuyIsNotBackfilled`
- AC-34：`voidExpired`；關機期間沒有訊號自然不成交 ｜ 測試：`PaperTradingRestartTest#ordersWhoseFillDateHasPassedAreVoided`
- AC-35：`backfill` → `closeDay(..., "補寫")`，不發摘要 ｜ 測試：`PaperTradingRestartTest#backfillsATakeProfitHitWhileTheProgramWasOff`
- AC-36：`PaperTradingReport` 欄位 ｜ 測試：`PaperTradingSchedulerTest#intradaySignalFillsBothGroupsAndWritesEverySheet`
- AC-37：`afterClose` → `closeDay` ｜ 測試：`PaperTradingSchedulerTest#afterCloseUpdatesHoldingsWritesDailyNavAndSendsTheSummary`、`PaperAccountTest#closeDayReplacesTheSameDayAndCountsTodaysTrades`
- AC-38：`PaperAccount.closeDay` ｜ 測試：`PaperAccountTest#dailyNavReturnsAndDrawdowns`
- AC-39：`writeReport`（每次重寫全部）+ `ExcelReportWriter` 備用檔、`newestReport` ｜ 測試：`PaperTradingRestartTest#lockedReportFallsBackToDatedCopiesWithTheFullHistory`（只在 Windows 跑，和既有 `ExcelReportWriterTest` 相同）
- AC-40：`afterClose` 休市日不做 ｜ 測試：`PaperTradingSchedulerTest#holidayAfterCloseWritesNothing`、`TradingCalendarTest#holidaysAndWeekendsAreNotTradingDaysButEarlyClosesAre`
- AC-41：`PaperTradingMessages.buy` / `sell` ｜ 測試：`PaperTradingMessagesTest#buyMessageForBothGroups`、`#addOnMessageShowsTheNewPosition`、`#sellMessage`、`#backfilledSellHasAnExtraLine`、`PaperTradingSchedulerTest#intradaySignalFillsBothGroupsAndWritesEverySheet`、`#addOnOnALaterDayAndOnlyOnce`、`#takeProfitSellComputesTheRealizedResult`
- AC-42：`TelegramApi.sendSilentMessage`；排程不依賴 `SignalLog`、不建 `TradeSignal` ｜ 測試：`TelegramApiTest#paperTradingMessagesAreAlwaysSilent`、`PaperTradingMessagesTest`（每則都檢查沒有 🟢 / 🔴 訊號行）、`PaperTradingSchedulerTest#intradaySignalFillsBothGroupsAndWritesEverySheet`（沒有 signal-log.xlsx、`PaperTradingFixture.messages()` 驗證從未呼叫 `sendMessage`）
- AC-43：`PaperTradingMessages.summary`、`afterClose` ｜ 測試：`PaperTradingMessagesTest#dailySummaryListsBothGroups`、`#summaryWithoutTradesOrPositions`、`PaperTradingSchedulerTest#afterCloseUpdatesHoldingsWritesDailyNavAndSendsTheSummary`、`#summaryIsSentEvenWithoutTradesOrPositions`、`#skippedSignalsAreOnlyLoggedAndCountedInTheSummary`
- AC-44：`tryBuy` 略過只寫 log、`countSkip` ｜ 測試：`PaperTradingSchedulerTest#skippedSignalsAreOnlyLoggedAndCountedInTheSummary`
- AC-45：`trackedSymbols`、`DailyBriefingScheduler.refreshData`、`poll` 的 `volatilityService.ensure` 與 Yahoo 報價 ｜ 測試：`PaperTradingSchedulerTest#heldSymbolsStayTrackedUntilSold`、`DailyBriefingSchedulerTest#refreshesPaperTradingPositionsOutsideTheWatchlist`
- AC-46：`@ConditionalOnProperty(stock.paper-trading.enabled)` ｜ 測試：`PaperTradingSchedulerTest#disabledMeansNoBeanSoNothingIsReadWrittenOrSent`；既有 140 個測試全過
- AC-47：所有新測試都離線（字串 JSON / POI 產生的假檔、Mockito 假 Yahoo / ATR / 財報 / Telegram，時間用 `PaperTradingFixture.SteppingClock`，每一步都是一個 `Clock.fixed`）；`mvn test` 結束碼 0
- AC-48：`TRADING_GUIDE.md` §1、§2.0、§2.8、§2.10（新）、§7、§8、§9 ｜ 人工檢查
- AC-49：`TRADING_GUIDE.md` §9 三列（stop-atr 2、take-profit-atr 1.5、min-conditions 1，意思與何時調整欄改寫）｜ 人工檢查
- AC-50：§2.0（98.00）、§2.1（符合任一條）、§2.6（停損範例 ATR 3.00、提醒表 2 × ATR / 1.5 × ATR / 0.75:1、觀察買點 135.00、參考停損 2 × ATR）、§2.9（標題、說明、推播範例、便宜價第 1 個）、§6 情境 D（135、163）｜ 檢查方式：`grep -n "1.5×ATR\|1.5 × ATR\|3 × ATR\|3×8\|至少符合 2 條\|至少符合兩條\|第 2 個\|2:1" TRADING_GUIDE.md` 只剩 §2.6 持股停利提醒的「+ 1.5 × ATR」（就是新預設值，規格要求的寫法）與 §2.10 模擬交易訊息格式「+1.5×ATR」（模擬交易第二組，不是這三個參數）
- AC-51：`application.yml` 三個值不變、只改 take-profit-atr 註解；`@Value` 預設值與 `CheapZone.Rules.DEFAULT` 沒動 ｜ 既有測試全過

## 設計取捨

- **轉交點選 `SignalLog.record`**：所有訊號來源都已經呼叫它，而且被靜音的訊號在呼叫前就被濾掉，等於「實際送出」。轉交放在 `stock.report.enabled` 判斷之前；用 `TradeSignalListener` 介面 + `@Autowired(required = false)` setter，`SignalLog` 不依賴模擬交易，原建構子與既有測試不用改，`enabled=false` 時沒有 bean、什麼都不做。
- **待成交不分組**：規格的「待成交」工作表沒有組別欄，所以待成交是一筆訊號一列，成交時兩組各自用「當時的設定」判斷是不是候選（來源、最低強度）再做 3.3 的檢查。排入時只要至少一組是候選就排入。設定在排入與成交之間沒變時，結果和「排入時決定」相同。
- **待成交的處理順序**：開盤前，順序在前的那筆還沒有盤前成交時先停下來等（後面的也不處理），保證 AC-22 的順序；09:30 以後還沒有成交的先跳過、下一輪再試，避免一檔停牌卡住整天。
- **交易明細的「時間」用處理當下的時間**，不用第一根 1 分鐘 K 的時間：交易明細的時間才會依處理順序遞增。成交價仍是第一根 K 的價格（TRADING_GUIDE §2.10 有寫）。
- **盤中淨值的價格順序**：Yahoo 最新成交（任何時段）→ 取不到時，當天才買進的用成交價 → 前一交易日收盤（`VolatilityStats.lastClose`）→ 平均成本。把「當天才買進的用成交價」解讀成取不到報價時的備案，否則當天買進的部位整天都會用進場價估值。
- **還原**：目前持倉工作表依規格沒有「最後買進日、首次買進訊號的時段 / 時間 / 訊號價」欄，所以從交易明細找這一組這一檔最近的買進 / 加碼列補回；現金 = 這一組最後一筆交易的現金餘額；最高淨值與最大回撤直接從每日淨值的上一列推（`closeDay` 一律用「日期之前的上一列」計算，所以同一天重算、補寫後再由 16:36 取代都一致）。報表存在卻讀不到時**不開新帳戶**（否則會蓋掉帳戶歷史），每一輪重試。
- **補算用目前的設定算線**：關機期間設定檔改過幾次無從得知，用重開時的有效設定；×ATR 的線用 `VolatilityService.atrBefore`（只用那一天之前的日 K），等於當天簡報的 ATR。
- **設定快照比對**：`PaperSettings` 建構時把 BigDecimal 去掉尾端 0，從設定檔、從報表讀回的同一份設定才會 equals，沒變的輪次不會新增快照。
- **「⚠️ 設定檔…沿用 MM/dd 的設定」的日期**：往回找快照，取這一組有效設定從哪一份快照起就沒變過的那個日期；沒有快照時寫「沿用內建預設值」（開戶後一定有快照，實際不會出現）。
- **摘要每檔持倉的百分比 = 收盤 ÷ 均價 − 1**（和規格 7.3 範例的數字一致）；目前持倉工作表的「報酬率」= 未實現損益 ÷ 部位成本（含手續費，和已實現報酬率同一個算法）。
- **剛好是 0 的百分比、金額不帶正負號**（`0.00%`、`$0.00`），其他都帶。略過原因依 3.3 的檢查順序列出。
- **觀察清單外的模擬持倉**：`DailyBriefingScheduler` 用聯集更新 ATR 與財報日，簡報的波動度仍只列觀察清單；但財報清單、相關性、時段摘要的財報附註是用整個快取算的，可能也會列出它（只在使用者把持有中的代號從清單移除時才會發生，TRADING_GUIDE §2.10 有寫）。另外每一輪對持倉代號呼叫 `VolatilityService.ensure`，啟動或新開部位時缺 ATR 會補抓。
- **休市日清單是程式常數**（`TradingCalendar`），不放設定：規格允許二選一，常數比較不會被改壞；超過 2028 年 log 提醒，TRADING_GUIDE §8 註明每年更新。
- **預設設定檔**用 openpyxl 依規格表產生（百分比欄設百分比格式、說明欄照規格），`PaperSettingsReaderTest#projectDefaultFileMatchesTheBuiltInDefaults` 驗證它等於內建預設值。
- **測試時鐘**：`PaperTradingFixture.SteppingClock` 每一步都換成一個新的 `Clock.fixed`，讓同一個排程物件可以模擬跨好幾天的流程（記憶體狀態不中斷）。

## 測試結果

223 / 223 通過（原有 140 個 + 新增 83 個），`mvn -q -B test` 結束碼 0。

註：`CLAUDE.md`「建置與測試」寫的是約 136 個；開工前實際是 140 個，現在是 223 個。CLAUDE.md 沒有改，交給使用者決定要不要更新。

## 修正紀錄

（尚無）
