# 開發紀錄：帳本網頁：排除交易試算（如果沒有做這幾筆交易）

規格的待確認問題 Q1～Q5 照 SD 的建議做（使用者已確認）：Q1 做法 A（網頁記住被排除交易的內容，seq 變了照內容找回）、Q2 差額 ＝ 實際 − 試算、Q3 入金出金用 SD 建議的說明文字、Q4 SD 加的小畫面全部保留、Q5 受影響的股票 ＝ 有 BUY／SELL／DIVIDEND 被排除的股票。

## 改動檔案

### 主程式

- `src/main/java/idv/anlick/stock/service/ledger/LedgerApi.java`
  - 新增 `whatIf(Collection<Integer> exclude)`：讀**一次**快照（`database.read()`），實際與試算都從這份快照算；回應是 `GET /api/ledger` 的全部欄位（同一個 `build()`），最後加 `whatIf`。
  - `build()` 拆成「讀快照」和「用算好的結果組 JSON」兩段，`GET` 與試算共用後段，所以試算回應去掉 `whatIf` 就是 `GET` 的回應（鍵的順序也相同）；`missingPrices(result)` 抽成方法。
  - 試算：排除清單去重複、由小到大；在帳本裡的放 `excluded`，不在的放 `ignored`。快照的各表照抄，只有 Transactions 換成拿掉排除列的副本（順序不變），交給同一個 `calculate(data, live)`（`LedgerCalculator`，沒有新的計算）。`oversold` ＝ 試算的 `check` 是超賣、實際不是的 seq；`affected` 依股票清單的順序，列出有 BUY／SELL／DIVIDEND 被排除的股票（`ticker` 用股票清單的寫法、`excluded` 筆數、`oversold` 是否有因此超賣的賣出）；不在股票清單的股票不列。
  - 沒有新增欄位：排除清單只是這次呼叫的參數，不保存；不寫資料庫、不用 Telegram、`SignalLog`。
- `src/main/java/idv/anlick/stock/web/LedgerWebController.java`：新增 `POST /api/ledger/what-if`。內容沿用 `body()`（64 KB 上限、嚴格 JSON：重複的鍵、尾端多餘內容都是 400）；只能有 `exclude` 一個鍵、是陣列、每個元素是 1 以上、int 範圍內的整數（`3.0`、`"3"` 都不行），否則 400 `內容要是 {"exclude": [seq, …]}，seq 是 1 以上的整數`。資料庫的問題 503（同 `GET`），非預期的例外 503 `UNEXPECTED`（同 `GET`，`LedgerProblemLog` 只記一次、只有例外的類別）；成功時 `problems.succeeded` 照 `GET` 記恢復。
- `src/main/java/idv/anlick/stock/web/LocalOnlyFilter.java`：開放 `/api/ledger/what-if`，和寫入、匯出一樣只接受 POST（405 `Allow: POST`）、同源 `Origin`、`application/json`（`POSTS` 集合）；錯誤一樣是 JSON、`X-Frame-Options: DENY`。

### 網頁

