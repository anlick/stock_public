# 開發紀錄：美股帳本改用 SQLite：階段 3「匯出 xlsx」

## 進度（接續用）

- 2026-12-04 第 1 段：完成需求 0 的範本核對（第 1～7、9 項）。第 8 項要等 Java 計算器寫好才能做。發現兩處和規格的假設不同，回 `NEED_CLARIFICATION`。
- 2026-12-04 SD／使用者回覆：Q4-6 定案（起點列）；Q4-5 使用者選 B（擋住的列符合三個條件時自動往下搬，不符合才 409）。spec 已更新，照最新版做。
- 2026-12-04 第 2 段：開始寫程式（計算器 → 延伸 → 匯出 → 介面 → 網頁 → 文件）。
  - 完成：`LedgerFormulaEngine`（＋ 18 個單元測試，含範本自我核對 7,148 格、不一致 0、不支援 0）、`LedgerFormulaText`、`LedgerRegionExtender`（含 Q4-5 的整段往下搬）、`LedgerExporter`、`LedgerExportException`；`LedgerCalculator` 月份數、`LedgerApi` 快照與 warnings、`LedgerWorkbookReader.layout`、`LocalOnlyFilter` 白名單。編譯通過。
  - 完成：介面 `POST /api/ledger/export`（`LedgerWebController`）、`application.yml`、既有測試的建構子；`LedgerExporterTest`（AC-3～AC-12、AC-15、AC-16，20 個，全過）。
  - 完成：`LedgerExporterExtendTest`（AC-13～AC-13C，21 個）、`LedgerRegionRulesTest`（AC-17A）、`LedgerExportWebTest`（AC-1、AC-2、AC-14）、AC-13D（`LedgerCalculatorTest`、`LedgerApiTest`、`LedgerCheckerTest`）、網頁匯出按鈕與 `PortfolioWebPageTest`。
  - 完成：文件（TRADING_GUIDE §2.8、§2.12、§2.13、§9，README 第 4、5 節）。
  - 完成：AC-20（真實帳本副本，結果見下面「AC-20」）。副本、暫存資料庫、匯出檔與暫時測試都已刪除。
  - 完成：全部測試重跑（清掉舊的 surefire 報告後）724 個，失敗 0、錯誤 0、略過 2，結束碼 0。**實作完成，等 QA。**
- 核對用的是 `portfolio-now-template.xlsx` 複製到 scratchpad 的副本（Python 讀 XML），repo 裡的範本沒有動。

## 已解決的待確認

1. Settings 股票清單下面的「資料來源與限制」：spec Q4-5，使用者選 B（自動往下搬）。
2. Daily Assets 條件格式 `D7:D496`、`E7:E496`：spec Q4-6，範圍延伸規則第 1 項改用「起點列」。

以下是第 1 段的原文：

### 待確認（NEED_CLARIFICATION，已解決）

1. **Settings 股票清單下面不是空的**：表格 A13:J63 下面，第 64、65 列空白，第 66～70 列是「資料來源與限制」說明區（A66:D70，A66:D66 合併）。
   - 照 4.3.1「擋住的列」：股票清單最多延伸到第 65 列（52 檔），第 53 檔起匯出回 409「Settings 第 66 列有內容…」。
   - AC-13A 的測試（51 檔、52 檔、A65 寫「備註」）不受影響。
   - 建議：照規格維持 409，不改範本；TRADING_GUIDE §2.13 寫明「股票超過 52 檔時，要先把 Settings 第 66 列起的『資料來源與限制』移到別處」。使用者的帳本是否也有這一區，AC-20 會回報。
2. **第 9 項有「不延伸、要提醒」的範圍**：Daily Assets 的條件格式 `D7:D496`、`E7:E496`。
   - 第一個資料列是第 6 列，但「較前一日增減」第一天沒有前一日，公式與條件格式都從第 7 列開始。照規則的第 1 項（起始列 ≤ 第一個資料列）它們不會延伸，每次 Daily Assets 延伸都會提醒這 2 處，新的列沒有正負顏色。
   - 建議：第 1 項改成「起始列 ≤ 第一個資料列，或 ≤ 這個區域公式欄最早有公式的列」。範本只有 Daily Assets 受影響（第 7 列）；其他區域最早的公式列就是第一個資料列。AC-17A 加一條測試。
   - 選項：照規格，每次延伸都提醒這 2 處。

