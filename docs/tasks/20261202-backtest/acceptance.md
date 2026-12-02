# 驗收：回測（backtest）

驗收依據：`spec.md`、`dev-notes.md`、`qa-report.md`（第 1 輪 PASS，298/298）。另外打開下列檔案確認實際改動：
`application-backtest.yml`、`backtest.bat`、`backtest.ps1`、`task/BacktestRunner`、`service/backtest/` 底下的 `BacktestService`、`BacktestEngine`、`MarketSignals`、`CandidateApprox`、`BarSeries`、`Period`、`EarningsBook`、`EarningsHistory`、`BuyAndHold`、`Summary`，以及 `api/TelegramApi`、`api/FinnhubApi#getEarnings`、`service/TradingCalendar`、`service/CheapZone`、`TRADING_GUIDE.md` §2.0／§2.8／§2.11／§8／§9、`README.md`「### 回測」。
測試抽查：`BacktestEngineTest`（AC-12、14、18、22 的金額）、`BuyAndHoldTest`（AC-19～21）、`MarketSignalsTest#changingTheFutureDoesNotChangeThePast`（AC-11）、`BacktestServiceTest#shortHistoriesAreSkippedPerPeriodAndCalendarGapsAreListed`（AC-8、10、17）。

## AC

- AC-1：✅ `application-backtest.yml` 有 web none、scheduling／paper-trading／briefing／telegram 都關、`run-now: true`，1.3 每個參數都是 `${BACKTEST_...:預設}`，預設值和規格相同。另外把 `finnhub.api-key`、`telegram.token`、`telegram.chat-id` 改成可以空白，這樣沒有金鑰也能啟動，符合 2.4。測試是 `BacktestRunnerTest#backtestProfileTurnsEverythingElseOff`。
- AC-2：✅ `TelegramApi#post` 在 `enabled=false` 時直接 return，只寫一行 debug log。HTTP 送出抽成 `send()`，由 `TelegramApiTest#disabledSendsNoHttpRequest` 計數。預設是 true，既有測試全過。
- AC-3：✅ `BacktestRunner#execute`：成功回 0，最後一行 log 是 `Backtest report ready: <絕對路徑>`；`BacktestException` 和其他例外回 1。「設定檔第一組有誤」、起日晚於迄日、所有代號都抓不到日 K 都會在寫報表之前丟例外。bat／ps1 的開頭訊息、綠字、紅字、`pause` 我讀過，符合 1.5。
- AC-4：✅ `reportFile` 用台北時間命名，同名時加 -2、-3，寫檔用 `CREATE_NEW`。`BacktestRunnerTest#onlyTheReportAndTheCacheAreAdded` 驗證既有檔案的位元組和修改時間都沒變。
- AC-5：✅ `capital()`、`period()`、`lastCompleteTradingDay()` 對照 `BacktestServiceTest` 的四個測試。迄日被截短時，`endNotes` 會寫進「說明」。
- AC-6、AC-7：✅ 抓取起日 needStart = 最早起日 − warmup。`BarCacheTest` 涵蓋：0 次請求、增量（起日 ≤ 11/15）、差 0.6% 重抓並寫 log、差 0.4% 合併、起日提早時重抓、抓不到時沿用快取或略過。
- AC-8：✅ 每段期間各自數 `countOnOrBefore(period.end()) < 50`，不足就略過並寫進說明。晚上市的代號列出第一根日期。等權重對照只用 active 代號，測試確認調參數期 3 檔、驗證期 4 檔。
- AC-9：✅ `EarningsHistory` 逐檔逐年查，每兩次呼叫之間用 sleeper 等 pause；失敗重試一次，重試的等待是 max(retry, pause)；兩次都失敗就不寫快取；早於今年的年份才寫快取。`FinnhubApi#getEarnings` 遇到非 200 回 empty，所以 429 確實會觸發重試。`EarningsBook` 以查詢日所在的季判斷有沒有資料，相鄰季合併成說明列。引擎的財報將至、財報前出場、強度扣分都經過 `EarningsBook`。
- AC-9A：✅ `BacktestRunner#scopes`：便宜區用 coreSymbols，收盤訊號用 `load().symbols()`，觀察買點用 `settingsSymbols()`。指定 symbols-file 時三種來源都用同一份清單。`MarketSignals` 依來源分別檢查。
- AC-10：✅ 2021–2025 的休市日、`FIRST_COVERED_YEAR`、`covers()` 上下限，QA 已逐項比對。日曆和 SPY 日 K 不一致時，兩個方向多出的日期都會列出。dev-notes 記載實際 SPY 2021–2026 和日曆完全一致。
- AC-11：✅ `BarSeries.window`／`windowBefore` 依 (D − 1 年, D]／(D − 1 年, D) 切資料。測試同時驗證三件事：≤ D 的訊號、交易、淨值完全相同；D 的訊號在下一個交易日成交；成交價是改過之後的開盤價。
- AC-12～AC-15：✅ 引擎順序：開盤待成交 → 出場（先判斷開盤，再判斷盤中，停損優先）→ 觀察買點 → 收盤淨值與排單。`exitReason` 和 `markTimeStopChecked` 重用 `PaperAccount`。AC-14 (a)～(i) 的金額（99.94、−213.41、−270.17、129.51、39.12）和 AC-12 的現金 27,012.01，測試都有 assert。
- AC-16：✅ `CandidateApprox` 依序判斷：開盤就突破 → 開盤就在回檔區 → 盤中突破 → 盤中回檔。開盤 ≤ MA50 不算回檔。強度用 `SignalStrength.score(BUY, 2, …, REGULAR)`，不看量。
- AC-17：✅ 回測程式完全不讀 `muted-symbols.txt`。`BacktestServiceTest` 在 muted 寫了 NKE，NKE 仍然有成交，「說明」也有不套用的說明。QA 說這條是「間接驗證」，實際上測試是直接驗證的。
- AC-18：✅ 期末持有列的計價、損益 +212.01、手續費 0、不算進交易筆數都符合。測試把第一組停利放寬到 10%，因為 AC-18 原本的情境在預設 3.5% 停利下不成立，這是規格的錯，不是實作問題。已在 spec 變更紀錄補記。
- AC-19～AC-21：✅ `BuyAndHold.fill`：股數 floor 到 4 位小數，現金不夠時每次減 0.0001 股。299.7601、29,976.01、35,971.22、749.4004、25,479.61，以及勝率、回撤、連虧，測試都有 assert。
- AC-22：✅ `Summary#balanced` 檢查 起始 + 已實現（未扣）+ 未實現（未扣）− 手續費 = 期末淨值，到 0.01 完全相等。對照組也成立：現金 = 起始 − 買進金額 − 手續費。30,099.94、104.80、4.86 的例子測試有 assert。
- AC-23～AC-26：✅ 報表六個工作表、數值儲存格、略過統計恆等式、說明第 1～9 項、設定檔不存在或含「portfolio.xlsx 價位」時的處理，都對應到 `BacktestServiceTest`。
- AC-27：✅ 30 檔 × 2019-02-01～2026-12-01 跑兩段期間約 6 秒（整個測試類別 16 秒），門檻是 ≤ 60 秒。
- AC-28：✅ 新測試全部用假的 Source／Sleeper 和 `Clock.fixed`。`service/backtest` 沒有引用 `TelegramApi`、`SignalLog`、`PaperTradingScheduler`。`mvn test` 298/298 通過，結束碼 0。
- AC-29（TRADING_GUIDE.md 同步）：✅ §2.0 和 §8 都補了「可以用 §2.11 回測，但有近似與選股偏差」；§2.8 加了兩列；新增 §2.11，涵蓋目的、怎麼跑、參數、怎麼算、近似、財報限制、讀報表、選股偏差與過度最佳化、快取；§8 的休市日改成 2021～2028，並加上回測的限制；§9 加了 `telegram.enabled`、`yahoo.history-endpoint`、`stock.backtest.*` 表和 `BACKTEST_*`。README 有「### 回測」。

