# 帳本網頁：排除交易試算

> repo 是公開的：規格、測試、dev-notes、qa-report 都不能出現個人持股、交易、價位或資產數字。本規格的 AAA、BBB、CCC 與所有數字都是虛構的（`LedgerTestDatabases.sample` 的範例帳本）。

## 背景與目的

- 使用者想知道「如果某天（例如 12/4）沒有操作，資產現在應該是多少」。
- 做法：帳本網頁 Transactions 的每一列加一個開關，關掉的交易當作沒發生，主程式用 `LedgerCalculator` 重算持股與總資產；「總覽」並排顯示實際、試算、差額。
- 試算只在網頁上看：不寫資料庫，主程式也不記住排除了哪些交易。訊號、Telegram、每日總資產、匯出、現價排程都照實際的帳本。

## 工作位置與啟動限制（DEV、QA 必讀）

- 在 `G:\ws_2026\stock`（`master`）工作。不要 commit、push、切換 branch，也不要用 `git stash`。
- **使用者的主程式正在跑**（IntelliJ，`master`，8001 埠）：
  - 不要連 `localhost:8001`（會讀到真實帳本），也不要停掉它。
  - 主程式每次請求都重新讀 `reports/portfolio-now.html`，所以**改了網頁檔，使用者開著的網頁重新整理後就是新版**。Java 的改動要等使用者重新啟動主程式才生效。新網頁配舊主程式時：沒有排除就照常可用；打開開關會顯示「主程式還不支援」的提示（AC-17），不會壞掉。
  - 不要執行 `mvn clean`：IntelliJ 跑的主程式可能用 `target/classes`。
- **真實帳本**：這次不需要讀。`data/portfolio-ledger.db`、備份、`portfolio-now*.xlsx` 一律不讀、不複製、不改。測試一律用 `LedgerTestDatabases` 的虛構帳本。
- **啟動任何程式之前**（主程式或假資料的模擬伺服器都算），先回報主 session，由主 session 通知使用者，收到可以啟動的回覆後才啟動。
  - 不用 8001 埠；啟動前確認要用的埠沒有被佔用。
  - 啟動主程式時：`telegram.enabled=false`、`stock.scheduling.enabled=false`、`stock.paper-trading.enabled=false`、`stock.briefing.enabled=false`、`stock.quote-outage.enabled=false`；`LEDGER_DB_FILE`、`LEDGER_BACKUP_DIR`、`REPORT_DIR`、`PORTFOLIO_NOW_FILE`、`LEDGER_EXPORT_BASE_FILE`、`STOCK_LOG_FILE` 全部指向 repo 以外的暫存資料夾，資料庫用虛構資料。
  - 用完停止，回報主 session 已經停止；dev-notes 或 qa-report 記下啟動與停止的時間、用了哪些設定，不寫個人資料。刪除暫存資料夾。
  - 只能連 `localhost` / `127.0.0.1`。
- **驗收以離線測試為主**：主程式的部分（AC-1～AC-11）都要能用 `mvn test` 完成（MockMvc、`@TempDir`、`Clock.fixed`）。網頁的部分（AC-12～AC-19）沒有離線測試，由 QA 讀程式碼逐項確認；DEV 可以用模擬伺服器加無頭瀏覽器補充驗證（照上面的啟動規則），那不是 AC。

## 名詞

- **排除清單**：網頁上被關掉的交易。只存在網頁的記憶體裡。
- **實際**：照帳本全部交易算出的數字，也就是現在 `GET /api/ledger` 的 `dashboard`、`holdings`。
- **試算**：把排除清單的交易拿掉，其他交易照帳本順序（seq 由小到大）用 `LedgerCalculator` 重算的數字。
- **差額** ＝ 實際 − 試算（Q2）：被排除的交易讓這個數字多了多少。
- **試算模式**：排除清單有 1 筆以上。排除清單是空的時候，網頁的行為和現在完全相同。
- **交易內容**：Transactions 的 13 個輸入欄（日期、帳戶、類型、Ticker、Exchange、股數、成交價、其他金額、手續費、稅額、成交匯率、備註、Order ID），就是 API 回應裡 `transactions[i]` 除了 `seq` 與計算欄以外的值。

## 需求

### 1. 試算怎麼算（主程式）

- 輸入：資料庫這一次的唯讀快照（和 `GET /api/ledger` 相同：一次 `LedgerDatabase.read()`），加上要排除的 seq。
- 把 Transactions 裡 seq 在排除清單的列拿掉，**其他列的順序不變**，股票清單、一般設定、每日與每月總資產、`prices` 表都不變，交給 `LedgerCalculator.calculate` 算。
  - 用 `LedgerApi` 現有的 `calculate(data, livePrices)`（測試替身可以換掉的那個方法），不另寫一份計算。
  - `LedgerCalculator` 原則上不改。真的要改時，實際的計算結果要和現在完全相同，既有測試全部通過。
- 價格和 Holdings 相同：有手動價格用手動價格，否則用 `prices` 表的即時價格。不用歷史收盤價。
- 結果就是計算器照規則算出來的，不另外調整：
  - 排除 BUY：股數不加；買入花的錢（含手續費、稅）留在現金；後面交易的平均成本、已實現損益跟著變。
  - 排除 SELL：股票還在，照現價算市值；賣得的錢不進現金；那筆已實現損益不算。
  - 排除 DIVIDEND：現金與股息淨額少了那筆（金額 − 手續費 − 稅）。
  - 排除 DEPOSIT、WITHDRAW：現金與累計淨投入一起變，總損益不變；總報酬率的分母（累計淨投入）變了，所以會變。
  - 排除 INTEREST、FEE、TAX：只有現金變。
  - 類型不認得的列：計算器本來就當作沒有影響，排除也沒有影響。