## 需求 0：範本核對（`portfolio-now-template.xlsx`）

工作表：Dashboard、Holdings、Transactions、Cash Flow、Performance、Settings、LivePrices、Daily Assets。公式格共 7,149 格（Dashboard 167、Holdings 966、Transactions 4,500、Cash Flow 216、Performance 168、Settings 151、Daily Assets 981）。

### 1. 函數與語法
- 用到的函數：IF、IFERROR、OR、AND、SUM、SUMIFS、LOOKUP、VLOOKUP、ABS、TEXT、EDATE、EOMONTH、TODAY。全部在網頁計算器支援的範圍內。
- 陣列常數：Cash Flow G 欄 `{"FEE","TAX"}`；G6:G29 是陣列公式。
- 沒有名稱（workbook.xml 沒有 definedNames，也沒有列印範圍）、外部活頁簿參照、結構化參照、`NOW()`、`[`、`@`。

### 2. TODAY()
- 只有 `Dashboard!N3 = TODAY()`，沒有其他格直接或間接引用它。AC-9 不比的只有這一格（LivePrices 整張另外排除）。

### 3. Transactions
- 公式列第 6～505 列。8 個計算欄（N 股數變動～U 檢查）與手續費欄 I，每一列都有公式。
- 第 6 列和其他列不同：`O6 = 0`、`P6 = 0`、`T6 = O6+N6`；第 7 列起 `O = IF(D7="","",SUMIFS($N$6:N6,$D$6:D6,D7))`、`P = IF(D7="","",IFERROR(LOOKUP(2,1/($D$6:D6=D7),$Q$6:Q6),0))`、`T = IF(D7="","",O7+N7)`。
- 手續費：`I6 = G6*F6*Settings!$B$11`（成交價 × 股數 × 手續費率），沒有四捨五入。空白列與 DEPOSIT 這類沒有股數、成交價的列，結果是數字 0。
- 計算欄沒有引用上一列的單一儲存格：O、P 引用的是從第 6 列開始的範圍（`$N$6:N6` 這種，結束列是相對列號）。
- 是表格：`TransactionsTable` A5:U506（含表格自己的自動篩選 A5:U506），**比公式列多一列**。第 506 列只有 C506:E506 的格式，沒有值或公式；第 507 列以下是空的。
- 資料驗證：`C6:C506`（類型）、`E6:E506`（Exchange），清單都是寫死的文字，也是到第 506 列。
- 條件格式：`U6:U505`（`U6<>""`）。
- 影響：L ＝ 505。延伸到第 506 列時，表格與兩個資料驗證已經涵蓋第 506 列，不用改；延伸到第 507 列以後，它們的結束列 506 落在 L～L′−1，跟著延伸。

### 4. Settings 與 Holdings
- 一般設定：表頭第 5 列（設定項目／值），第 6～11 列依序是 基準幣別（USD）、換算幣別（TWD）、USD/TWD 目前匯率（空白）、USD/TWD 手動匯率、績效起始月份、手續費率（單邊）。第 12 列是「股票清單（最多 50 檔…）」標題（A12:J12 合併）。
- 設定區（第 6～11 列）**沒有**標籤與值都空白的列。AC-10g 用範本測「沒有位置」，用改過的底稿副本測「放進空列」。
- `Settings!F5 = IF(B9<>"",B9,B8)`（有效匯率）。
- 股票清單：表格 `SecuritiesTable` A13:J63（第 14～63 列，50 檔）。公式欄：C（Google Ticker）`IF(OR(A14="",B14=""),"",B14&":"&A14)`、H（即時價格）`IFERROR(VLOOKUP(A14,LivePrices!$A$2:$C$109,2,0),"")`、I（有效價格）`IF(G14<>"",G14,H14)`。資料驗證 `B14:B63`、`E14:E63`（寫死的清單）。**沒有 Ticker 下拉選單**（AC-13A 的那一項不適用）。
- **表格下面不是空的**：第 64、65 列空白，第 66～70 列是「資料來源與限制」（見待確認 1）。
- Holdings：表格 `HoldingsTable` A5:T55，下面是空的。Ticker 欄 `A6 = IF(Settings!A28="","",Settings!A28)` 是相對列號。B、C、F、P、R、T 欄引用同一列 Settings。
  - 對應（Holdings 列 → Settings 列）：6→28、7→14、8→29、9→16、10→32、11→17、12→15、13→25、14→19、15→30、16→33、17→31、18→20、19→24、20→21、21→34、22→18、23→22、24→26、25→23、26→27；27～55 → 35～63。範本本身就打亂了前 21 列的順序。
  - 來源列（引用 Settings 第 63 列）是第 55 列，就是 Holdings 的最後一列。
  - 表格外有兩格零散的公式：`U21 = IF(A21="","",H21*Settings!$F$5)`、`V21 = IF(Settings!A34="","",Settings!J34)`，不在區域的欄（A～T）裡，延伸時不處理。