- `reports/portfolio-now.html`（只在由主程式開啟（`http:`）時有作用；離線檢視走 `sheetView`，沒有任何試算的程式）
  - 狀態：`trial = { items, version, unstable }`，只在記憶體（沒有 `localStorage`、`sessionStorage`、網址參數）；`items` 是 `{ seq, content }`，`content` 是交易 13 個輸入欄的 JSON。
  - `reconcile()`：照規格第 3 節把排除清單對到一份帳本資料（同 seq 同內容照舊 → 內容相同、還沒被對應、seq 最接近的（一樣近取小的）→ 找不到就恢復計入）。在這個網頁修改被排除的交易後，那一筆是 `content: null`，用寫入回應的 seq，下一次拿到資料時換成新內容；刪除被排除的交易就從清單拿掉（`trialAfterSave`）。
  - `refresh()`：排除清單是空的送 `GET /api/ledger`，不是空的送 `POST /api/ledger/what-if`（`{ exclude }`）；回應的 `whatIf.excluded` 要等於「用這次回應的交易對過的排除清單」才顯示，對不上時：使用者又按了開關（`version` 變了）→ 馬上重送；帳本在送出之後被改過 → 最多再送 2 次，還是對不上就保留上一次的畫面、警告列「帳本正在變動，試算稍後更新」，下一次自動更新再試。試算請求 404（舊版主程式）→ 警告列「主程式還不支援排除交易試算：請重新啟動主程式」，畫面保留。顯示失敗時帳本資料與排除清單一起換回原本的（`showLedger`）。
  - Transactions：每列最前面「計入」勾選框（`aria-label`「計入 日期 類型 Ticker」）；排除的列變淡、刪除線（「計入」與操作欄除外）；因為排除才超賣的賣出在開關旁標「⚠ 試算超賣」（有說明的 title）。「日期」加進 Excel 式過濾（由舊到新）。表格上方：「顯示中的列全部排除」（不跳確認；顯示的列都已排除時停用）、「全部恢復計入」（沒有排除時停用）、「已排除 N 筆」、「⚠ 試算超賣 K 筆」。
  - 總覽：試算中時最上方是說明區塊（「試算中：已排除 N 筆交易」，等待時加「（更新中…）」、「全部恢復計入」、差額公式與入金出金兩行固定說明、超賣與沒有現價的提示）；總資產與八個數字改成實際／試算／差額三列（差額：金額 2 位小數、總報酬率是「個百分點」，正綠負紅，沒有現價時「—」）；「走勢」下加「走勢與每月資金流是實際的紀錄，不受排除影響」；持股兩張圖改用試算的持股，標題「持股（試算）」。
  - Holdings：試算中時上方是同一個說明區塊加「下表是試算的數字；「試算」欄標示有交易被排除的股票」，表格換成試算的持股與 `missingPrices`，最前面加「試算」欄（「排除 N 筆」，有超賣時加「、⚠ 超賣」），受影響的列有底色。
  - 沒有排除時：總覽、Holdings 和改版前輸出相同的 DOM（`overview()` 的原本排版、`apiTable` 的新參數不傳時不變）；Cash Flow、Performance、Daily Assets、Settings、現價不論有沒有排除都不變。
  - `apiTable()` 加第 6 個參數 `lead`（最前面一欄的表頭、class、內容與列的 class）；`apiHoldings()` 抽出來給實際與試算共用。

### 文件

- `TRADING_GUIDE.md` §2.13：過濾那一行加上 Transactions 的日期（由舊到新）；新增「#### 排除交易試算（如果沒有做這幾筆交易）」一節（怎麼用、總覽與 Holdings 看到什麼、差額的方向、入金出金、超賣、沒有現價、排除清單只在這個網頁、seq 重新編號時照內容找回、在別的分頁改過就恢復計入、在這個網頁修改／刪除、更新中、舊版主程式的訊息、不改帳本與訊號）；「只有本機的網頁能寫入」加一條：試算介面也是 POST JSON、檢查相同、只讀。§9、`README.md` 不變（沒有新參數）。換行維持 CRLF。

### 測試

- `src/test/java/idv/anlick/stock/web/LedgerWhatIfTest.java`（新增，15 個）：MockMvc ＋ `LocalOnlyFilter`、`Clock.fixed`、範例帳本（虛構的 AAA／BBB／CCC）。每一次試算請求前後比對「資料庫不變」（檔案位元組、`dump`、資料夾的檔案清單、備份資料夾）；log 檢查不含 `AAA`、`BBB`、`CCC`、`8707.849`、`9877.849`、`9828.449`。
- `src/test/java/idv/anlick/stock/web/LedgerEditSecurityTest.java`：加 `whatIfSecurity`（真的 Tomcat，原始 HTTP）。
- `src/test/java/idv/anlick/stock/web/LedgerApiCompareTest.java`：加 `whatIfCompare`（xlsx 模式、比對開著）。
- `src/test/java/idv/anlick/stock/task/PortfolioWebPageTest.java`：`method:` 允許第三處（試算的 `fetch`，固定是 POST JSON），至少 3 處；新增 `keepsNothingInWebStorage`。

## AC 對照