- **超賣照樣算**：排除買入之後，同一檔後面的賣出超過當時的股數時，計算器照現在的規則算（「⚠ 超賣」、股數變成負的、市值是負的），不自動排除那筆賣出。
- 試算模式下可能出現實際沒有的「沒有現價」：例如實際已經賣光、沒有價格的股票，排除賣出後變成持有中。這時試算的市值相關數字是 null，和實際的規則相同。

### 2. 試算介面 `POST /api/ledger/what-if`（新增，唯讀）

**請求**：`{"exclude": [3, 4]}`

- 內容一定是 JSON 物件，而且**只有** `exclude` 一個鍵；`exclude` 是陣列，每一個元素都是 1 以上、`int` 範圍內的 JSON 整數（`3.0`、`"3"` 都不行）。可以是空陣列，可以有重複。
- 大小上限、JSON 解析（重複的鍵、尾端多餘的內容）沿用 `LedgerWebController` 寫入介面的 `body()`：上限 64 KB。
- 不符合 → 400，`{"error": "..."}`，只有 `error` 一個鍵：
  - 不是 JSON、不是物件、太大：沿用現有的三個訊息（「內容不是正確的 JSON」「內容要是 JSON 物件」「內容太大」）。
  - 其他格式問題一律是：`內容要是 {"exclude": [seq, …]}，seq 是 1 以上的整數`。
  - 錯誤訊息不含請求內容。
- 不在 Transactions 的 seq（不存在、已被刪除）**不是錯誤**：不排除任何東西，列在 `whatIf.ignored`。

**`LocalOnlyFilter`**：`/api/ledger/what-if` 加進開放的路徑，檢查和寫入介面、匯出介面相同：只接受 POST（其他方法 405，`Allow: POST`）、`Origin` 要等於 `http://` 加上 Host（否則 403）、`Content-Type` 要是 `application/json`（否則 415），錯誤都是 JSON。這個介面不寫入，但 POST 介面一律同樣檢查；網頁送出的請求本來就符合。

**回應 200**：`GET /api/ledger` 的全部欄位（同一個快照，鍵的順序相同），最後多一個 `whatIf`：

```json
"whatIf": {
  "excluded": [3, 4],
  "ignored": [99],
  "dashboard": { "和 dashboard 相同的 11 個欄位" },
  "holdings": [ "和 holdings 相同的格式：一檔一筆、依股票清單順序、20 個欄位" ],
  "missingPrices": ["BBB"],
  "oversold": [12],
  "affected": [{"ticker": "AAA", "excluded": 2, "oversold": false}]
}
```

- `excluded`：這次真的排除的 seq，由小到大、不重複。
- `ignored`：請求裡不在 Transactions 的 seq，由小到大、不重複。
- `dashboard`、`holdings`、`missingPrices`：試算的結果，格式、null 與 NaN 的處理都和最上層的同名欄位相同（用同一套組 JSON 的程式）。
- `oversold`：**因為排除才超賣**的交易 seq，由小到大。條件：試算的「檢查」是「⚠ 超賣」，而且實際的「檢查」不是。實際就已經超賣的列不列（Q5）。Ticker 不在股票清單的也列。
- `affected`：受影響的股票（Q5），依股票清單順序，只列 `excluded` ≥ 1 的：
  - `ticker`：股票清單上的寫法；
  - `excluded`：排除的交易裡，類型是 BUY、SELL、DIVIDEND（不分大小寫）而且 Ticker 和這一檔相同（去空白、不分大小寫，同 `LedgerData.tickerKey`）的筆數；
  - `oversold`：`oversold` 裡有沒有這一檔的交易。
- 欄位名稱是建議；改名的話網頁、測試、dev-notes 要一致。

**其他**：
- **唯讀**：不寫入、不升級版本、不改 `revision`、不觸發備份、不建立任何檔案。讀取和 `GET` 走同一條路（版本 1～4、`query_only`）。
- **不留狀態**：主程式不記住排除清單（沒有欄位、快取、檔案存它）。下一次 `GET /api/ledger` 和試算之前完全相同。
- 錯誤處理和 `GET` 相同：資料庫不存在、版本不認得等 → 503 與資料庫的錯誤訊息；計算或組 JSON 時非預期的例外 → 503 與 `UNEXPECTED`，log 只記類別，連續同一個類別只記一次 WARN。
- 成功時不記 log（和 `GET` 相同）。log 不能有 Ticker、金額、股數、價格、seq 清單。
- `GET /api/ledger` 的回應**不變**：沒有 `whatIf` 這個鍵。
- 讀取來源是 xlsx、並行期比對開著時，回應的 `compare` 也和 `GET` 相同（沿用 `build()` 的快取規則）。

### 3. 網頁：排除清單的狀態

- 排除清單只放在網頁的記憶體（JavaScript 變數）：不寫 `localStorage`、`sessionStorage`、IndexedDB、Cookie、網址。重新整理網頁後全部恢復計入。
- **排除的是「那一筆交易」，不是「第幾列」**（Q1）：網頁記帳每次寫入都會把整張表的 seq 重新編成 1、2、3…（`LedgerEditor`），補記一筆較早的交易，後面每一列的 seq 都會加 1。所以網頁記住每一筆被排除的交易的 seq 與交易內容，每次拿到新的帳本資料時重新對應：
  1. 同一個 seq 的交易內容沒變 → 照舊排除。
  2. 變了或那個 seq 不在了 → 找交易內容完全相同、還沒被其他排除項目對應到的交易，改排除那一筆；有好幾筆時取 seq 和原本最接近的，一樣近取小的。
  3. 找不到（被刪除，或在別的分頁被改過）→ 從排除清單拿掉，恢復計入。不另外提示。
  - 在**這個網頁**修改一筆被排除的交易並存檔成功 → 改完的那一筆照樣排除（用寫入回應的 `seq`，下一次拿到資料時更新它的交易內容）。
  - 在這個網頁刪除一筆被排除的交易 → 從排除清單拿掉。
  - 新增的交易一律計入。