- 「配置差異」（Q 欄）只有 14 列有公式（Q7、Q9、Q11:Q14、Q18:Q20、Q22:Q26，`=O-P`）；沒有公式的 36 列：6、8、10、15、16、17、21、27～55。範例帳本的 AAA 在 Holdings 第 7 列、BBB 在第 12 列，都有公式。
- 條件格式：`I6:J55`、`N6:N55`、`Q6:Q55`（色階）、`N27:N51`（結束列在 L 之前，不相關）。

### 5. Daily Assets
- 表頭第 5 列：日期、收盤總資產 (USD)、收盤總資產 (TWD)、較前一日增減 (USD)、較前一日增減 (%)、備註。公式欄是 D、E，從第 7 列到第 496 列；第 6 列沒有公式（第一天沒有前一日）。
- 公式不是每一列相同（範本原樣）：
  - D7:D443 `IF(OR(A6="",B7="",B6=""),"",B7-B6+F7)`（引用上一列的 A，並加上備註欄）；D444:D496 `IF(OR(A444="",B444="",B443=""),"",B444-B443)`。
  - E7:E35、E52:E496 `IFERROR(IF(OR(A7="",B7="",B6=""),"",D7/B6),"")`；E36:E51 的 OR 裡是上一列的 A。
  - 新的列照 4.3.1 複製「上面最近一列有公式的那一格」，也就是第 496 列的公式。
- L ＝ 496（公式欄最後一列；範本沒有資料列）。
- 不是資料但有內容的列：**第 67 列**，備註欄 `F67 = SUM(F7:F66)`（存檔結果 0）。階段 1 匯入會列「只有備註，沒有日期與總資產」。資料超過 61 筆時，匯出會跳過這一列並提醒。
- 條件格式：`D7:D496`、`E7:E496`（見待確認 2）、`D7:D443`（結束列在 L 之前，不相關）。

### 6. Cash Flow 與 Performance
- 月份：第 6 列 `EOMONTH(Settings!$B$10,-1)+1`，第 7～29 列 `EDATE(A6,1)`，逐列加一個月，共 24 列。兩張表的第一個月與列數相同。
- 兩張表沒有互相引用。第 29 列下面都是空的。Performance B 欄（期末總資產）是輸入欄。
- 表格：`CashFlowTable` A5:I29、`PerformanceTable` A5:H29。條件格式：Performance `F6:F29`。
- Dashboard I28:J39 用單格引用 Performance 第 6～17 列（不是範圍，不延伸）。

### 7. LivePrices
- 第 1 列是表頭 `Ticker`、`CurrentPrice`、`UpdatedAt`。第 2～23 列 A 欄、H44:J56 只有格式。
- Settings 即時價格引用 `LivePrices!$A$2:$C$109`（50 格），和 README 相同。

### 8. Java 計算器重算範本
- `LedgerFormulaEngineTest.templateSelfCheck`：比對 7,148 格（公式格 7,149 減去用到 `TODAY()` 的 Dashboard!N3），不一致 0、不支援 0。

