# 需求：美股帳本改用 SQLite ＋ 網頁

> 這份是給 `/feature` 的需求來源，不是規格。SD 依「階段」各寫一份 `spec.md`。
> repo 是公開的：本文件、規格、測試都不能出現個人持股、交易、價位或資產數字。

## 背景

- 現在的帳本是 `portfolio-now.xlsx`，現價由 `portfolio-now-prices.csv` 提供，用 LibreOffice Calc 編輯。
- 主程式讀的是 xlsx 裡公式**上次存檔的結果**。交易寫進去後，Calc 沒重算並存檔，賣出訊號就會用到舊的股數與均價。
- 另外還有 Calc 鎖檔、CSV 外部連結每次重開都要重設、公式各列不一致等問題。
- 已經有一支只讀的 `portfolio-now.html`（單一檔案、沒有外部函式庫）：瀏覽器直接讀 xlsx 和 CSV、自己重算公式、畫圖表。

## 使用者已決定

1. 帳本以網頁呈現，可以**新增、修改、刪除**，改動直接存回資料；數值要有圖表與線圖。
2. 資料改存 SQLite。第一步**只處理 `portfolio-now.xlsx` 和 `portfolio-now-prices.csv`**，完成後這兩個檔案退場。
3. 網頁要有一個按鈕，把 SQLite 匯出成**現在的 `portfolio-now.xlsx`** 的樣子。
4. 在新 branch `sqlite-ledger` 進行。這次的網頁（下列三項）先不 commit，直接帶過來接著做：
   `portfolio-now.html`、`src/test/java/idv/anlick/stock/task/PortfolioWebPageTest.java`、`README.md` 的網頁段落。
5. **和這本帳本相關的排程，產出的數據都寫進 SQLite**（對照見「排程的讀寫」）。
6. 網頁放在 **`reports/portfolio-now.html`**，和其他報表放在一起方便瀏覽（做法見「網頁的位置」）。
7. 持股快照**兩份都留**：寫進 SQLite，`reports/holdings-snapshot.xlsx` 照常輸出、格式不變（原 Q9）。
8. 匯出的 xlsx 存到 **`reports/`**，檔名帶日期時間，不覆蓋原本的 `portfolio-now.xlsx`（原 Q10）。

## 已告知、使用者沒有反對（SD 請在規格中再確認一次）

- SQLite 只由 Java 讀寫，網頁改由主程式提供（`http://localhost:8080`），所以看帳和記帳時主程式要開著。
- 改用後不再用 Calc 編輯帳本；匯出是單向的，在 Calc 改匯出檔不會回到 SQLite。

## 範圍外

- `portfolio.xlsx`、`paper-trading-settings.xlsx`、`stock-symbols.txt` 維持原樣。
- `reports/` 的 Excel 報表照常輸出，不改格式。簡報、盤前盤後摘要、訊號紀錄、模擬交易和這本帳本無關，不進 SQLite。
- 下真單、串接券商。
- 訊號規則（停損、停利、買點）的計算方式，只換資料來源。

---

## 階段（每個階段跑一次 `/feature`）

### 階段 1：匯入與核對

- 建立 SQLite 帳本，從 xlsx 匯入**手動輸入**的資料：交易明細、股票清單、一般設定、每日總資產、每月期末總資產。
- Java 依下面的「計算規則」，從交易紀錄算出每筆交易的欄位、持股、Dashboard、每月資金流、每月績效。
- 核對：把 Java 的結果和 xlsx 存檔的結果逐項比對（容許誤差 1e-6），列出不一致的項目。
- 匯入和核對用一次性模式執行（參考 `BacktestRunner`、`application-backtest.yml`）：不開網頁伺服器、不跑排程、不發 Telegram、不改 xlsx。
- **不改變主程式現有行為**，訊號仍然讀 xlsx。

### 階段 2：網頁記帳（拆成 2a、2b，各跑一次 `/feature`）

#### 階段 2a：網頁伺服器與唯讀顯示