## QA [建議] 的判斷

1. **便宜區強度帶「同日收盤賣出 −1」**（`MarketSignals#afterClose` 用 3 參數的 `CheapZone.strength`）：接受。規格 3.3 的原則是「比照 CheapZoneScheduler」，主程式在工作目錄裡已經是這個算法，回測和主程式一致才是規格的本意。
   - **提交時要注意**：3 參數的方法只存在於另一組還沒提交的改動（`CheapZone.java`）。本任務**不能單獨提交**，否則會編譯失敗。要嘛和「同日收盤賣出 −1」一起提交，要嘛等它提交之後再提交。
   - 如果那組改動最後撤回，要把 `MarketSignals#afterClose` 改回 2 參數版本，dev-notes 已寫明。
2. **`cache-dir` 在 §2.11／§9 寫成 `reports/backtest-cache`，yml 裡是絕對路徑**：不算缺陷。§9 原本的寫法就是這樣，例如 `stock.report.dir` 寫 `reports`，但 yml 是 `G:/ws_2026/stock/reports`。這是既有慣例，指的是同一個位置。
3. **Finnhub 免費方案拿不到 2021–2025 的財報**：屬於 Q8(b) 已接受的限制，§2.11 和 §8 都寫了。依 Q8(b)，如果要補歷史財報，另開需求找其他來源。要不要開，請使用者決定。在那之前，調參數期等於沒有財報相關的規則，結果會偏樂觀。
4. **`.gitignore` 的 `00-note.txt`**：不屬於本任務，不影響驗收。

## 其他備註（不影響驗收）

- 已經過完的年份，Finnhub 回空清單也會寫進快取。之後就算換成付費金鑰或其他來源，也要先刪掉 `reports/backtest-cache/earnings/` 才會重查。§2.11 有寫「刪掉快取資料夾就會全部重查」。
- 第一次執行會用約 9 分鐘逐年查財報，大部分年份都查回空的。這是規格要求的行為，之後重跑就有快取。

RESULT: ACCEPT