- **怎麼拿資料**：
  - 排除清單是空的 → 和現在一樣用 `GET /api/ledger`，不送試算請求。
  - 排除清單不是空的 → 改用 `POST /api/ledger/what-if`（每 30 秒自動更新、切回分頁、寫入之後重新讀取都一樣），回應的實際數字照現在的方式顯示。
  - 開關、批次按鈕按下去之後**馬上**送出，不等 30 秒。
- **結果要對得上目前的開關**：拿到回應後先照上面的規則重新對應排除清單，再比對回應的 `whatIf.excluded`：
  - 相同 → 顯示。
  - 不同（送出之後使用者又按了開關，或帳本在送出之後被改過、seq 重新編號）→ 不顯示這次的試算，用目前的排除清單馬上再送一次。
  - 使用者按開關造成的重送不限次數。不是使用者按開關造成的（帳本被改過），同一次更新最多再送 2 次；還是對不上就停下來保留上一次的畫面，警告列顯示「帳本正在變動，試算稍後更新」，下一次自動更新再試，對上之後這則警告消失。
  - 拿到對得上的回應之前，試算說明區塊的第一行後面加「（更新中…）」。
- **錯誤**：
  - 試算介面回 404（主程式是舊版）→ 警告列顯示「主程式還不支援排除交易試算：請重新啟動主程式」，保留上一次的畫面。按「全部恢復計入」就回到 `GET`。
  - 其他錯誤（連不上、503、400）和現在 `GET` 的處理相同：警告列顯示原因，保留上一次的畫面，下一輪再試。
- 排除清單因為對應不到而變成空的 → 回到一般模式（改用 `GET`，畫面和現在相同）。

### 4. 網頁：Transactions 分頁

- **開關**：每一列最前面（「修改」「刪除」之前）加一欄，表頭「計入」，每一列一個勾選框，預設勾起來（計入）。
  - 每一種類型都可以關。
  - 勾選框有 `aria-label`（例如「計入 2026-01-12 BUY AAA」）與 `data-key`（含 seq），30 秒的重畫之後焦點留在原本的開關上。
  - 這一欄不能排序、不能過濾。
- **關掉的列**：變淡、整列加刪除線（開關與「修改」「刪除」按鈕除外）；每一格仍顯示**實際**的數字，「檢查」欄也是實際的。
- **因為排除而超賣的列**（`whatIf.oversold`）：開關旁邊標「⚠ 試算超賣」，滑鼠提示「前面的買入被排除，試算時這筆賣出超過當時的股數；要看沒有這些操作的結果，可以把這筆也關掉」。不自動關。
- **日期過濾**：「日期」表頭也加 Excel 式過濾（`FILTER_FIELDS.Transactions` 加 `date`），做法和「類型」「Ticker」完全相同（值與筆數、全選、空白、搜尋框、只列符合其他欄過濾的值、藍色漏斗、清除過濾）。值照現有的排序規則由舊到新。
- **條件列**加：
  - 「顯示中的列全部排除」：把目前表格顯示的每一列（套用過濾之後）加進排除清單，已經排除的不變。不跳確認（可以一鍵恢復）。沒有顯示任何列、或顯示的列都已經排除時停用。
  - 「全部恢復計入」：清空排除清單（不只顯示中的列）。排除清單是空的時候停用。
  - 試算模式時顯示「已排除 N 筆」；有 `whatIf.oversold` 時再顯示「⚠ 試算超賣 K 筆」。
- 「顯示 N / 共 M 筆」、排序、過濾、新增、修改、刪除都和現在相同。

### 5. 網頁：總覽（試算模式）

1. **試算說明區塊**（最上方，總資產之前）：
   - 第一行「試算中：已排除 N 筆交易」，旁邊一個「全部恢復計入」按鈕。
   - 固定的說明兩行：
     - 「差額 ＝ 實際 − 試算：被排除的交易讓這個數字多了多少（負數是少了多少）。」
     - 「關掉入金、出金：總資產、現金餘額、累計淨投入跟著變，總損益不變（總報酬率的分母是累計淨投入，所以會變）。」（Q3）
   - 有 `whatIf.oversold` 時加一行：「⚠ 超賣：前面的買入被排除，這些賣出超過當時持有的股數：AAA 2026-01-20 賣出 60 股。照樣算進試算（股數變成負的）；要看沒有這些操作的結果，把這些賣出也關掉。」每一筆是「<Ticker> <日期> 賣出 <股數> 股」，依 seq 由小到大，用「、」分隔；股數的格式同表格的 `num`。
   - 試算有持股沒有現價（`whatIf.missingPrices` 不是空的）時加一行：「試算的持股沒有現價，試算的總資產等市值相關數字無法計算：BBB」（用「、」分隔）。
2. **總資產與八個數字**（總損益、總報酬率、未實現損益、已實現損益、持倉市值、現金餘額、累計淨投入、股息淨額）：每一個都依序顯示三行「實際」「試算」「差額」，每一行有文字標籤。
   - 實際、試算：格式和現在的那一格相同（總資產 `usd`、總損益等 `signed`、總報酬率 `pct`）。
   - 總資產的「約 NT$」：實際與試算各自顯示（`dashboard.totalTwd`、`whatIf.dashboard.totalTwd`）；差額不顯示台幣。
   - 差額（金額）：實際 − 試算，四捨五入到 2 位小數，正數加「+」，例如 `+$49.40`、`-$600.60`；四捨五入後是 0 時顯示 `$0.00`（沒有正負號）。
   - 差額（總報酬率）：(實際 − 試算) × 100，2 位小數，加「個百分點」，例如 `+0.52 個百分點`、`-0.20 個百分點`、`0.00 個百分點`。
   - 實際或試算是 null（沒有現價）→ 那一行與差額顯示「—」。
   - 顏色：總資產與原本就有顏色的四個（總損益、總報酬率、未實現損益、已實現損益）的差額依正負上色（`tone`）；其他差額不上色。