- 主程式提供網頁與**唯讀**的資料介面，`portfolio-now.html` 改成向主程式拿資料，保留現有的總覽、圖表與各分頁。算出來的欄位由 Java 計算（沿用階段 1 的 `LedgerCalculator`）。
- 網頁移到 `reports/portfolio-now.html`（見「網頁的位置」），直接點開檔案時的處理依 Q8。
- 現價排程寫進 SQLite（見「排程的讀寫」）。這個階段 CSV 仍照常輸出。
- 現價直接向主程式拿，不經過 CSV。沒有現價的持股要標示出來。
- 資料庫啟用 WAL 與逾時等待；匯入工具的 `LEDGER_IMPORT_REPLACE=true` 換檔時，要一起處理舊資料庫的 `-wal`、`-shm`。
- 「限制與注意事項」的安全規則從 2a 起適用（只綁 `127.0.0.1`、檢查 `Host`）。
- 補階段 1 驗收留下的三個測試：欄位順序打亂、來源檔被鎖住、沒有現價時 log 不印 Ticker（見 `docs/tasks/20261203-ledger-import/acceptance.md`）。

#### 階段 2b：網頁記帳

- 網頁可新增、修改、刪除：交易明細、股票清單、一般設定、每日總資產、每月期末總資產。算出來的欄位只能看。寫入介面依「限制與注意事項」檢查 `Origin` 並只接受 JSON。
- 修改或刪除過去的交易時，後面的均價與損益全部重算；造成超賣時要擋下或警告。
- 持股快照也寫一份進 SQLite（見「排程的讀寫」）；既有歷史快照是否匯入依 Q9。
- 每日總資產是否由主程式自動記錄依 Q3。
- 資料庫自動備份（Q6）。

### 階段 3：匯出 xlsx

- 網頁按鈕匯出一份 xlsx 到 `reports/`（檔名帶日期時間），內容與版面和現在的 `portfolio-now.xlsx` 相同（公式、圖表、條件格式、下拉選單、表格都保留）。
- 公式格要同時寫入正確的計算結果，不能只留公式。
- 驗收：匯入後馬上匯出，每一格的值與公式都和原檔一致（`TODAY()` 與 `LivePrices` 除外）。

### 階段 4：主程式改讀 SQLite，舊檔退場

- 持股、股票清單、總資產改從 SQLite 讀取。新舊並行一段時間，每天比對，不一致就提醒；確認一致後才切換。
- 可以用設定切回讀 xlsx。
- 最後才停止輸出 CSV、停用 xlsx。**程式不刪除使用者的 xlsx 和 CSV**，由使用者自己備份後處理。
- 同步改 `TRADING_GUIDE.md`（§2.6、§9 等）、`README.md`、`CALC_SETUP.md`、`CLAUDE.md`，以及提到 CSV 的訊息（`QuoteOutageMonitor`）。

---

## 排程的讀寫

真正會**寫入**帳本相關檔案的排程只有前兩個，其他都只讀。

| 排程 | 現在 | 改成 | 階段 |
|---|---|---|---|
| `PortfolioPriceCsvScheduler`（每 30 秒） | 讀股票清單，現價寫進 CSV | 現價寫進 SQLite；CSV 到階段 4 才停 | 2a、4 |
| `PortfolioPriceUpdateScheduler`（預設停用） | 現價直接寫進 xlsx | 由上一項取代，移除 | 4 |
| `AfterCloseReportScheduler`（美東 16:35） | 讀持股，寫 `reports/holdings-snapshot.xlsx` | 快照同時寫進 SQLite；Excel 照常輸出 | 2b；持股改讀 SQLite 在 4 |
| `PortfolioSignalScheduler`、`Watchlist`（便宜區、簡報、回測等共用） | 讀持股與股票清單 | 改讀 SQLite | 4 |
| `PaperTradingScheduler` | 開戶時讀一次總資產 | 改讀 SQLite | 4 |

- 現價每檔只留**最新一筆**，不存歷史；沒有有效報價時保留上一次的價格與時間（和現在的 CSV 相同）。
- 排程和網頁會同時寫入，要用 WAL 與逾時等待；寫入失敗只記 log，不能影響推播。
- 排程不能改到使用者手動輸入的資料（交易、設定）。

## 網頁的位置

- 固定放 `reports/portfolio-now.html`，這一份就是原始檔，不另外複製。
- `.gitignore` 現在排除整個 `/reports/`，直接搬過去會變成不受版本控制，worktree 移除時就遺失。
  要改成 `/reports/*` 加 `!/reports/portfolio-now.html`（已實測：只有網頁會被追蹤，其他報表與資料庫仍排除）。