### 9. 引用會長大的區域的地方

「會延伸」以延伸到 L′ ＝ L＋1 計；結束列在 L 之後的另外寫。

| 區域（第一個資料列，L） | 會延伸 | 逐列的範圍 | 不延伸、要提醒 |
|---|---|---|---|
| Transactions（6，505） | 1,296 處：公式 1,295（明細見表下）、條件格式 `U6:U505` 1。另有結束列 506 的 3 處（表格 A5:U506、資料驗證 C6:C506、E6:E506），L′ ≥ 507 時才延伸 | 1,996 處：O7:O505 的 `$N$6:N{r-1}`、`$D$6:D{r-1}`，P7:P505 的 `$D$6:D{r-1}`、`$Q$6:Q{r-1}` | 0 |
| 股票清單（14，63） | 3 處：表格 A13:J63、資料驗證 B14:B63、E14:E63。公式裡沒有引用 Settings 的範圍（Holdings 是單格引用） | 0 | 0 |
| Holdings（6，55） | 58 處：公式 54（Dashboard A5、A9、D9、G9；Holdings O6:O55 的 `$H$6:$H$55` 50 格）、條件格式 3（I6:J55、N6:N55、Q6:Q55）、表格 A5:T55 1 | 0 | 0 |
| Daily Assets（6，496） | 0 | 1 處：`F67 = SUM(F7:F66)` | **2 處：條件格式 D7:D496、E7:E496**（待確認 2） |
| Cash Flow（6，29） | 1 處：表格 A5:I29 | 0 | 0 |
| Performance（6，29） | 2 處：表格 A5:H29、條件格式 F6:F29 | 0 | 0 |
| LivePrices（起始列 ≤ 2） | 50 處：Settings H14:H63 的 `LivePrices!$A$2:$C$109` | — | — |

Transactions 公式 1,295 處的明細（範圍 × 格數）：
- Cash Flow B～G 各 24 列，每格 `$A` 2、`$C` 1、`$S` 1；H 每格 `$A` 2、`$S` 1：6 × 96 ＋ 72 ＝ 648。
- Performance C、D 各 24 列，每格 4：192。
- Holdings D（`$N`、`$D`）、E（`$D`、`$Q`）、L（`$R`、`$D`）各 100；M（`$S`、`$D`、`$C`）150：450。
- Dashboard D5（`$S`）1、J5（`$S`、`$C` 各 2）4：5。
- 合計 648 ＋ 192 ＋ 450 ＋ 5 ＝ 1,295。

其他會引用儲存格範圍的東西：
- 圖表 2 個，都在 Dashboard：圓餅圖 `Dashboard!$M$14:$M$23`、`$N$14:$N$23`（不是會長大的區域）；長條圖「月末總資產趨勢」沒有任何數列。沒有圖表引用 Daily Assets（AC-13B 要在副本加折線圖測）。
- 沒有名稱、列印範圍、工作表層級的自動篩選（只有 Transactions 表格自己的）、樞紐分析表、走勢圖、外部連結。

## AC-20：真實帳本（手動，使用者同意 C5）

做法：只把 `G:\ws_2026\stock\portfolio-now.xlsx` 複製到 `%TEMP%` 底下新建的資料夾（repo 以外），資料庫、匯出檔都放在那裡。用一個不提交的暫時 JUnit 類別（只在設了環境變數時執行，只印格數與類別）呼叫：

1. 匯入：直接呼叫 `LedgerImporter`（`ledger-import.ps1` 經 `spring-boot:run` 執行的就是它；不經 ps1 是為了不啟動主程式、資料庫也放在暫存資料夾）。匯入核對：不一致 13 格（全部是 Holdings「配置差異」「這格沒有公式」，和階段 1 相同）、無法比對 0。
2. 價格：副本 LivePrices 有價格的列全部寫進暫存資料庫的 `prices`（用 `LedgerDatabase.writePrices`）；沒有價格的列 0。
3. 用副本當底稿匯出：成功，沒有 warnings，`extended` 空。
4. 逐格比對（比法同 AC-9，不比 LivePrices 與用到 `TODAY()` 的格子）。

