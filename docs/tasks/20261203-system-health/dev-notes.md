# 開發紀錄：系統健康（報價中斷通知、請求總上限、log 寫入檔案）

## 改動檔案

- `src/main/java/idv/anlick/stock/service/QuoteOutageMonitor.java`（新增）：兩個來源各自的狀態、監控時段、停頓、門檻、三種訊息。
- `src/main/java/idv/anlick/stock/api/TimedHttp.java`（新增）：30 秒總上限，從 `TelegramApi.send` 抽出來共用。
- `src/main/java/idv/anlick/stock/api/YahooChartApi.java`、`FinnhubApi.java`：
  - 建構子最後多一個 `QuoteOutageMonitor`；HTTP 送出抽成 `send(HttpRequest)`（測試可替換）。
  - 每次請求結束呼叫 `requestEnded`，`getQuote` 另外呼叫 `quoteResult`。
  - 失敗的 log 改用 `TelegramQueue.reason`（有例外類別名稱）。Finnhub 另外用 `TokenMask` 遮蔽金鑰。
- `src/main/java/idv/anlick/stock/api/TelegramApi.java`：`send` 改用 `TimedHttp`，行為不變。
- `src/main/java/idv/anlick/stock/api/TelegramQueue.java`：所有段都送出後寫一行 INFO。
- `src/main/java/idv/anlick/stock/api/MessageSplitter.java`：`isBlank(char)` 改成套件可見。`TokenMask.java`：只改註解。
- `src/main/java/idv/anlick/stock/task/Scheduler.java`：`System.out.println` 改成 INFO。
- `application.yml`、`application-backtest.yml`、`application-briefing-export.yml`、`.gitignore`：需求 C、D 的設定。都只有新增行。
- `TRADING_GUIDE.md` §1、§2.0、§8、§9；`README.md` §5、§8。
- 新增測試：`service/QuoteOutageMonitorTest`（46）、`api/QuoteApiTest`（38）、`api/TelegramSentLogTest`（7）、`task/SchedulerLogTest`（2）、`config/LogFileSettingsTest`（5）。既有測試沒有修改。

## AC 對照

- AC-1：`QuoteOutageMonitor.State#addFailure`、`#reachedThreshold` ｜ 測試：`QuoteOutageMonitorTest#notifiesOnceAfterFiveMinutes`、`#needsFiveRounds`、`#slowTimeoutsCountByMinute`
- AC-2：`QuoteOutageMonitor#onSuccess` ｜ 測試：`#anySuccessStartsOver`、`#noRecoveryWithoutOutage`
- AC-3：`QuoteOutageMonitor#onFailure`、`#onSuccess` ｜ 測試：`#remindsAfterAnHourAndReportsRecovery`、`#aSecondOutageIsCountedFromScratch`
- AC-4：`QuoteOutageMonitor.State#touch` ｜ 測試：`#sleepBeforeTheNotice`、`#sleepAfterTheNotice`、`#recoveryRightAfterSleep`、`#dailyBarRequestsAreNotSleep`、`#sleepEndingWithADailyBarRequest`、`#idleLongerThanThreeMinutes`；經過 API：`QuoteApiTest#otherRequestsOnlyCountAsActivity`
- AC-5：`QuoteOutageMonitor#isMonitored` ｜ 測試：`#yahooOutsideMonitoredHours`、`#yahooStartsCountingAtFour`、`#finnhubOnlyDuringRegularSession`、`#recoveryOutsideMonitoredHours`
- AC-6：每個來源一個 `State` ｜ 測試：`#sourcesAreIndependent`
- AC-7：`YahooChartApi#getQuote`、`FinnhubApi#getQuote` ｜ 測試：`QuoteApiTest#failuresAreCounted`、`#successesEndTheOutage`、`#fixturesMeanWhatTheySay`、`#interruptionsAreIgnored`
- AC-8：`YahooChartApi#quoteReply` ｜ 測試：`QuoteApiTest#monitoringMakesNoExtraCalls`（true / false）、`#cacheHitsAreNotResults`
- AC-9：`QuoteOutageMonitor#outageMessage`、`#recoveryMessage` ｜ 測試：逐字內容在 `QuoteOutageMonitorTest#notifiesOnceAfterFiveMinutes`、`#sourcesAreIndependent`；靜音在 `QuoteApiTest#messagesFollowTheSilentSetting`；設定在 `QuoteOutageMonitorTest#settings`；沒有 `SignalLog`、模擬交易、`MuteList` 在 `#messagesAreNotSignals`（檢查類別的依賴，不是用 mock 驗證）
- AC-10：`QuoteOutageMonitor#update` ｜ 測試：`#concurrentFailuresNotifyOnce`、`#errorsNeverReachTheCaller`、`QuoteApiTest#brokenTelegramDoesNotAffectQuotes`
- AC-11：`TimedHttp#send` ｜ QA 手動。DEV 先跑過一次，見「測試結果」
- AC-12：設定檔 ｜ 測試：`LogFileSettingsTest` 全部（含合併後的環境設定，設了 `STOCK_LOG_FILE` 也是空字串）。「既有設定值不變」只抽查幾個值，其餘以 `git diff` 沒有刪除行確認
- AC-13：設定檔 ｜ QA 手動。DEV 先跑過一次，見「測試結果」
- AC-14：`Scheduler#checkAndNotify` ｜ 測試：`SchedulerLogTest#alertsAreLogged`、`#onlyTheDemoPrintsToTheConsole`
- AC-15：`TelegramQueue#drain`、`TelegramQueue.Message` ｜ 測試：`TelegramSentLogTest` 全部
- AC-16：`FinnhubApi#reason` ｜ 測試：`QuoteApiTest#finnhubKeyIsMasked`、`#failureLogsNameTheException`
- AC-17：見「測試結果」
- AC-18：`TRADING_GUIDE.md` §1、§2.0、§8、§9；`README.md` §5、§8