- `CLAUDE.md` 的「不要提交 `reports/`」要加上這個例外。`PortfolioWebPageTest` 與 `README.md` 的路徑同步改。
- 主程式從 `stock.report.dir` 提供這**一個**檔案，網址是 `http://localhost:8080/`。**不能把整個 `reports/` 開放出去**，裡面有個人報表。
- 直接點開檔案（`file://`）時，瀏覽器不允許它向主程式拿資料：顯示「開啟記帳頁」的連結，並依 Q8 決定是否保留唯讀檢視。

## 計算規則（取自現有帳本的公式）

資料列依活頁簿的列順序處理（由舊到新），同一天的先後順序會影響均價，匯入時要保留順序。

### 交易明細（Transactions，表頭在第 5 列）

輸入欄：日期、帳戶、類型、Ticker、Exchange、股數、成交價 (USD)、其他金額/股息 (USD)、手續費 (USD)、稅額 (USD)、成交匯率 TWD/USD、備註、Order ID。
輸入欄裡也可能有公式（例如金額填 `=A-B`），匯入時取存檔的結果。

| 計算欄 | 規則 |
|---|---|
| 手續費 | 現在是公式：成交價 × 股數 × Settings 的手續費率（見待確認 Q1） |
| 股數變動 | BUY：＋股數；SELL：－股數；其他：0 |
| 交易前股數 | 同一 Ticker 在這一列之前的股數變動加總；沒有 Ticker 時空白；第一列是 0 |
| 交易前均價 | 同一 Ticker 在這一列之前**最後一筆**的交易後均價，沒有就是 0；沒有 Ticker 時空白；第一列是 0 |
| 交易後均價 | 沒有 Ticker：空白。BUY：(交易前股數 × 交易前均價 ＋ 股數 × 成交價 ＋ 手續費 ＋ 稅額) ÷ (交易前股數 ＋ 股數)，分母為 0 時是 0。SELL：賣完（交易前股數 － 股數 ≤ 0）是 0，否則不變。其他類型：不變 |
| 已實現損益 | SELL：(成交價 － 交易前均價) × 股數 － 手續費 － 稅額；其他：0 |
| 現金流 | BUY：－(股數 × 成交價 ＋ 手續費 ＋ 稅額)；SELL：股數 × 成交價 － 手續費 － 稅額；DIVIDEND：金額 － 手續費 － 稅額；DEPOSIT、INTEREST：＋金額；WITHDRAW、FEE、TAX：－｜金額｜；其他：0 |
| 交易後股數 | 交易前股數 ＋ 股數變動；沒有 Ticker 時空白（第一列除外） |
| 檢查 | SELL 且股數 > 交易前股數：「⚠ 超賣」 |

零股加減會有浮點誤差，判斷「賣完」和「超賣」時不能把極小的差額當成還有持股。

### 持股（Holdings，表頭在第 5 列）

每一列對應 Settings 股票清單的一檔（列順序和 Settings 不同，匯出時要照原檔）。**清單裡沒有的 Ticker 不會出現，也不會計入 Dashboard 的已實現損益**。

- 持有股數 ＝ 該檔股數變動加總；平均成本 ＝ 該檔最後一筆的交易後均價。
- 現價 ＝ Settings 的手動價格，沒填才用即時價格。
- 成本基礎 ＝ 股數 × 平均成本；市值 ＝ 股數 × 現價；未實現損益 ＝ 市值 － 成本基礎。
- 實質未實現損益 ＝ 未實現損益 － 市值 × 手續費率；未實現報酬 ＝ 未實現損益 ÷ 成本基礎（除以 0 時為 0）。
- 已實現損益、股息淨額（DIVIDEND 的現金流）＝ 該檔加總；總損益 ＝ 未實現 ＋ 已實現 ＋ 股息。
- 配置比例 ＝ 市值 ÷ 全部市值；配置差異 ＝ 配置比例 － 目標配置；台幣市值 ＝ 市值 × 有效匯率。

### Dashboard