結果：

- 自我核對：公式格 7,150，用到 `TODAY()` 的 1 格不比；比對 7,149 格，不一致 0、不支援 0。
- 逐格比對：比對 12,719 格，**不同 0 格**（跳過用到 `TODAY()` 的 1 格）。
- 結構：條件格式 9、資料驗證 4、表格 5、圖表 2，和副本相同（`structure` 整份相同：合併儲存格、條件格式、資料驗證、表格、圖表範圍、欄寬、名稱）。
- `differences`：13 格，全部是 Holdings「配置差異」「這格沒有公式」（預期的那幾格）。
- 需求 0 第 9 項（副本）：
  - 工作表 9 張（範本的 8 張 ＋ 自己加的 1 張）。區域的 L 和範本相同：Transactions 505、股票清單 63、Holdings 55、Daily Assets 496（起點列 7）、Cash Flow 29、Performance 29。
  - 三類範圍（以 L′ ＝ L＋1 計）：

    | 區域 | 會延伸 | 逐列的範圍 | 不延伸、要提醒 |
    |---|---|---|---|
    | Transactions | 1,296 | 1,996 | 0 |
    | 股票清單 | 3 | 0 | 0 |
    | Holdings | 58 | 0 | 0 |
    | Daily Assets | 2 | 1 | 0 |
    | Cash Flow | 1 | 0 | 0 |
    | Performance | 2 | 0 | 0 |
    | LivePrices（起始列 ≤ 2） | 50 | — | — |

  - 樞紐分析表：否；走勢圖：否；外部連結：否；名稱：0。
  - Holdings 有一列對應股票清單的最後一列：是（就是 Holdings 的最後一列）。
  - 區域下面：Transactions、Holdings、Daily Assets、Cash Flow、Performance 下面是空的（Transactions 第 506 列只是表格與資料驗證多涵蓋的一列，沒有內容）。股票清單下面有 5 列內容（從 L 往下第 3 列開始，就是範本的「資料來源與限制」），**符合**自動往下搬的三個條件（障礙 0）。
- 第 5 步（延伸實測；虛構資料：DEPOSIT／WITHDRAW 成對同金額 312 筆、虛構代號 26 檔只填 Ticker 並給價格、每日總資產接在最後一筆後面 446 筆、期末總資產比 Performance 最後一個月晚 2 個月 1 筆）：
  - **成功**（沒有 409）。
  - `extended`：Transactions 延伸 11 列、1,299 處（L′ ≥ 507，表格與兩個資料驗證也延伸，同範本）；股票清單 3 列、3 處；Holdings 3 列、58 處；Daily Assets 12 列、2 處；Cash Flow 2 列、1 處；Performance 2 列、2 處。LivePrices 沒有延伸（價格沒有超過引用的範圍）。
  - 「沒有延伸」的提醒：0 處。
  - 搬移：Settings 5 列（第 66～70 列）往下移 3 列。
  - 跳過：Daily Assets 2 列（第 67 列是範本的備註合計；另一列只有備註文字、沒有日期與總資產，階段 1 匯入也不會匯入它）。
  - `LedgerChecker` 不一致：39 格（輸入資料 0）。和第 3 步相比多 26 格，**每一格都是虛構代號那 26 檔的 Holdings「配置差異」「這格沒有公式」**：它們落在 Holdings 沒有 Q 欄公式的列（範本第 27～55 列本來就沒有，新的列照規則從第 55 列複製，也沒有）。不是計算器或延伸的錯，和第 3 步那 13 格同一個原因；在 `portfolio-now.xlsx` 把 Holdings Q 欄公式往下填滿就會消失。
  - 結構數量（條件格式 9、資料驗證 4、表格 5、圖表 2）和副本相同。
- 副本、暫存資料庫、匯入核對報表、兩個匯出檔與暫時測試類別（含編譯檔與 surefire 報告）都**已刪除**。原檔與 `data/portfolio-ledger.db` 沒有開啟寫入。

## 改動檔案

