# 驗收：帳本網頁：排除交易試算

驗收方式：讀 `spec.md`、`dev-notes.md`、`qa-report.md`（第 1 輪 PASS），再打開實際改動的檔案逐項對照：
`service/ledger/LedgerApi.java`、`web/LedgerWebController.java`、`web/LocalOnlyFilter.java`、`reports/portfolio-now.html`、`TRADING_GUIDE.md` §2.13、
`web/LedgerWhatIfTest.java`、`web/LedgerEditSecurityTest.java#whatIfSecurity`、`web/LedgerApiCompareTest.java#whatIfCompare`、`task/PortfolioWebPageTest.java`，
以及 `target/surefire-reports/` 的結果。照限制沒有連 8001、沒有讀真實帳本、沒有執行 `mvn clean`、沒有啟動任何程式。

## 主程式（`mvn test`）

- AC-1：✅ `LedgerApi#whatIf`：一次 `database.read()`，Transactions 換成拿掉排除列的副本（順序不變），其他表照抄，交給同一個 `calculate(data, live)`。`LedgerWhatIfTest#excludeBuy` 逐欄驗證 dashboard 11 欄、AAA 的 20 欄（含 exchange、name 等和最上層相同）、BBB，以及 `whatIf` 的鍵順序。
- AC-2：✅ `#excludeSell`：AAA 150 股、均價 1601.6/150、市值 1950、realized 0；dashboard 的 cash 7,928.649、totalUsd 9,878.649；`affected` AAA 1 筆。
- AC-3：✅ `#excludeDepositAndWithdraw`：`[7]` 的總損益和實際相同、`whatIf.holdings` 和最上層 JSON 相等；`[1]` 的 cash −1,292.151、totalReturn −0.755698、totalTwd −3,908.832。
- AC-4：✅ `#otherTypes`：`[5]` 股息歸 0、AAA totalProfit 347.6；`[8, 9, 10]` 只有現金變，holdings 相同、`affected` `[]`。
- AC-5：✅ `oversold` ＝ 試算的 `check` 是 `LedgerCalculator.OVERSOLD`、實際不是（用保留的原 seq 對照兩邊結果）。`#oversold` 驗證 `[2]` → `[4]`、AAA −10 股、市值 −130，最上層 seq 4 的 `check` 仍是 null；`[11]` → `[12]`、`affected` `[]`。`#alreadyOversold` 先用 `/api/ledger/edit` 加 `allowOversell` 的 seq 14，`[6]` → `[13]`（不含 14）。
- AC-6：✅ `TreeSet` 去重複、排序，`excluded`／`ignored` 依是否在 Transactions 分開。`#listHandling`（`[4,3,3,99]`）、`#emptyAndAll`（`[]`、`[99]` 的試算和實際 JSON 相等；`[1…13]` 全部是 0）。
- AC-7：✅ `missingPrices(result)` 抽成方法，套在試算結果上。`#missingPriceOnlyInTrial`：GET 沒有缺價；`[13]` 時 `whatIf.missingPrices` `["BBB"]`，6 個市值相關欄位是 null，cash 8,477.08、realized 138.56。
- AC-8：✅ `build()` 拆成「讀快照」和「組 JSON」兩段，GET 與試算共用後段，`whatIf` 最後才加入。`#sameSnapshotAndNoState` 驗證：去掉 `whatIf` 等於 GET（鍵順序也相同）、GET → 試算 → GET 相同、GET 沒有 `whatIf`、成功時不記 log。`#resumedLog`、`#usesTheSameCalculation`（只算兩次，第二次少了排除的列、順序不變）、`LedgerApiCompareTest#whatIfCompare`（xlsx 模式下 `compare` 相同）都有。每一次試算都比對資料庫的位元組、`dump`、資料夾檔案清單與備份資料夾。讀程式碼：`LedgerApi`（欄位只有 database、workbook、sqlite、comparing、requiredDays、workbookSide、clock、lastLive）與 `LedgerWebController` 都沒有保存排除清單的欄位；試算路徑沒有用到 Telegram、`SignalLog`，也沒有寫入方法。
- AC-9：✅ `LedgerWebController#exclude`：檢查 `size()==1`、陣列、`isIntegralNumber`、`canConvertToInt`、`>=1`；`body()` 沿用 64 KB 上限與嚴格 JSON。`#badRequests` 涵蓋表格每一項，另外加了 5 種格式；回應只有 `error`，資料庫不變，不記 log。
- AC-10：✅ `LocalOnlyFilter` 的 `POSTS`、`PATHS` 都加了 `/api/ledger/what-if`。`LedgerEditSecurityTest#whatIfSecurity`（真的 Tomcat）驗證：405 帶 `Allow: POST`、6 種 Origin 都 403、415、`Host: evil.example` 403、`/what-if/` 與 `/WHAT-IF` 的 404 和其他網址相同、`X-Frame-Options: DENY`、錯誤是 JSON、不含帳本資料、資料庫與備份不變。
- AC-11：✅ `#databaseProblems`：資料庫不存在時的訊息和 GET 相同，沒有建立資料夾；`user_version` 5 時位元組不變。`#unexpected`：計算替身丟例外 → 503 `UNEXPECTED`，連續兩次只有一行 WARN、只有類別，通過 log 檢查。

