# QA 報告：排除交易試算

## 第 1 輪（PASS）

### AC 檢查
- AC-1：PASS｜證據：`LedgerWhatIfTest#excludeBuy`。實作是 `LedgerApi.java` 的 `whatIf()` 私有方法，它用同一個 `calculate`。
- AC-2：PASS｜證據：`LedgerWhatIfTest#excludeSell`
- AC-3：PASS｜證據：`LedgerWhatIfTest#excludeDepositAndWithdraw`
- AC-4：PASS｜證據：`LedgerWhatIfTest#otherTypes`
- AC-5：PASS｜證據：`LedgerWhatIfTest#oversold`、`#alreadyOversold`。`oversold` 的判斷是「試算超賣且實際不是」。
- AC-6：PASS｜證據：`LedgerWhatIfTest#listHandling`、`#emptyAndAll`
- AC-7：PASS｜證據：`LedgerWhatIfTest#missingPriceOnlyInTrial`
- AC-8：PASS｜證據：
  - `#sameSnapshotAndNoState`、`#resumedLog`、`#usesTheSameCalculation`、`LedgerApiCompareTest#whatIfCompare`。
  - 讀程式碼：`whatIf()` 只呼叫一次 `database.read()`；`LedgerApi` 與 `LedgerWebController` 沒有新增保存排除清單的欄位；試算沒有用到 Telegram、`SignalLog`、寫入資料庫的方法。
- AC-9：PASS｜證據：`LedgerWhatIfTest#badRequests` 涵蓋表格全部項目，另加了額外格式。實作是 `LedgerWebController.exclude()`、`body()`，`exclude()` 檢查 `body.size()!=1`、`isIntegralNumber`、`canConvertToInt`、`>=1`。
- AC-10：PASS｜證據：`LedgerEditSecurityTest#whatIfSecurity`。`LocalOnlyFilter` 的 `POSTS` 與 `PATHS` 都含 `/api/ledger/what-if`。
- AC-11：PASS｜證據：`LedgerWhatIfTest#databaseProblems`、`#unexpected`
- AC-12：PASS｜證據：
  - `PortfolioWebPageTest#onlyPostsToTheEditApi`（第三處 `fetch('/api/ledger/what-if', { method: 'POST'` 與至少 3 處）、`#keepsNothingInWebStorage` 都通過。
  - CSP 那一行（`portfolio-now.html:7`）沒有出現在 diff 裡。
  - 網頁沒有新增 `localStorage`、`sessionStorage`、Cookie、網址參數；`indexedDB`（約第 1213 行）是原本離線檢視的，不在這次 diff。
- AC-13：PASS｜證據：讀程式碼 `portfolio-now.html`。
  - 開關在 `apiView('Transactions')` 的 `include` 欄：預設勾起來、帶 `aria-label` 與 `data-key='include:'+seq`，焦點靠 `data-key` 還原。
  - 排除的列有 CSS `tr.off td:not(.inc):not(.act)`，淡化加刪除線。
  - `FILTER_FIELDS.Transactions` 含 `date`，值照 `localeCompare numeric` 由舊到新。
  - `excludeRows(addable)` 只加顯示中且尚未排除的列。
  - `restoreAll` 清空清單，清單空了就改走 `GET`。
  - 兩個按鈕的停用條件正確。
  - 數字（`$9,829`、`+$48.60`）沒有真的畫出來驗；`dev-notes.md` 稱已用暫時工具驗過，由後端數字（`excludeBuy`、`listHandling`）與 `diffAmount`、`usd` 邏輯推得相同。
- AC-14：PASS｜證據：讀程式碼 `overview()`、`trialNote`、`diffAmount`/`diffPoints`/`diffUsdText`/`diffPointText`。
  - 三行（實際／試算／差額）都有文字標籤。
  - 總資產的台幣只在實際與試算顯示，差額不顯示。
  - 差額 0 顯示 `$0.00`，-0 也正確。
  - null 顯示「—」。
  - 只有總資產與四個有色的數字用 `tone` 上色。
  - 說明文字、走勢說明、「持股（試算）」、持股圖改用 `whatIf.holdings` 都與規格逐字相同。
- AC-15：PASS｜證據：讀程式碼。
  - `trialNote` 的超賣那句文字與規格相同，由 `oversold` 對 `a.transactions` 取 Ticker、日期、股數，依 seq 排序。
  - Holdings 的「排除 N 筆、⚠ 超賣」、Transactions 開關旁的「⚠ 試算超賣」（開關仍勾起來）、條件列「⚠ 試算超賣 K 筆」都有。
  - 後端數字由 `#oversold` 保證。