- AC-1：`LedgerApi#whatIf` ｜ 測試：`LedgerWhatIfTest#excludeBuy`
- AC-2：同上 ｜ 測試：`LedgerWhatIfTest#excludeSell`
- AC-3：同上 ｜ 測試：`LedgerWhatIfTest#excludeDepositAndWithdraw`（`[7]`、`[1]`，`whatIf.holdings` 每一欄和最上層相同）
- AC-4：同上 ｜ 測試：`LedgerWhatIfTest#otherTypes`（`[5]`、`[8, 9, 10]`）
- AC-5：`LedgerApi` 的 `oversold`、`affected` ｜ 測試：`LedgerWhatIfTest#oversold`（`[2]`、`[11]`，實際的 seq 4 `check` 仍是 null）、`#alreadyOversold`（用 `/api/ledger/edit` 加 `allowOversell` 的 seq 14；`[3]`、`[6]`）
- AC-6：`LedgerApi` 的清單處理 ｜ 測試：`LedgerWhatIfTest#listHandling`（`[4, 3, 3, 99]`）、`#emptyAndAll`（`[]`、`[1…13]`、`[99]`）
- AC-7：同一個 `missingPrices` 的算法套在試算結果 ｜ 測試：`LedgerWhatIfTest#missingPriceOnlyInTrial`
- AC-8：一次快照、共用 `build()`、沒有保存狀態的欄位 ｜ 測試：`LedgerWhatIfTest#sameSnapshotAndNoState`（去掉 `whatIf` 等於 `GET`、鍵順序、`whatIf` 最後、`GET` 沒有 `whatIf`、`GET` → 試算 → `GET` 相同、不產生 log）、`#resumedLog`（失敗後第一次成功記恢復）、`#usesTheSameCalculation`（實際與試算各算一次，試算的交易少了排除的列、順序不變）、`LedgerApiCompareTest#whatIfCompare`；AC-1～AC-7 每一次請求之後資料庫不變（每個測試的共用檢查）；既有 `LedgerApiTest`、`LedgerApiCompareTest`、`LedgerWebServerTest` 全部通過。
- AC-9：`LedgerWebController#whatIf`、`exclude()`、`body()` ｜ 測試：`LedgerWhatIfTest#badRequests`（表格的每一項，回應只有 `error`、資料庫不變）
- AC-10：`LocalOnlyFilter` ｜ 測試：`LedgerEditSecurityTest#whatIfSecurity`
- AC-11：`LedgerWebController#whatIf` 的錯誤處理 ｜ 測試：`LedgerWhatIfTest#databaseProblems`（不存在、`user_version` 5）、`#unexpected`（`calculate` 替身丟例外，連續兩次一行 WARN）
- AC-12：網頁 ｜ 測試：`PortfolioWebPageTest#onlyPostsToTheEditApi`、`#keepsNothingInWebStorage`、`#onlyFetchesTheLedgerApi`、`#browserBlocksAllConnections`（CSP 那一行沒有改）
- AC-13～AC-18：`reports/portfolio-now.html`（上面「網頁」各項）｜ 規格寫的是 QA 讀程式碼。開發時另外用暫時的驗證工具跑過（見「設計取捨」最後一段），每一項的數字與文字都和規格相同：
  - AC-13：日期過濾 13 個值由舊到新；勾 2026-01-12、2026-01-20 → 顯示 2 筆 → 全部排除 → 送出 `exclude [3, 4]`、「已排除 2 筆」、試算總資產 `$9,829`、差額 `+$48.60`；兩個按鈕的停用條件。
  - AC-14：說明區塊三行、總資產 `$9,878`（約 NT$316,091）／`$9,828`（約 NT$314,510）／`+$49.40`、八個數字的表格逐字相同；走勢的說明、走勢圖與每月資金流和沒有排除時相同；持股圖 AAA 520、總損益 AAA 304.5／BBB 20.559；排除 seq 7 的差額。
  - AC-15：超賣說明那一句、Holdings「排除 1 筆、⚠ 超賣」、seq 4「⚠ 試算超賣」且仍勾著、「⚠ 試算超賣 1 筆」；再關 seq 4 → 提示消失、`$9,580`。
  - AC-16：Holdings 的 BBB 10.5 股、20.02、21.00、220.50、15.86%，AAA 84.14%；「試算」欄與底色；沒有現價時「沒有現價」、說明區塊、總資產與差額「—」。
  - AC-17：30 秒自動更新仍送 `exclude [3]`；新的網頁全部計入只送 `GET`；別的分頁補記 2026-01-03 DEPOSIT 1 → `exclude [4]`、差額仍 `+$49.40`；這個網頁修改被排除那一筆的備註 → 仍排除，刪除 → 拿掉、回到一般畫面；別的分頁改股數 → 恢復計入；404 → 警告、畫面保留，「全部恢復計入」→ `GET`、警告消失；快速切換三個開關 → 最後的 `whatIf.excluded` 等於排除清單、等待時「（更新中…）」；另外驗證帳本一直在變時第 3 次請求後停下、警告列提醒，之後恢復。
  - AC-18：沒有排除時只送 `GET`；每個分頁的 DOM 和改版前的網頁（git HEAD）逐一比對，Transactions 以外完全相同；有排除時 Cash Flow、Performance、Daily Assets、Settings、現價和沒有排除時相同，記帳照常。