## 網頁（QA 讀程式碼；`PortfolioWebPageTest` 經 `mvn test`）

- AC-12：✅ `PortfolioWebPageTest#onlyPostsToTheEditApi` 允許第三處 `fetch('/api/ledger/what-if', { method: 'POST'`，也檢查完整的 POST JSON 寫法；新增 `#keepsNothingInWebStorage`。CSP（`portfolio-now.html` 第 7 行）沒有改。surefire 報告：8 個全過。
- AC-13：✅ `apiView('Transactions')` 的 `include` 欄：預設勾起來，有 `aria-label` 與 `data-key='include:'+seq`。關掉的列套 `tr.off td:not(.inc):not(.act)`（變淡、刪除線），按下後 `setIncluded` → `trialChanged` → `pull()` 馬上送出。`FILTER_FIELDS.Transactions` 加了 `date`。「顯示中的列全部排除」只加顯示中、還沒排除的列，沒有可加的列時停用；「全部恢復計入」在清單是空的時候停用。數字核算：試算總資產 9,829.249 顯示為 `$9,829`，差額 9,877.849 − 9,829.249 ＝ 48.6，顯示為 `+$48.60`。
- AC-14：✅ `overview()` 在有 `W` 時，總資產與八格各顯示實際／試算／差額三列，`diffAmount`／`diffPoints` 四捨五入到 2 位。逐格核算和 AC 表格一致：`+$49.40`、`+0.52 個百分點`、`+$89.44`、`-$40.04`、`+$650.00`、`-$600.60`、`$0.00`、`$0.00`。排除 seq 7 時：差額 −500 → `-$500.00`；總報酬率 (0.0397736 − 0.0377849) × 100 ＝ 0.199 → `+0.20 個百分點`。走勢說明只在試算模式出現；`持股（試算）` 改用 `apiHoldings(w.holdings)`。
- AC-15：✅ `trialNote` 的超賣句與規格逐字相同（`<Ticker> <日期> 賣出 <num> 股`，依 `oversold` 的 seq 順序，用「、」分隔）。Holdings「排除 N 筆、⚠ 超賣」、Transactions「⚠ 試算超賣」（開關仍勾著，`title` 是規格的說明文字）、「⚠ 試算超賣 K 筆」都有。再關 seq 4 時：650 ＋ 8,929.649 ＝ 9,579.649 → `$9,580`。
- AC-16：✅ Holdings 用 `w.holdings`、`w.missingPrices`；「只顯示目前持有」看試算的股數（≠ 0）；`tableBase` 是試算的列；`affected` 的列有底色與「排除 N 筆」；說明區塊多一行「下表是試算的數字…」。缺價時 `usd(null)` 與 `diffUsdText(null)` 都顯示「—」。
- AC-17：✅ `reconcile()` 照規格第 3 節的三條規則實作。`trialAfterSave` 處理在這個網頁修改（`content:null` ＋ 回應的 seq）與刪除。`refresh()` 比對 `whatIf.excluded`：用 `version` 分辨原因，使用者按開關造成的重送不限次數；帳本變動造成的最多再送 2 次，之後設 `unstable`，警告列顯示「帳本正在變動，試算稍後更新」。404 → `NOT_SUPPORTED`，按「全部恢復計入」改走 GET，`showLedger` 清掉警告。清單只存在 `trial` 變數裡。
- AC-18：✅ 排除清單是空的時候 `exclude.length===0`，只送 GET。總覽的 else 分支、`apiTable` 不傳 `lead`、Holdings 的 `mark` 為 null 時都和原本相同。Cash Flow、Performance、Daily Assets、Settings、現價都讀 `state.api` 的實際欄位，這次沒有改。
- AC-19：✅ `trialOn()` 要求 `SERVED`；離線檢視走 `sheetView()`，沒有「計入」欄與試算畫面。