新增（`src/main/java/idv/anlick/stock/service/ledger/`）：
- `LedgerFormulaEngine.java`：公式計算器（網頁計算器的 Java 移植，規格第 3 節）。解析、重算、`TODAY()` 標記、底稿自我核對（4.2）、算不了的格子記位址與原因。
- `LedgerFormulaText.java`：公式文字的參照解析、往下複製（相對列號加列差）、Holdings 的 `shiftHoldings`、範圍文字改寫。
- `LedgerRegionExtender.java`：範圍延伸規則（4.3.1，`Rules`）、走訪每一處範圍（公式、條件格式、資料驗證、表格與自動篩選、圖表、名稱、樞紐分析表來源）、複製列、整段往下搬（Q4-5 B：`obstacles`、`moveDown`）。
- `LedgerExporter.java`：匯出流程（第 4 節）：讀底稿 → 檢查版面與自我核對 → 填輸入資料 → 延伸 → LivePrices → 重算寫存檔結果 → 輸入格公式的保留／換值 → 讀回核對 → 暫存檔改名；`Result.json()` 是 200 的回應。
- `LedgerExportException.java`：409／503 與原因類別、位址。

修改：
- `LedgerApi.java`：唯讀快照 `snapshot()`、`warnings(meta)` 抽出來給匯出共用。
- `LedgerCalculator.java`：月份數 `months()`（第 11 節，至少 24 個月、延伸到最後一個有資料的月份）。
- `LedgerChecker.java`：輸入資料不一致的備註改成常數（匯出讀回時分辨輸入與計算結果）。
- `LedgerWorkbookReader.java`：`layout()`（只找表頭，不讀資料）與四個必要設定項目的檢查；常數改成套件可見。
- `web/LedgerWebController.java`：`POST /api/ledger/export`；請求內容的檢查和寫入介面共用 `body()`。
- `web/LocalOnlyFilter.java`：白名單加 `/api/ledger/export`，和寫入介面相同的 POST／Origin／Content-Type 檢查。
- `src/main/resources/application.yml`：`stock.ledger.export.base-file`（`LEDGER_EXPORT_BASE_FILE`，預設同 `stock.portfolio-now.file-path`）。
- `reports/portfolio-now.html`：頁首「匯出 xlsx」按鈕（只有主程式提供的頁面才顯示）、`exportXlsx()`、通知內容、離線選檔說明提到匯出檔。
- `TRADING_GUIDE.md`：§2.8 匯出檔一列；§2.12 月份列不夠；§2.13「看到什麼」月份數、「匯出 xlsx」整段（含會長大的區域、往下搬、409／503 表）、本機限制與離線檢視；§9 主表與環境變數。
- `README.md`：第 4 節匯出與離線選匯出檔；第 5 節 `LEDGER_EXPORT_BASE_FILE`。
- `docs/tasks/20261204-ledger-export/dev-notes.md`：本檔。

測試：
- 新增 `service/ledger/LedgerExportFixture.java`（共用的測試資料與比對工具）、`LedgerExporterTest`（20）、`LedgerExporterExtendTest`（21）、`LedgerFormulaEngineTest`（18）、`LedgerRegionRulesTest`（7）、`web/LedgerExportWebTest`（5）。
- 修改：`LedgerCalculatorTest`（＋`monthCount`）、`LedgerCheckerTest`（＋`missingMonths`）、`LedgerApiTest`（＋`monthsFollowData`）；`PortfolioWebPageTest`（`method:` 規則改成允許記帳與匯出兩處 POST）；`LedgerEditSecurityTest`、`LedgerTestServer`、`LedgerWebServerTest` 只有建構子與 bean 清單（AC-21 允許的三類）。

## AC 對照