3. **走勢**：兩張圖維持實際的紀錄，`走勢` 標題下加一行說明「走勢與每月資金流是實際的紀錄，不受排除影響」。
4. **持股**：標題改成「持股（試算）」，兩張圖（持倉市值、各檔總損益）改用 `whatIf.holdings`，其他規則（只畫股數 > 0 且有市值的、總損益絕對值 ≥ 0.5 才畫）不變。
5. **每月資金流**：維持實際的紀錄。

### 6. 網頁：Holdings 分頁（試算模式）

- 上方顯示和總覽相同的試算說明區塊（Q4），再加一行「下表是試算的數字；「試算」欄標示有交易被排除的股票」。
- 表格的資料改用 `whatIf.holdings`；「沒有現價」的標示改用 `whatIf.missingPrices`；「只顯示目前持有的股票」看試算的股數（≠ 0）；Ticker 過濾的值也來自試算的列。
- 表格最前面多一欄「試算」（只在試算模式出現）：
  - `affected` 裡的股票：「排除 N 筆」（N ＝ `excluded`），`oversold` 是 true 時再加「、⚠ 超賣」；整列加底色標示。
  - 其他股票：空白。只是配置比例跟著總市值變的股票不標示。
- 「顯示 N / 共 M 檔」、排序、過濾的規則不變。

### 7. 其他分頁與功能

- Cash Flow、Performance、Daily Assets、Settings、現價：不論有沒有排除都和現在完全相同（實際的數字）。
- 頁首狀態列、警告列（最上層的 `missingPrices`、`warnings`、並行期比對）照實際的資料，和現在相同；只多了第 3 節的兩則警告。
- 記帳（新增、修改、刪除、超賣確認、第一次記帳確認）、匯出 xlsx：和現在完全相同，送出與算出的都是實際的帳本。
- **沒有排除時**：除了 Transactions 多了「計入」欄、日期過濾、兩個按鈕，所有畫面、送出的請求都和現在完全相同。
- 直接點開檔案（`file:`）的離線檢視：不做（範圍外），畫面不變。

### 8. 測試與網頁檔的規則

- `PortfolioWebPageTest`：
  - `method:` 允許的位置加第三處 `fetch('/api/ledger/what-if', { method: 'POST'`；並檢查網頁含 `fetch('/api/ledger/what-if', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: `。
  - 新增：網頁不含 `localStorage`、`sessionStorage`。
  - 其他規則（CSP、只 fetch `'/api/` 開頭、不連外部網址）不變，網頁不能為了這個需求放寬。
- `LocalOnlyFilter`、`LedgerWebController`、`LedgerApi` 的 Javadoc，網頁第 9 節開頭「讀帳本只用 GET」的註解，跟著改。

### 9. 文件：`TRADING_GUIDE.md` §2.13

- 「看到什麼」的排序與過濾：Transactions 的日期也可以過濾（「類型與 Ticker」改成「日期、類型與 Ticker」）。
- 新增一節 `#### 排除交易試算（如果沒有做這幾筆交易）`，放在「看到什麼」那一段之後、「怎麼記帳」之前，寫：
  - 用途：例如「如果 12/4 沒有操作，資產現在應該是多少」。
  - 怎麼用：Transactions 每一列最前面的「計入」開關；用日期過濾選出某一天，按「顯示中的列全部排除」；「全部恢復計入」。
  - 怎麼算：關掉的交易當作沒發生，其他交易照帳本順序重算（平均成本、已實現損益、現金都跟著變）；BUY、SELL、DIVIDEND、DEPOSIT／WITHDRAW、INTEREST／FEE／TAX 各自的效果（第 1 節）；數字由主程式算。
  - 用的是**現在的價格**，不是當天的收盤價：關掉賣出等於股票一直留到今天；關掉買入等於那筆錢一直放在現金（沒有利息，也不會拿去買別的）。關掉入金後現金可能是負的。
  - 總覽怎麼看：實際／試算／差額，差額 ＝ 實際 − 試算；持股的兩張圖是試算，走勢與每月資金流是實際；關掉入金、出金的說明（第 5 節的文字）。
  - Holdings 的「試算」欄；「⚠ 超賣」與「⚠ 試算超賣」是什麼、怎麼處理（把後面的賣出也關掉，程式不會自動關）。
  - 排除清單只在這個網頁分頁裡：30 秒自動更新保留；重新整理網頁後全部恢復計入；跟著那一筆交易走（補記較早的交易不會排錯列）；被刪除、或在別的分頁被改過的交易自動恢復計入；在這個網頁修改被排除的交易，存檔後照樣排除。
  - 不影響：帳本內容、買賣訊號、Telegram、每日總資產自動記錄、匯出 xlsx、現價排程；Cash Flow、Performance、Daily Assets 也照實際。
  - 只在由主程式開啟（`http://localhost:8080/`）時有；離線檢視沒有。主程式是舊版時會顯示「主程式還不支援排除交易試算：請重新啟動主程式」。
- 「只有本機的網頁能寫入」：試算介面也是 POST JSON，和記帳、匯出一樣只接受這個網頁送出的請求；它只讀、不寫入任何東西。
- 第 9 節不用改（沒有新的設定）。`README.md` 不用改。

## 範圍外

- 用歷史收盤價或「那一天的總資產」試算；模擬「沒買的錢拿去做別的事」。
- 把試算結果存起來、匯出、寄 Telegram；主程式記住排除清單；跨分頁或重新整理後保留。
- 自動把超賣的賣出一起關掉。
- Transactions 依「計入」排序或過濾；Transactions 顯示試算的計算欄（交易前後股數、均價、已實現損益、現金流、檢查都維持實際）。
- 走勢、累計已實現損益、每月資金流、Cash Flow、Performance、Daily Assets 的試算版本。
- 離線檢視（`file:`）。
- 改 `LedgerCalculator` 的計算規則、`application.yml`、Excel 報表、Telegram 訊息。

## 驗收條件

### 共同測試資料

- **範例帳本**：`LedgerTestDatabases.sample`（虛構）。Transactions 共 13 筆，seq 1～13：