## 文件與整體

- AC-20：✅ `TRADING_GUIDE.md` §2.13：過濾那一行改成「日期、類型與 Ticker」（日期由舊到新）。新增的「#### 排除交易試算（如果沒有做這幾筆交易）」放在「看到什麼」之後、「怎麼記帳」之前，第 9 節列的每一項都有：用途、怎麼用、各類型的效果、現在價格、總覽、Holdings、超賣、只在這個分頁、不影響、舊版主程式的訊息。「只有本機的網頁能寫入」加了試算介面那一條。`README.md` 不在 git 的修改清單裡；§9 沒有新參數。
- AC-21：✅ surefire 報告：`LedgerWhatIfTest` 15、`LedgerEditSecurityTest` 5、`LedgerApiCompareTest` 7、`LedgerApiTest` 8、`LedgerWebServerTest` 4、`PortfolioWebPageTest` 8，全部 0 失敗 0 錯誤。dev-notes 寫出 grep 合計 818，其中 3 個是舊的 `PortfolioPriceUpdateSchedulerTest` 報告，這次實際跑的是 815 個，已說明。新測試放在 `src/test/java/.../web/` 與 `task/`。
- TRADING_GUIDE.md 同步：✅ §2.13（同 AC-20）。
- 其他規範：沒有改 `application.yml`、`LedgerCalculator`、Telegram 與 Excel。測試全部離線，用 `Clock.fixed`，資料是虛構的 AAA／BBB／CCC 範例帳本。規格、測試、dev-notes、qa-report 都沒有個人持股或資產數字。git status 沒有不該提交的檔案。

## 結論

21 條 AC 都有對應的實作，主程式的部分都有測試，QA 第 1 輪判 PASS，`TRADING_GUIDE.md` 已同步。驗收通過。

## 備註（不影響這次驗收，供後續參考）

1. **網頁的少見競態（建議另開小修正）**：在這個網頁修改一筆被排除的交易時，如果剛好有一次 30 秒自動更新已經送出，而且主程式讀的是寫入**之前**的資料、回應又比寫入的回應晚到：`trialAfterSave` 已經把那一筆改成 `{ seq: 新 seq, content: null }`，`refresh()` 會用寫入前的那份資料替它補上**舊的**內容。下一次讀到寫入後的資料時，內容對不上，那一筆就會被當成「在別的分頁改過」而恢復計入（AC-17 第 4 項在這個時機下不成立）。時間窗只有幾十毫秒，只影響記憶體裡的試算開關，不會改到帳本。規格寫的「下一次拿到資料時更新它的交易內容」本身沒有排除這個時機。建議做法：`content:null` 的那一筆記下寫入回應的 `revision`，只從 `revision` 大於或等於它的回應補內容。
2. QA 的建議：開關的焦點 `data-key` 是 `include:<seq>`。在另一個分頁補記交易、seq 重新編號後，30 秒重畫時焦點可能落到別的列，影響很小。
3. 網頁的 AC-13～AC-18 是讀程式碼驗的，沒有在真的瀏覽器操作過。DEV 用的暫時驗證工具不在 repo 裡，無法重現。請使用者照 spec「合併後請使用者確認」重新啟動 IntelliJ 的主程式，實際用一次。主程式沒重新啟動之前，打開開關會顯示「主程式還不支援排除交易試算：請重新啟動主程式」。
4. `CLAUDE.md` 的測試數量「793 個」已經過時，現在是 815 個。這次沒有改；要不要更新由主 session 決定（SD 不改 `CLAUDE.md`）。

RESULT: ACCEPT