| AC | 實作位置 | 測試 |
|---|---|---|
| AC-1 | `LocalOnlyFilter`、`LedgerWebController#export` | `LedgerExportWebTest#urlMethodAndSecurity` |
| AC-2 | `LedgerWebController#export`（`unexpected`） | `LedgerExportWebTest#unexpected`（`ThrowingExporter` 替身） |
| AC-3 | `LedgerExporter.Run#save`、`Result.json` | `LedgerExporterTest#fileAndResponse` |
| AC-4 | `LedgerExporter`（只改輸入格與存檔結果） | `LedgerExporterTest#layout` |
| AC-5 | `LedgerExporter.Run#write`、`#settings`、`#monthlyAssets`（各表的放置：`#transactionPlacement` 等） | `LedgerExporterTest#inputs` |
| AC-6 | `LedgerFormulaEngine`、`LedgerExporter.Run#finish`（重算、寫存檔結果、輸入格公式的保留／換值） | `LedgerExporterTest#results` |
| AC-7 | `LedgerExporter.Run#check` | `LedgerExporterTest#checked` |
| AC-8 | 同上（原樣重來） | `LedgerExporterTest#roundTrip` |
| AC-9 | 同上 | `LedgerExporterTest#templateItself`（比對 11,971 格，不同 0） |
| AC-10a～h | `LedgerExporter.Run` | `LedgerExporterTest#addedTransaction`、`feeRate`、`addedStock`、`deletedStock`、`addedAssets`、`deletedTransactionOnE1`、`settingsByLabel`、`settingWithoutPlace`、`monthBeforeStart` |
| AC-11 | `LedgerExporter.Run#livePrices` | `LedgerExporterTest#prices` |
| AC-12 | `LedgerExporter.Run#export`（版面）、`#selfCheck`、`#unsupported` | `LedgerExporterTest#selfCheckMismatch`、`unusableBase` |
| AC-13 | `LedgerExporter.Run#extend`、`LedgerRegionExtender` | `LedgerExporterExtendTest`：501 筆、3,000 筆效能（約 2.7 秒）、再延伸與原樣重來 |
| AC-13A | 同上（股票清單、Holdings、往下搬） | `LedgerExporterExtendTest`：51 檔、來源列對調、對不上 409、範本 52／53 檔搬移與 E5 重來、A65 文字搬移、A65 公式 409、A65 被引用 409、資料驗證 409、Holdings A57 |
| AC-13B | 同上（Daily Assets、月份、LivePrices） | `LedgerExporterExtendTest`：Daily 492 筆與圖表、2028-06 與 2028-02 月份、Performance A30 搬移／B30 409、LivePrices 120 檔 |
| AC-13C | 同上（跳過、提醒） | `LedgerExporterExtendTest`：Daily 第 497 列、Transactions 第 12 列與第 507 列、沒有延伸的提醒、樞紐分析表 |
| AC-13D | `LedgerCalculator#months` | `LedgerCalculatorTest#monthCount`、`LedgerApiTest#monthsFollowData`、`LedgerCheckerTest#missingMonths` |
| AC-14 | `LedgerExporter#readBase`、`#open`、`Run#save`；`LedgerWebController` | `LedgerExportWebTest#unavailableFiles`、`lockedBase`（Windows）、`databaseVersions` |
| AC-15 | 只讀快照、暫存檔改名 | `LedgerExporterTest#unchanged`；`LedgerExportFixture#fails`（每個失敗的測試都檢查沒有多出檔案、資料庫與底稿不變） |
| AC-16 | `LedgerExporter#export` 的 log | `LedgerExporterTest`、`LedgerExporterExtendTest` 的 `@AfterEach noSecretsInLog`；`fileAndResponse`（一行 INFO）；`selfCheckMismatch`（409 只記類別與位址）；`LedgerExportWebTest#unexpected` |
| AC-17 | `LedgerFormulaEngine` | `LedgerFormulaEngineTest`（18 個，含範本自我核對 7,148 格） |
| AC-17A | `LedgerRegionExtender.Rules`、`LedgerFormulaText` | `LedgerRegionRulesTest`（7 個） |
| AC-18 | — | `PortfolioWebPageTest#onlyPostsToTheEditApi` |
| AC-19 | `reports/portfolio-now.html` 第 11 節 `exportXlsx`、`startServed` | QA 讀程式碼 |
| AC-20 | — | 手動，見上面「AC-20」 |
| AC-21 | — | 全部測試，結束碼 0；`ProjectTemplatesTest` 通過 |
| AC-22 | `TRADING_GUIDE.md`、`README.md` | QA 讀文件 |

## 設計取捨