| seq | 日期 | 類型 | Ticker | 股數 | 成交價 | 金額 | 手續費 | 稅 | 現金流 |
|---|---|---|---|---|---|---|---|---|---|
| 1 | 2026-01-02 | DEPOSIT | | | | 10000 | | | 10,000 |
| 2 | 2026-01-05 | BUY | AAA | 100 | 10 | | 1 | | −1,001 |
| 3 | 2026-01-12 | BUY | AAA | 50 | 12 | | 0.6 | | −600.6 |
| 4 | 2026-01-20 | SELL | AAA | 60 | 13 | | 0.78 | 0.02 | 779.2 |
| 5 | 2026-02-03 | DIVIDEND | AAA | | | 9 | | 2.7 | 6.3 |
| 6 | 2026-02-10 | BUY | BBB | 10.5 | 20 | | 0.21 | | −210.21 |
| 7 | 2026-02-17 | WITHDRAW | | | | 500 | | | −500 |
| 8 | 2026-02-20 | FEE | | | | 5 | | | −5 |
| 9 | 2026-02-23 | TAX | | | | −3 | | | −3 |
| 10 | 2026-02-25 | INTEREST | | | | 1.5 | | | 1.5 |
| 11 | 2026-03-02 | BUY | CCC | 10 | 5 | | 0.05 | | −50.05 |
| 12 | 2026-03-03 | SELL | CCC | 10 | 6 | | 0.06 | | 59.94 |
| 13 | 2026-03-05 | SELL | BBB | 10.5 | 22 | | 0.231 | | 230.769 |

  - 股票清單 AAA（目標配置 0.6、沒有手動價格）、BBB（目標配置 0.4、**手動價格 21**）；CCC 不在股票清單。`prices` 表 AAA 13、BBB 20。手續費率 0.001，有效匯率 32。
  - **實際**的 Dashboard：持倉市值 1,170、現金餘額 8,707.849、總資產 9,877.849、累計淨投入 9,500、總損益 377.849、總報酬率 0.0397735789…（377.849 ÷ 9,500）、未實現損益 209.04、已實現損益 159.119、股息淨額 6.3、總資產 (TWD) 316,091.168。AAA 持有 90 股、平均成本 10.677333…（1,601.6 ÷ 150）；BBB 0 股。
- **請求**：MockMvc（同 `LedgerApiTest`），`Host: localhost:8080`、`Origin: http://localhost:8080`、`Content-Type: application/json`，`Clock` 同 `LedgerApiTest`。
- 數字容許誤差 1e-6。**資料庫不變** ＝ 檔案位元組相同、`LedgerTestDatabases.dump` 相同、`revision` 相同、備份資料夾沒有新檔。
- **log 檢查**：log 不能有 `AAA`、`BBB`、`CCC`、`8707.849`、`9877.849`、`9828.449`。

### 主程式（`mvn test`）

- AC-1：排除買入，`{"exclude":[3]}` →
  - `whatIf.excluded` `[3]`、`ignored` `[]`、`oversold` `[]`、`missingPrices` `[]`、`affected` `[{"ticker":"AAA","excluded":1,"oversold":false}]`。
  - `whatIf.dashboard`：marketValue 520、cash 9,308.449、totalUsd 9,828.449、netDeposits 9,500、totalProfit 328.449、totalReturn 0.0345735789…（328.449 ÷ 9,500）、unrealized 119.6、realized 199.159、dividends 6.3、totalTwd 314,510.368、effectiveRate 32。
  - `whatIf.holdings` 的 AAA：shares 40、averageCost 10.01、price 13、costBasis 400.4、marketValue 520、unrealized 119.6、netUnrealized 119.08、unrealizedReturn 0.2987012…（119.6 ÷ 400.4）、realized 178.6、dividends 6.3、totalProfit 304.5、allocation 1、allocationGap 0.4、marketValueTwd 16,640；exchange、name、strategy、targetAllocation、note 和最上層 `holdings` 的 AAA 相同。
  - BBB：shares 0、price 21、marketValue 0、realized 20.559、totalProfit 20.559、allocation 0、allocationGap −0.4。
- AC-2：排除賣出，`[4]` →
  - AAA：shares 150、averageCost 10.677333…、costBasis 1,601.6、marketValue 1,950、unrealized 348.4、realized 0、dividends 6.3、totalProfit 354.7。
  - dashboard：marketValue 1,950、cash 7,928.649、totalUsd 9,878.649、totalProfit 378.649、unrealized 348.4、realized 20.559。
  - `affected` 是 AAA，`excluded` 1。
- AC-3：排除入金、出金：
  - `[7]`（WITHDRAW 500）→ cash 9,207.849、totalUsd 10,377.849、netDeposits 10,000、**totalProfit 377.849（和實際相同）**、totalReturn 0.0377849；marketValue、unrealized、realized、dividends 和實際相同；`whatIf.holdings` 每一檔每一欄都和最上層 `holdings` 相同；`affected` `[]`。
  - `[1]`（DEPOSIT 10000）→ cash −1,292.151、totalUsd −122.151、netDeposits −500、totalProfit 377.849、totalReturn −0.755698、totalTwd −3,908.832。
- AC-4：其他類型：
  - `[5]`（DIVIDEND）→ cash 8,701.549、totalUsd 9,871.549、totalProfit 371.549、dividends 0；AAA 的 dividends 0、totalProfit 347.6；`affected` 是 AAA，`excluded` 1。
  - `[8, 9, 10]`（FEE、TAX、INTEREST）→ cash 8,714.349、totalUsd 9,884.349、totalProfit 384.349；`whatIf.holdings` 和最上層相同；`affected` `[]`。