- 持倉市值 ＝ 市值加總；現金餘額 ＝ **全部**交易的現金流加總；總資產 ＝ 兩者相加。
- 累計淨投入 ＝ DEPOSIT 與 WITHDRAW 的現金流加總；總損益 ＝ 總資產 － 累計淨投入；總報酬率 ＝ 總損益 ÷ 累計淨投入（除以 0 時為 0）。
- 未實現損益、已實現損益、股息淨額 ＝ Holdings 加總；總資產 (TWD) ＝ 總資產 × 有效匯率。
- 有效匯率 ＝ 手動匯率，沒填才用目前匯率。

### 每月（Cash Flow、Performance，各 24 個月，從 Settings 的績效起始月份開始）

- Cash Flow：入金、出金、買入支出、賣出收入、股息淨額、費用與稅（FEE、TAX）、淨現金流，都是當月現金流依類型加總，支出類轉成正數；累計淨投入 ＝ 上月累計 ＋ 入金 － 出金。
- Performance：期末總資產手動輸入；淨投入 ＝ 入金 － 出金；投資損益 ＝ 本月期末 － 上月期末 － 淨投入（第一個月不減上月）；月報酬率 ＝ 投資損益 ÷ (上月期末 ＋ 淨投入)（第一個月除以淨投入；除以 0 時為 0）。期末總資產空白時，投資損益空白。

### 每日總資產（Daily Assets，表頭在第 5 列）

手動輸入：日期、收盤總資產 (USD)、收盤總資產 (TWD)、備註。備註欄被用來記錄當天出入金（出金為負數），也可能是文字。

⚠ 既有公式有問題：「較前一日增減」多數列是 `今日 － 前一日 ＋ 備註`，出金記成負數時會**重複扣一次**；正確應為 `－ 備註`。見待確認 Q2。

---

## 現有程式的依賴點

| 用途 | 位置 |
|---|---|
| 讀持股與股票清單 | `PortfolioSheetReader.read`：`PortfolioSignalScheduler`、`AfterCloseReportScheduler`、`Watchlist` |
| 讀美元總資產（模擬交易開戶） | `PortfolioSheetReader.readTotalAssetsUsd`：`PaperTradingScheduler` |
| 讀股票清單與價格，輸出 CSV | `PortfolioTickerReader.read`：`PortfolioPriceCsvScheduler` |
| 直接寫入活頁簿（預設停用） | `PortfolioPriceUpdateScheduler` |
| 相關測試 | `PortfolioSheetReaderTest`、`PortfolioTickerReaderTest`、`PortfolioPriceCsvSchedulerTest`、`PortfolioPriceUpdateSchedulerTest`、`PortfolioSignalEvaluatorTest`、`AfterCloseReportSchedulerTest`、`PaperTrading*`、`ProjectTemplatesTest` |

- `spring-boot-starter-web` 已在相依套件裡，目前沒有任何 controller，也沒有設定 `server.address`。
- 沒有 SQLite 驅動；Spring Boot 3.5 已管理 `org.xerial:sqlite-jdbc` 的版本，不用自己指定。本機 Maven 快取沒有，第一次要下載。

## 已經實測的事實

- `portfolio-now.html` 的公式計算器：重算使用者帳本與空白範本的 7,149 格公式，全部和存檔結果一致（`TODAY()` 不比）。
- **POI 的 `FormulaEvaluator` 不能用來重算這本帳本**：442 格結果錯誤，包括均價、已實現損益、總損益。主因是 `LOOKUP(2,1/(範圍=值),…)` 的寫法，多數不會報錯，只給錯的數字。
- POI 開檔再另存：圖表、條件格式、下拉選單、表格的數量都保留；對公式格呼叫 `setCellValue` 會保留公式並更新存檔結果。
- 匯出的底稿要用使用者自己的 `portfolio-now.xlsx`，不能用公開範本：使用者的檔案多一個工作表，Holdings 對應 Settings 的列順序也不同。

建議的匯出做法：Java 提供資料，網頁用現有的計算器填入底稿、重算，並把結果寫回 xlsx，再交給主程式存到 `reports/`。是否採用由 SD 與 DEV 評估。

## 限制與注意事項