- AC-16：PASS｜證據：讀程式碼。
  - Holdings 用 `w.holdings`、`w.missingPrices`，「只顯示目前持有」看試算的股數，Ticker 過濾的值也來自試算的列（`tableBase[name]=held`）。
  - 「試算」欄與 `affected` 的底色都有，「下表是試算的數字…」那行也有。
  - 沒有現價時顯示「沒有現價」，說明區塊也有那一行。
- AC-17：PASS｜證據：讀程式碼 `reconcile()`、`refresh()`、`trialAfterSave()`、`showLedger()`。
  - 重新對應的三條規則（同 seq 同內容 → 最接近的相同內容、一樣近取小 → 找不到就拿掉）實作正確。
  - 回應的 `whatIf.excluded` 對不上時：使用者按開關造成的重送不限次數，帳本被改造成的最多重送 2 次，之後 `unstable` 並顯示警告；下一次對上就清除。
  - 404 會顯示「主程式還不支援…」並保留畫面；`restoreAll` 之後走 `GET`，警告消失。
  - 在這個網頁修改被排除的列時用寫入回應的 `seq`（`content:null`）；刪除就拿掉。
  - 排除清單因為對應不到而變空，會落到 `GET`（`exclude.length===0`）。
  - 處理「按下開關時正在讀取」的方式是 `pull()` 回傳同一個 Promise，加上回應與 `version` 比對重送，沒有明顯的競態。
- AC-18：PASS｜證據：讀程式碼。
  - 沒有排除時 `exclude.length==0` 只送 `GET`。
  - `overview()` 的 else 分支與原本的 DOM 結構相同。
  - `apiTable` 的 `lead` 參數沒傳時行為不變，Holdings 的 `mark` 在 `w` 為 null 時是 null。
  - Cash Flow、Performance、Daily Assets、Settings、現價的程式沒有改動（diff 沒碰）。
  - 這項沒有實際跑畫面。
- AC-19：PASS｜證據：`trialOn()`、`shownWhatIf()` 都要 `SERVED`，Transactions 的「計入」欄只在 `apiView` 裡；離線檢視走 `sheetView`，這部分沒有改動。
- AC-20：PASS｜證據：`TRADING_GUIDE.md` §2.13。
  - 日期過濾已改。
  - 新增「#### 排除交易試算」一節，位置在「看到什麼」之後、「怎麼記帳」之前，第 9 節列的每一項都有。
  - 「只有本機的網頁能寫入」加了試算介面一條。
  - 第 9 節與 `README.md` 沒有變動。
- AC-21：PASS｜證據：`mvn -q -B test` 結束碼 0；`grep -h "Tests run:" target/surefire-reports/*.txt` 合計 818 個，失敗 0、錯誤 0、略過 0。其中 3 個是留下的舊報告 `PortfolioPriceUpdateSchedulerTest.txt`，dev-notes 已說明。新測試放在 `src/test/java/idv/anlick/stock/web/`（`LedgerWhatIfTest` 15 個、`LedgerEditSecurityTest` 1 個、`LedgerApiCompareTest` 1 個）與 `task/`（`PortfolioWebPageTest` 1 個）。

### 測試結果
全部通過，結束碼 0，沒有失敗與錯誤。這次是我自己跑的，沒有執行 `mvn clean`。

### 其他發現
- 這次 diff 的檔案和 `dev-notes.md` 列出的完全相同，沒有漏列。
- 沒有提交不該提交的檔案：`git status` 只有 8 個已修改檔案，加上 `docs/tasks/20261206-what-if/` 與新測試。`reports/portfolio-now.html` 是被允許提交的例外。
- 測試離線、用 `Clock.fixed`；log 沒有 Ticker、金額（`assertNoSecrets` 檢查）。
- 沒有啟動任何程式，沒有連 8001 埠，沒有讀真實帳本。
- [必修] 無。
- [建議] 網頁部分（AC-13～AC-18）是讀程式碼，沒有在瀏覽器實際跑畫面（規格也說不用）。dev-notes 提到的暫時驗證工具（GraalJS 加假 DOM）不在 repo 裡，無法重現。合併後請使用者照 spec 的「合併後請使用者確認」用真實畫面看一次。
- [建議] 開關的焦點 `data-key` 是 `include:<seq>`。seq 重新編號後（例如另一個分頁補記），30 秒重畫時焦點會落到別的列，影響很小。
- [建議] `target/surefire-reports` 裡有舊測試留下的報告，會讓 `grep` 合計多 3 個（818 對 815）。dev-notes 已說明，不用處理。

RESULT: PASS