- AC-5：超賣：
  - `[2]`（BUY AAA 100）→ `oversold` `[4]`；`affected` `[{"ticker":"AAA","excluded":1,"oversold":true}]`；AAA：shares −10、averageCost 0、marketValue −130、realized 58.48、dividends 6.3；dashboard：cash 9,708.849、marketValue −130、totalUsd 9,578.849、totalProfit 78.849。最上層 `transactions` 的 seq 4 的 `check` 仍是 null。
  - `[11]`（BUY CCC，CCC 不在股票清單）→ `oversold` `[12]`、`affected` `[]`；cash 8,757.899、totalUsd 9,927.899；`whatIf.holdings` 和最上層相同。
  - **實際就超賣的不列**：先用網頁寫入（`allowOversell`）加 `{"date":"2026-03-06","type":"SELL","ticker":"BBB","shares":1,"price":20,"fee":0}`（seq 14，實際的 `check` 是「⚠ 超賣」）→
    - `[3]` → `oversold` `[]`；
    - `[6]`（BUY BBB）→ `oversold` `[13]`（不含 14），`affected` `[{"ticker":"BBB","excluded":1,"oversold":true}]`。
- AC-6：清單的處理：
  - `[4, 3, 3, 99]` → `excluded` `[3, 4]`、`ignored` `[99]`；AAA：shares 100、averageCost 10.01、costBasis 1,001、marketValue 1,300、unrealized 299、realized 0；dashboard：cash 8,529.249、totalUsd 9,829.249、realized 20.559；`affected` 是 AAA，`excluded` 2。
  - `[]` → `excluded` `[]`、`ignored` `[]`、`oversold` `[]`、`affected` `[]`、`missingPrices` `[]`；`whatIf.dashboard` 等於 `dashboard`、`whatIf.holdings` 等於 `holdings`（JSON 相等）。
  - `[1, 2, …, 13]` → dashboard 的 marketValue、cash、totalUsd、netDeposits、totalProfit、totalReturn、unrealized、realized、dividends、totalTwd 都是 0；每一檔的 shares 都是 0；`oversold` `[]`。
  - `[99]` → `excluded` `[]`、`ignored` `[99]`，其他同 `[]`。
- AC-7：試算才出現的沒有現價：股票清單 BBB 的手動價格清空、`prices` 表刪掉 BBB →
  - `GET`：`missingPrices` `[]`，totalUsd 9,877.849（BBB 實際 0 股）。
  - `[13]` → `whatIf.missingPrices` `["BBB"]`；`whatIf.dashboard` 的 marketValue、totalUsd、totalProfit、totalReturn、unrealized、totalTwd 是 null，cash 8,477.08、netDeposits 9,500、realized 138.56、dividends 6.3；BBB：shares 10.5、price null、marketValue null；最上層 `missingPrices` `[]`、`dashboard.totalUsd` 9,877.849。
- AC-8：同一個快照、唯讀、不留狀態：
  - 試算回應去掉 `whatIf` 之後，和同一個資料庫、同一個 `Clock` 的 `GET /api/ledger` 回應 JSON 相等（鍵的順序也相同），`whatIf` 是最後一個鍵。
  - 讀取來源是 xlsx、並行期比對開著（`LedgerApiCompareTest` 的設定）時，試算回應的 `compare` 和 `GET` 的相同。
  - AC-1～AC-7 的每一次請求之後**資料庫不變**。
  - 依序做 `GET` → 試算 `[3]` → `GET`：兩次 `GET` 的回應 JSON 相等。
  - `GET /api/ledger` 的回應沒有 `whatIf` 這個鍵；既有的 `LedgerApiTest`、`LedgerApiCompareTest`、`LedgerWebServerTest` 全部通過。
  - 成功的試算請求不產生 log（之前沒有失敗過時；失敗後第一次成功照 `LedgerProblemLog` 記恢復，同 `GET`）；通過 log 檢查。
  - QA 讀程式碼確認：`LedgerApi`、`LedgerWebController` 沒有保存排除清單的欄位；試算的程式沒有用到 Telegram、`SignalLog`、寫入資料庫的方法。
- AC-9：請求格式錯誤 → 400，回應只有 `error` 一個鍵，**資料庫不變**：

| 內容 | `error` |
|---|---|
| `{}`、`{"exclude":3}`、`{"exclude":null}`、`{"exclude":["3"]}`、`{"exclude":[3.5]}`、`{"exclude":[3.0]}`、`{"exclude":[0]}`、`{"exclude":[-1]}`、`{"exclude":[2147483648]}`、`{"exclude":[3],"revision":1}` | `內容要是 {"exclude": [seq, …]}，seq 是 1 以上的整數` |
| `[3]` | `內容要是 JSON 物件` |
| `{"exclude":[3],"exclude":[4]}`、`{"exclude":[3]} x`、`not json` | `內容不是正確的 JSON` |
| 超過 64 KB（例如 `{"exclude":[1,1,1,…]}`） | `內容太大` |

- AC-10：`LocalOnlyFilter`（同 `LedgerEditSecurityTest` 的寫法），每一項都不含帳本資料、**資料庫不變**；405、403、415 的內容是 JSON 錯誤（`{"error": "..."}`），404 和其他網址相同：
  - `GET`、`PUT` `/api/ledger/what-if` → 405，`Allow: POST`。
  - 沒有 `Origin`、`Origin: null`、`http://evil.example`、`https://localhost:8080`、`http://localhost:9999`、`http://127.0.0.1:8080`（Host 是 `localhost:8080`）→ 403。
  - `Content-Type: text/plain`、沒有 `Content-Type` → 415。
  - `Host: evil.example` → 403。
  - `/api/ledger/what-if/`、`/api/ledger/WHAT-IF` → 404。
  - 每個回應都有 `X-Frame-Options: DENY`。
- AC-11：資料庫有問題、非預期的例外：
  - 資料庫不存在 → 503，`error` 和同一個情況的 `GET` 相同；沒有建立任何檔案。
  - `user_version` 5 → 503，檔案位元組不變。
  - 計算時丟出 `RuntimeException`（換掉 `calculate` 的測試替身）→ 503，`error` 是 `UNEXPECTED`；連續兩次只有一行 WARN，只有例外的類別；通過 log 檢查。