- **工作位置**：worktree `G:\ws_2026\stock\.claude\worktrees\sqlite-ledger`，branch `sqlite-ledger`。
  `CLAUDE.md` 的測試指令寫死 `cd /g/ws_2026/stock`，那是 `master`，**照抄會測到錯的程式**。
  DEV 和 QA 一律改成 `cd /g/ws_2026/stock/.claude/worktrees/sqlite-ledger`，並用 `git branch --show-current` 確認。
- **啟動主程式**：`application.yml` 的檔案路徑預設都指向 `G:/ws_2026/stock/`，會讀寫正式檔案、發 Telegram、佔用 8080 埠，同一時間只能跑一支主程式。
  - 2026-12-04 起，使用者已停止 `master` 的主程式，同意在 `sqlite-ledger` branch 啟動主程式做驗測。
  - 啟動前先確認 8080 埠沒有被佔用（`master` 沒有被重新開啟）。驗測完要停止主程式，並告訴使用者，由使用者決定之後跑哪一支。
  - 主程式讀寫的是正式檔案：真實帳本照樣只讀不改；建立或重新匯入資料庫（`ledger-import.bat`）要先問使用者。
  - 單元測試仍然全部離線，不依賴主程式。
- 核對只能用帳本的**副本**，放在 repo 以外的暫存資料夾，用完刪除。程式在任何階段都不修改使用者的 xlsx。
- SQLite 檔（含 `-wal`、`-shm`、備份）要先加進 `.gitignore`。
- 測試全部離線，用程式產生的假帳本或 `portfolio-now-template.xlsx`，不能用真實資料。
- **安全**（階段 2a 起）：只綁定 `127.0.0.1`。瀏覽器開著的其他網站也能對 `localhost` 送請求，所以寫入介面要檢查 `Host` 與 `Origin`，並只接受 JSON。網頁維持禁止對外連線，只放行主程式本身；`PortfolioWebPageTest` 要跟著調整，但不能放寬到外部網址。
- 不要 commit、push、切換 branch，由使用者決定。

## 待確認問題

- **Q1 手續費**：現在依 Settings 的費率即時計算，改費率會連過去的交易一起變。（建議：每筆存固定金額；新增交易時用費率帶入預設值，可以修改）
- **Q2 每日增減**：要照舊公式，還是改成正確的算法？（建議：改成扣掉當天 DEPOSIT、WITHDRAW 的現金流；階段 1 核對時這一欄另外列出，不算不一致）
- **Q3 每日總資產**：要不要由主程式在收盤後自動記錄？（建議：要，可手動修改；放在階段 2b）
- **Q4 列數上限**：帳本的公式只做到 500 筆交易、50 檔股票，匯出時超過怎麼辦？（建議：自動往下延伸公式列；做不到時明確報錯，不能默默截斷）
- **Q5 其他工作表**：使用者自己加的、沒有表頭的工作表要不要進 SQLite？（建議：不要，留在匯出底稿裡）
- **Q6 備份**：多久一次、留幾份？（建議：每天第一次寫入前備份一次，留 30 份，放在 `reports/` 以外並加進 `.gitignore`）
- **Q7 並行期**：切換前要比對多久？（建議：至少 10 個交易日全部一致）
- **Q8 離線查看**：主程式沒開時，要不要保留「直接點開 `portfolio-now.html` 讀匯出的 xlsx」？（建議：保留，當作唯讀檢視）
- **Q9 舊的持股快照**：`holdings-snapshot.xlsx` 裡既有的歷史紀錄要不要匯入 SQLite？（使用者尚未決定；階段 2b 再確認）

## 變更紀錄

- 2026-12-03 初版
- 2026-12-03 補充：相關排程寫入 SQLite；網頁移到 `reports/`；新增 Q9、Q10
- 2026-12-03 使用者決定：持股快照兩份都留、匯出檔存到 `reports/`；Q9 只剩歷史快照是否匯入
- 2026-12-04 階段 1 完成（commit `28328c2`）。使用者決定階段 2 拆成 2a（網頁伺服器與唯讀顯示、現價寫進 SQLite）與 2b（新增修改刪除、持股快照、每日總資產、備份）
- 2026-12-04 階段 2a 完成（commit `a96f00e`）。使用者停止 `master` 的主程式，同意在 `sqlite-ledger` branch 啟動主程式做驗測（見「限制與注意事項」）