## 設計取捨

- **`getFirstTrade` 只算請求，不算報價結果**：規格的報價結果只有 `getQuote`。它和 `getQuote` 共用 45 秒快取，所以清單只有一檔、模擬交易又在等第一筆成交時，恢復通知可能晚幾分鐘。
- **端點格式錯誤不算失敗**：沒有送出 HTTP，照規格不是報價結果，只有 log。
- **Finnhub 的財報請求也算請求**，和 Yahoo 的日 K 一樣用來判斷停頓。
- **時間在鎖裡面取、訊息在鎖裡面送**：多個執行緒同時回報時，時間不會倒退，中斷與恢復的順序固定。`sendMessage` 只是進佇列，不會等待。
- **送出時出錯也算通知過**：避免每次失敗都重送。
- **已送出的 INFO 在移出佇列後才寫**：關閉時已經寫了「沒有送出」的 WARN，就不會再寫「已送出」。
- **200 字以 code point 計算**，emoji 不會切成半個。
- **`FinnhubApi` 的網址組合移進 try**：端點格式錯誤時回傳 empty，以前 `String.format` 的例外會丟給呼叫端。

## 測試結果

- **全部測試**：514 / 514 通過，結束碼 0（既有 416 + 新增 98）。測試前後 `logs/` 都不存在。之後只改了 `README.md` 的一句話與換行字元，沒有重跑。
- **30 秒上限**（127.0.0.1 假伺服器，只回標頭與部分內容）：Yahoo `getQuote`、`getDailyBars`、`getDailyBarsBetween`，Finnhub `getQuote`、`getEarnings` 都在 30.0 秒回傳空結果，log 有 `TimeoutException`，伺服器端看到連線被關閉。
- **log 檔**（假金鑰、假端點、關掉排程與 Telegram，檔案都指到暫存資料夾）：
  - 資料夾不存在 → 自動建立，主控台與檔案都有 log。檔案裡的中文與 emoji 用 UTF-8 讀得正確。
  - 磁碟機不存在、路徑是資料夾（存取被拒）→ 啟動時主控台有 logback 的 ERROR 與堆疊，程式照常啟動，只有主控台有 log。README §8 照這個結果寫。
  - `backtest`、`briefing-export` profile，設了 `STOCK_LOG_FILE` → 沒有建立任何 log 檔。兩者都因為測試用的空清單而以結束碼 1 結束，沒有跑完整流程。
- **沒有試的**：午夜與 10 MB 換檔、`.gz` 壓縮、30 天與 500 MB 清理（Spring Boot 內建）；資料夾沒有寫入權限的情況（README 列為同一種症狀，是推論）。

## 修正紀錄

（還沒有）