- AC-19：離線檢視不經過 `apiView()`／`shownWhatIf()`（`trialOn()` 要 `SERVED`），Transactions 用 `sheetView()`，所以沒有「計入」欄、按鈕與試算畫面 ｜ QA 讀程式碼。
- AC-20：`TRADING_GUIDE.md` §2.13（見上）｜ QA 讀文件。
- AC-21：`mvn test` 結束碼 0（見「測試結果」）；新測試放在 `src/test/java/idv/anlick/stock/web/`、`task/`。

## 設計取捨

- **實際與試算用同一次快照、同一個計算**：試算另外讀一次資料庫的話，兩次之間有人記帳就會對不上；所以 `whatIf()` 只讀一次，實際的部分直接走 `GET` 用的 `build()`。試算只把 Transactions 換成副本，其餘各表（設定、股票清單、`prices`、每日總資產…）原樣傳進同一個 `calculate()`，不另寫一套「排除後的算法」，也不改 `LedgerCalculator`。
- **超賣的判斷**：直接用計算結果的 `check`（試算是超賣、實際不是）。規格說實際就超賣的不列，所以用 seq 比對兩邊；試算副本保留原本的 seq，不用重新編號。
- **網頁怎麼確定畫面上的試算對應目前的開關**：不用取消請求（`AbortController`）或請求編號，而是看回應的 `whatIf.excluded` 是否等於「用這次回應的交易重新對過的排除清單」。這樣同時處理了「使用者在等待時又按了開關」和「送出之後帳本被改、seq 重新編號」兩種情況；兩者用 `version` 分開，帳本一直在變時最多重送 2 次，避免無限迴圈。
- **排除清單與畫面一起換**：`items` 只在 `showLedger()` 裡和 `state.api` 一起更新，所以「已排除 N 筆」、開關、`whatIf` 永遠對應同一份帳本資料；拿到對不上的回應時兩者都不換。
- **修改被排除的交易**：寫入回應帶有新的 seq，但沒有整列內容；所以先記 `content: null`，下一次讀到帳本時照 seq 採用新內容（規則 1），不必在網頁自己拼出改完的內容。
- **404 的處理**：舊版主程式沒有 `/api/ledger/what-if`；`LocalOnlyFilter` 對不認得的路徑回 404，網頁只在試算請求 404 時顯示「主程式還不支援…」，其他錯誤沿用原本的訊息。
- **沒有採用**：主程式記住排除清單（規格要求主程式不留狀態）；送整列內容給主程式比對（規格的介面只收 seq，比對放在網頁）；`localStorage`（規格要求重新整理就全部恢復）；超賣時自動把賣出也排除（規格要求照樣算進試算、由使用者決定）。
- **網頁的驗證方式**：規格的網頁 AC 是 QA 讀程式碼，`mvn test` 只檢查 `PortfolioWebPageTest`。開發時我另外在暫存資料夾（不在 repo、沒有提交、已不留在專案裡）用 GraalJS ＋ 假的 DOM 執行網頁的 script，`fetch` 接到 MockMvc（`LedgerWebController` ＋ `LocalOnlyFilter`，`LedgerTestDatabases.sample` 的虛構帳本、`Clock.fixed`），照 AC-13～AC-18 跑了 29 個步驟，全部和規格相同；也把改版前的網頁（git HEAD）放進同一套工具，比對沒有排除時每個分頁的 DOM。沒有啟動主程式或任何伺服器，沒有連 8001 埠、沒有碰真實的帳本。

## 測試結果

- 全部測試：`mvn -q -B test` 結束碼 0；這一次執行 83 個測試類別、**815 個測試全部通過**（失敗 0、錯誤 0、略過 0）。新增 18 個：`LedgerWhatIfTest` 15、`LedgerEditSecurityTest` 1、`LedgerApiCompareTest` 1、`PortfolioWebPageTest` 1。
- `grep -h "Tests run:" target/surefire-reports/*.txt` 的合計是 **818**：多出的 3 個是 `target/surefire-reports/` 裡留下的舊報告 `idv.anlick.stock.task.PortfolioPriceUpdateSchedulerTest.txt`（2026-12-03 產生；那個測試類別在帳本階段 4 已刪除，沒有 `mvn clean` 所以報告還在），不是這次跑的。照規定沒有執行 `mvn clean`，也沒有刪那個檔。
- 主程式的程式改了（`LedgerApi`、`LedgerWebController`、`LocalOnlyFilter`）：IntelliJ 裡的主程式要重新啟動才有試算介面；在那之前網頁重新整理就是新版，沒有排除時照常，打開開關會顯示「主程式還不支援排除交易試算：請重新啟動主程式」。

## 修正紀錄

（尚無）