### 網頁（QA 讀程式碼；`PortfolioWebPageTest` 的部分要通過 `mvn test`）

下面的數字都用範例帳本，畫面文字以第 4～6 節為準。

- AC-12：`PortfolioWebPageTest` 照第 8 節更新後通過；網頁沒有新增 `'/api/` 以外的 `fetch(`、沒有新增其他 `method:`、不含 `localStorage`、`sessionStorage`；CSP 那一行不變。
- AC-13：Transactions：
  - 每一列最前面有「計入」勾選框，預設勾起來；取消勾選 → 那一列變淡、加刪除線，其他格的數字不變；馬上送出 `POST /api/ledger/what-if`，`exclude` 是被取消勾選的 seq。
  - 「日期」表頭有過濾按鈕：範例帳本列出 13 個日期（每個 1 筆），由舊到新；勾 2026-01-12、2026-01-20 → 顯示 2 筆 → 按「顯示中的列全部排除」→ seq 3、4 被排除，條件列顯示「已排除 2 筆」，總覽的試算總資產是 `$9,829`、差額 `+$48.60`。
  - 「全部恢復計入」→ 排除清單清空，改回 `GET`。
  - 沒有排除時「全部恢復計入」停用；顯示的列都已經排除時「顯示中的列全部排除」停用。
- AC-14：總覽，排除 seq 3：
  - 最上方「試算中：已排除 1 筆交易」、「全部恢復計入」按鈕、第 5 節的兩行固定說明。
  - 總資產：實際 `$9,878`（約 NT$316,091）、試算 `$9,828`（約 NT$314,510）、差額 `+$49.40`。
  - 八個數字（實際／試算／差額）：

| 項目 | 實際 | 試算 | 差額 |
|---|---|---|---|
| 總損益 | `+$378` | `+$328` | `+$49.40` |
| 總報酬率 | `+3.98%` | `+3.46%` | `+0.52 個百分點` |
| 未實現損益 | `+$209` | `+$120` | `+$89.44` |
| 已實現損益 | `+$159` | `+$199` | `-$40.04` |
| 持倉市值 | `$1,170` | `$520` | `+$650.00` |
| 現金餘額 | `$8,708` | `$9,308` | `-$600.60` |
| 累計淨投入 | `$9,500` | `$9,500` | `$0.00` |
| 股息淨額 | `$6` | `$6` | `$0.00` |

  - 「走勢」下有「走勢與每月資金流是實際的紀錄，不受排除影響」，兩張走勢圖與每月資金流的資料和沒有排除時相同。
  - 「持股（試算）」：持倉市值圖 AAA 是 520（40 股）；各檔總損益圖 AAA 304.5、BBB 20.559（試算的數字）。
  - 排除 seq 7 → 總損益的差額 `$0.00`，總資產、現金餘額、累計淨投入的差額 `-$500.00`，總報酬率的差額 `+0.20 個百分點`。
- AC-15：超賣，排除 seq 2：
  - 總覽說明區塊有「⚠ 超賣：前面的買入被排除，這些賣出超過當時持有的股數：AAA 2026-01-20 賣出 60 股。照樣算進試算（股數變成負的）；要看沒有這些操作的結果，把這些賣出也關掉。」
  - Holdings 的 AAA「試算」欄是「排除 1 筆、⚠ 超賣」。
  - Transactions 的 seq 4 開關旁有「⚠ 試算超賣」，開關仍是勾起來的；條件列有「⚠ 試算超賣 1 筆」。
  - 再把 seq 4 也關掉 → 超賣的提示與標示都消失，試算總資產 `$9,580`（AAA 50 股 × 13 ＋ 現金 8,929.649 ＝ 9,579.649）。
- AC-16：Holdings，排除 seq 13：
  - 上方有試算說明區塊與「下表是試算的數字…」那一行。
  - 勾「只顯示目前持有的股票」時列出 AAA、BBB；BBB：持有股數 10.5、平均成本 20.02、現價 21.00、市值 220.50、配置比例 15.86%；AAA 的配置比例 84.14%。
  - 「試算」欄：BBB「排除 1 筆」並有底色，AAA 空白。
  - 試算才出現的沒有現價（AC-7 的資料）：BBB 的現價格顯示「沒有現價」，總覽說明區塊有「試算的持股沒有現價…：BBB」，試算的總資產與差額是「—」。
- AC-17：狀態（每一項各自從範例帳本開始）：
  - 排除 seq 3 後等 30 秒自動更新：仍是排除狀態，送出的是 `POST /api/ledger/what-if`，`exclude` `[3]`。
  - 重新整理網頁 → 全部計入，只送 `GET`。
  - 在**另一個分頁**新增 `2026-01-03 DEPOSIT 1`（原本 seq 3 的 2026-01-12 BUY AAA 變成 seq 4）→ 下一次更新後仍排除 2026-01-12 BUY AAA（`exclude` `[4]`），「已排除 1 筆」，總資產差額仍是 `+$49.40`。
  - 在這個網頁修改被排除的 seq 4（SELL AAA）的備註並存檔 → 仍然排除；刪除被排除的一列 → 排除清單拿掉它，清單空了就回到一般畫面。
  - 在另一個分頁修改被排除那一筆的股數 → 下一次更新後那一筆恢復計入。
  - 試算請求回 404（舊版主程式）→ 警告列「主程式還不支援排除交易試算：請重新啟動主程式」，畫面保留；按「全部恢復計入」→ 改回 `GET`，警告消失。
  - 連續快速切換三個開關 → 最後畫面上的試算對應最後的開關狀態（`whatIf.excluded` 等於排除清單），等待時第一行有「（更新中…）」。