- **不設 `fullCalcOnLoad`**：存檔結果都由 Java 算好、讀回核對過，Calc 打開就是正確的數字；要 Calc 重算時也會得到相同結果（AC-9、AC-20 逐格比對）。
- **`-0.0` 存成 `0.0`**：Calc 存檔不會有負零，避免逐格比對出現差異。
- **輸入格裡的公式**（手續費）：重算結果和資料庫的值相同就保留公式，不同才換成資料庫的值。範例帳本 E1 的手續費：第 7、8、9、11、16、17、18 列保留公式；第 6、10、12～15 列資料庫是空白、公式算出 0，換成空白。
- **一般設定依標籤放**，讀回核對時依「放的列」重新排序資料庫的設定再比（底稿的順序和資料庫的 seq 不一定相同）；沒有位置（提醒過）的設定、早於起始月份（提醒過）的期末總資產不列入讀回核對。
- **讀回核對的輸入資料不一致**是程式的錯（填進去的值讀回來不同），丟 `IllegalStateException`，訊息只有位址，經 `unexpected` 回 503 固定訊息。
- **跳過的列裡的公式**（例如 Daily Assets 第 67 列）不套用延伸規則，原樣保留。
- **Daily Assets 新的列**：每一欄各自找「上面最近一列有公式的那一格」複製（跳過不是資料的列），因為範本 D、E 欄的公式不是每列相同。
- **Holdings 的來源列**：Ticker 引用股票清單最後一列的那一列；有幾列時取最後一列。找不到就 409，不猜。
- **往下搬（Q4-5 B）**：三個條件看底稿原本的內容，在套用延伸規則之前判斷；「被引用」用 `use.lastRow() >= from`（引用到最後一列下面任何一列都算，因為搬完之後那些列會有內容）。
- **樞紐分析表的提醒**只在有延伸時出現（沒有延伸時範圍不會不夠）。
- **月份數**共用 `LedgerCalculator.months`，網頁、核對、匯出一致（第 11 節）。
- **計算器和網頁不同的地方**列在 `LedgerFormulaEngine` 的 Javadoc：算不了的格子不沿用存檔結果、共用公式展開、SUM 的單格參照只算數字、非有限數是 `#NUM!`、VLOOKUP 欄號的處理、文字轉數字只認十進位。

## 測試結果

- 全部測試（清掉舊的 surefire 報告後重跑）：**724 個，失敗 0、錯誤 0、略過 2**（`PortfolioPriceCsvSchedulerTest`、`PortfolioPriceUpdateSchedulerTest` 原本就略過），結束碼 0，約 2 分鐘。
  - 這次新增 74 個：`LedgerExporterTest` 20、`LedgerExporterExtendTest` 21、`LedgerFormulaEngineTest` 18、`LedgerRegionRulesTest` 7、`LedgerExportWebTest` 5，既有類別加 3 個（AC-13D）。
  - 第 2 段的進度寫 726 是把舊的 surefire 報告也算進去了；清掉之後重跑是 73 個測試類別、724 個。
- 數字：AC-9 比對 11,971 格、不同 0；3,000 筆交易匯出約 2.7 秒；AC-13A 51 檔時「這格沒有公式」37 格（範本 Holdings Q 欄沒有公式的 36 列 ＋ 新的第 56 列）；E1 的 `differences` 0。

## 給 QA

- 啟動主程式的補充驗測沒有做（要先由主 session 問過使用者）。
- 測試會比較久的：`LedgerExporterExtendTest` 約 45 秒（3,000 筆、多次匯出）、`LedgerExporterTest` 約 26 秒。
- `LedgerExportWebTest#lockedBase` 只在 Windows 執行（`FileChannel` 鎖檔）。
- 網頁（AC-19）：匯出按鈕在 `startServed()` 才顯示；`exportXlsx()` 在 `reports/portfolio-now.html` 第 11 節；通知沿用 `showNotice`（自動更新不清）。
- 文件：TRADING_GUIDE §2.13「匯出 xlsx」的 409／503 表的訊息文字照 `LedgerExporter` 的實際訊息寫。

## 修正紀錄
- （還沒有）