- AC-18：沒有排除時：
  - 只送 `GET /api/ledger`，不送試算請求。
  - 總覽、Holdings、Cash Flow、Performance、Daily Assets、Settings、現價的畫面和改版前相同；Transactions 只多了「計入」欄、日期過濾與兩個按鈕。
  - 有排除時，Cash Flow、Performance、Daily Assets、Settings、現價也和沒有排除時相同；記帳、匯出照常。
- AC-19：離線檢視（`file:`）沒有「計入」欄、按鈕與試算畫面，和現在相同。

### 文件與整體

- AC-20：`TRADING_GUIDE.md` §2.13 照第 9 節更新：日期過濾、新的「排除交易試算」一節（第 9 節列的每一項都有）、「只有本機的網頁能寫入」提到試算介面。第 9 節、`README.md` 不變。
- AC-21：`mvn test` 全部通過（結束碼 0），dev-notes 寫出 `grep -h "Tests run:" target/surefire-reports/*.txt` 的合計。新增的測試放在 `src/test/java` 對應的套件（建議 `web/LedgerWhatIfTest`；`LocalOnlyFilter` 的部分可以加在 `LedgerEditSecurityTest`）。

## 影響範圍

- 類別：
  - `service/ledger/LedgerApi`：新增試算（讀一次快照、算實際與試算、組 `whatIf`）；`build()` 的實際部分共用。
  - `web/LedgerWebController`：新增 `POST /api/ledger/what-if`，請求格式檢查與錯誤處理。
  - `web/LocalOnlyFilter`：開放 `/api/ledger/what-if`，套用 POST、Origin、Content-Type 檢查。
  - `service/ledger/LedgerCalculator`：原則上不改。
  - `reports/portfolio-now.html`：排除清單的狀態、試算請求、Transactions 的開關與日期過濾與按鈕、總覽與 Holdings 的試算畫面。
- 測試：新增試算介面的測試；`LedgerEditSecurityTest`（或新的類別）加試算介面的 Origin、Content-Type、方法檢查；`PortfolioWebPageTest` 照第 8 節改。
- 設定：無（`application.yml` 不變）。
- 訊息與報表：Telegram、Excel 都不變。
- 文件：`TRADING_GUIDE.md` §2.13。

## 待確認問題

- **Q1 seq 會重新編號：排除清單要「跟著交易走」**
  - 背景：你說的「已經不存在的 seq 自動拿掉」假設 seq 固定。但網頁每次記帳都會把整張表的 seq 重新編成 1、2、3…：補記一筆較早的交易，後面每一列的 seq 都加 1。只記 seq 的話，排除的會悄悄變成前一列。
  - 選項：
    - A（建議，已寫進第 3 節）：網頁記住被排除交易的內容，seq 變了就找回同一筆；找不到（被刪除或在別的分頁被改過）才拿掉。在這個網頁修改被排除的交易，存檔後照樣排除。
    - B：交易明細有任何變動（任何新增、修改、刪除）就全部恢復計入，顯示一行提示。最簡單，但記一筆今天的交易也會清掉。
    - C：照 seq，不處理。不建議：補記較早的交易後會排錯列，而且畫面看不出來。
- **Q2 差額的方向**（建議：實際 − 試算）
  - 實際 − 試算 ＝「被排除的交易讓數字多了多少」：例如差額 −200 代表那天的操作讓資產少了 200，紅色。
  - 另一個選項是試算 − 實際（＝「不操作的話會多多少」）。不論選哪一個，畫面都會寫出公式。
- **Q3 入金、出金的說明文字**（建議改成精確的版本）
  - 你給的說法是「只改變總資產與累計淨投入，不改變總損益」，但現金餘額也會變，總報酬率的分母變了也會變。
  - 建議改成：「關掉入金、出金：總資產、現金餘額、累計淨投入跟著變，總損益不變（總報酬率的分母是累計淨投入，所以會變）。」在試算模式的總覽一直顯示。
- **Q4 你沒有提到、我加上去的畫面**（建議全部保留，都很小）
  - Holdings 上方也顯示「試算中：已排除 N 筆交易」與「全部恢復計入」：Holdings 換成試算的數字，沒有提示容易誤會。
  - Transactions：因為排除才超賣的賣出，開關旁邊標「⚠ 試算超賣」，方便找到要一起關掉的那幾筆；條件列顯示「已排除 N 筆」。
  - 總覽的「（更新中…）」；舊版主程式時的「主程式還不支援排除交易試算：請重新啟動主程式」。
  - 「顯示中的列全部排除」不跳確認：沒有過濾時會排除全部交易，但可以一鍵恢復。
- **Q5 「受影響的股票」與「超賣」怎麼算**（建議如下）
  - 受影響：有 BUY、SELL、DIVIDEND 被排除的股票，Holdings 標「排除 N 筆」。只因為總市值變了、配置比例跟著變的股票不標；有 Ticker 的 FEE、TAX、INTEREST 不影響那一檔的持股數字，也不標。
  - 超賣：只列「因為排除才超賣」的賣出。實際就已經超賣的列（例如匯入時就有的）不列，避免和這次的排除無關的提醒。
- **Q6 開發中會影響你正在用的網頁**（請知悉）
  - 這次在 `master` 直接開發。主程式每次都重新讀網頁檔，所以 DEV 改了 `reports/portfolio-now.html` 之後，你開著的網頁重新整理就是新版，但 IntelliJ 裡的主程式要重新啟動才有試算介面。在那之前，沒有排除時照常可用；打開開關會顯示「主程式還不支援…」。
  - 建議：完成後重新啟動 IntelliJ 的主程式，再照下面「合併後請使用者確認」實際用一次。

## 合併後請使用者確認

1. 重新啟動主程式，開 `http://localhost:8001/`（你的埠）。
2. Transactions 用日期過濾選出某一天，按「顯示中的列全部排除」，到總覽看實際／試算／差額；到 Holdings 看標示。
3. 補記一筆較早的交易或重新整理網頁，確認排除清單的行為和第 3 節相同；按「全部恢復計入」後畫面和原本相同。

## 變更紀錄
- 2026-12-06 初版
