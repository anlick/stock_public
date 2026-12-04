# stock — 美股警示推播系統

盯住美股觀察清單，用 Telegram 推播買賣訊號、盤前盤後警示、每日簡報與便宜區，並把報表寫成 Excel。

這份文件只說明**怎麼設定、怎麼跑起來**。各種訊息怎麼讀、參數代表什麼，請看
[TRADING_GUIDE.md](TRADING_GUIDE.md)；LibreOffice Calc 即時報價連結請看 [CALC_SETUP.md](CALC_SETUP.md)。

---

## 1. 需要的環境

| 項目 | 版本 / 說明 |
|---|---|
| JDK | 17（開發時用 Amazon Corretto 17） |
| Maven | 3.9 以上（專案沒有附 Maven Wrapper，要自行安裝；IntelliJ 內建的也可以） |
| 網路 | 需連到 `finnhub.io`、`query1.finance.yahoo.com`、`api.telegram.org` |
| 試算表軟體 | 可選。編輯 `portfolio*.xlsx` 用 Excel 或 LibreOffice Calc 皆可 |

## 2. 申請金鑰

### Finnhub API key（盤中報價、財報日）

1. 到 <https://finnhub.io/register> 註冊免費帳號。
2. 登入後在 Dashboard 複製 API key。

免費方案每分鐘 60 次，程式已依此控制呼叫頻率。

### Telegram bot token 與 chat id（推播）

1. 在 Telegram 搜尋 **@BotFather**，傳 `/newbot`，依指示取名後會拿到 bot token（格式像 `123456789:AA...`）。
2. 找到你剛建立的 bot，先隨便傳一則訊息給它（沒傳過訊息會查不到 chat id）。
3. 用瀏覽器開 `https://api.telegram.org/bot<你的 token>/getUpdates`，
   回應裡 `"chat":{"id":...}` 的數字就是 chat id。
   要推到群組時，把 bot 加進群組、在群組發一則訊息，再查一次；群組的 chat id 是負數。

## 3. 設定 `.env.local`

在專案根目錄建立 `.env.local`，內容如下（換成自己的值）：

```dotenv
FINNHUB_API_KEY=你的_finnhub_key
TELEGRAM_BOT_TOKEN=你的_bot_token
TELEGRAM_CHAT_ID=你的_chat_id
```

- 這個檔案已列在 `.gitignore`，**不要提交、不要貼給別人**。
- Spring Boot 本身**不會自動讀** `.env.local`。要靠 IntelliJ 的執行設定或啟動前先載入成環境變數，見第 6 節。

## 4. 準備資料檔

以下檔案都放在專案根目錄。除了 `stock-symbols.txt` 以外，缺檔時程式照樣啟動，只是對應功能會在 log 印警告並略過。
存檔後下一輪（約 1 分鐘內）就會生效，不用重啟程式。

這些檔案裝的是你自己的觀察清單與持股，**都列在 `.gitignore`，不會被提交**。專案只附範本 / 範例，第一次使用時複製並改名：

```powershell
Copy-Item stock-symbols.example.txt stock-symbols.txt
```

```powershell
Copy-Item muted-symbols.example.txt muted-symbols.txt
```

```powershell
Copy-Item portfolio-template.xlsx portfolio.xlsx
```

```powershell
Copy-Item portfolio-now-template.xlsx portfolio-now.xlsx
```

| 範本 / 範例（有提交） | 複製成（程式讀這個，不提交） |
|---|---|
| `stock-symbols.example.txt` | `stock-symbols.txt` |
| `muted-symbols.example.txt` | `muted-symbols.txt` |
| `portfolio-template.xlsx` | `portfolio.xlsx` |
| `portfolio-now-template.xlsx` | `portfolio-now.xlsx` |

改的是複製出來的檔案，不要直接編輯範本。

### `stock-symbols.txt`：觀察清單（必要）

每行一個代號，`#` 開頭是註解：

```text
# 觀察清單
AAPL
MSFT
NVDA
```

### `portfolio.xlsx`：自己設定的買入 / 賣出價（可選）

由 `portfolio-template.xlsx` 複製而來。只讀**第一個工作表**的前 4 列，每一欄是一檔股票（範本的「說明」工作表也有同樣的說明）：

| 列 | 內容 | 範例 |
|---|---|---|
| 1 | 股票代號 | `NVDA` |
| 2 | 緩衝百分比（空白時用 `stock.common-percentage-change`，預設 0.005） | `0.01` |
| 3 | 賣出價 | `150` |
| 4 | 買入價 | `120` |

買入價、賣出價都沒填的欄位不會監控。怎麼訂價位見 TRADING_GUIDE.md 第 2.5、5 節。

### `portfolio-now.xlsx`：目前持股與觀察名單（可選）

由空白範本 `portfolio-now-template.xlsx` 複製而來（程式只讀 `portfolio-now.xlsx` 這個檔名）。範本是一本完整的美股帳本，平常只需要填這幾個地方：

| 工作表 | 要填什麼 | 程式怎麼用 |
|---|---|---|
| `Settings` | 第 14～63 列的股票清單（最多 50 檔）：`Ticker`、`Exchange`（下拉選單）、策略等 | 清單中**未持有**的標的會收到觀察買點提醒 |
| `Transactions` | 第 6 列起每筆交易（日期、類型、Ticker、股數、成交價…），由舊到新 | `Holdings` 會自動彙總出持有股數與平均成本；持有股數 > 0 的標的會收到停損 / 停利等賣點提醒 |
| `Settings` B9～B11 | 手動匯率、績效起始月份、手續費率 | 只影響帳本本身的計算 |
| `Daily Assets` | 可選，每日收盤總資產 | 只影響帳本本身 |

`Holdings`、`Dashboard`、`Cash Flow`、`Performance` 都是公式，不用動。

程式實際只讀兩個工作表的表頭，改版面時要保留：`Holdings` 要有 `Ticker`、`持有股數`、`平均成本…` 三欄，`Settings` 要有 `Ticker` 欄。
詳細規則見 TRADING_GUIDE.md 第 2.6 節。

> **切換到網頁帳本之後**（`LEDGER_READ_FROM=sqlite`，TRADING_GUIDE.md §2.14），程式不再讀這個檔，持股、股票清單與總資產都讀 SQLite 帳本（下面的「用瀏覽器看帳與記帳」）。
> 新使用者可以複製範本之後先用 `ledger-import.bat` 匯入（第 6 節「帳本匯入」），在 `.env.local` 加 `LEDGER_READ_FROM=sqlite`，之後直接在網頁記帳，不用設定下面的 LivePrices 連結。

#### 只有用 Calc 記帳（`LEDGER_READ_FROM=xlsx`，預設）時要做：`LivePrices` 工作表連結 `portfolio-now-prices.csv`

帳本裡的現價、市值、損益都來自 `LivePrices` 工作表，而它的資料要從程式輸出的 `portfolio-now-prices.csv` 同步過來。
**用 Calc 記帳時，沒有設定這個連結，帳本的價格就不會更新。** 網頁帳本的現價直接來自資料庫，不需要這個連結。

程式執行時每 30 秒更新一次 CSV（欄位：`Ticker,CurrentPrice,UpdatedAt`，標的是帳本股票清單與 `stock-symbols.txt` 的聯集；`PORTFOLIO_NOW_CSV_EXPORT=false` 時不再更新）。
程式不直接寫入 `portfolio-now.xlsx`，所以活頁簿開著也能持續更新。設定步驟（LibreOffice Calc）：

1. 先啟動程式（第 6 節），等專案根目錄出現 `portfolio-now-prices.csv`。
2. 用 Calc 開啟 `portfolio-now.xlsx`，切到 `LivePrices` 工作表（範本已經建好），點選 `A1`。
3. 選「工作表 → 外部連結」（部分版本在「插入 → 外部連結」或「資料 → 外部連結」），選擇 `portfolio-now-prices.csv`。
4. 匯入選項：字元集 **UTF-8**、分隔符號 **逗號**。
5. 勾選「更新間隔」，設為 **30 秒**，按確定。
6. 確認 `LivePrices` 出現代號與價格，`Settings` 的「即時價格」欄（H 欄）也有數字。

注意事項：
- 範本的 `Settings` H14～H63（50 檔）已經填好查 `LivePrices` 的公式（`=IFERROR(VLOOKUP(A14,LivePrices!$A$2:$C$109,2,0),"")`）。
- `.xlsx` 格式不會保存這個外部連結。重新開檔後 `LivePrices` 不再更新時，重做步驟 2～5。
- CSV 路徑可以用 `PORTFOLIO_NOW_PRICES_CSV` 改（第 5 節）。更多細節（例如沒有報價時怎麼處理）見 [CALC_SETUP.md](CALC_SETUP.md)。

### `reports/portfolio-now.html`：用瀏覽器看帳與記帳（可選）

**主要用法**：主程式開著時，用瀏覽器開 `http://localhost:8080/`（換過埠時改成那個埠號），可以看帳本，也可以**直接在網頁記帳**。

- 數字讀自 SQLite 帳本 `data/portfolio-ledger.db`，由主程式（Java）算好，所以要先跑過一次 `ledger-import.bat`（第 6 節「帳本匯入」）。
- **內容**：總資產、損益、走勢線圖、持倉市值、各檔損益、每月資金流，以及 Holdings、Transactions、Cash Flow、Performance、Daily Assets、Settings、現價各分頁的表格。
- **記帳**：Transactions、Settings（一般設定與股票清單）、Daily Assets、Performance（各月的期末總資產）可以新增、修改、刪除；算出來的欄位只能看，存檔後由主程式重算。只寫進資料庫，不會改動 `portfolio-now.xlsx` 或其他檔案。
- **頁首**：「訊號讀：portfolio-now.xlsx」或「訊號讀：網頁帳本（SQLite）」（`LEDGER_READ_FROM`，TRADING_GUIDE.md §2.14）。訊號讀 `portfolio-now.xlsx` 的並行期，頁首還會顯示和 `portfolio-now.xlsx` 的即時比對：一致，或列出差在哪一檔、哪一項。
- **第一次在網頁記帳前會確認**：存了之後，`ledger-import` 不能再用 xlsx 覆蓋資料庫，之後在 Calc 改的內容也不會進資料庫。
  - 訊號讀 `portfolio-now.xlsx` 時，**買賣訊號仍讀 `portfolio-now.xlsx`**：在網頁記的交易也要在 Calc 記一次，訊號才會用到新的股數與均價（頁首會一直提醒）。
  - 訊號讀網頁帳本時不用雙邊記帳：網頁存檔後，下一輪（1 分鐘內）訊號就用到新的股數與均價。
- **備份與自動記錄**：每天第一次寫入前自動備份到 `data/backups/`（保留 30 份）；開始在網頁記帳之後，美東交易日收盤後自動記一筆每日總資產（備註「自動記錄」）。
- **更新**：現價排程每一輪把現價寫進資料庫（預設每 30 秒；`portfolio-now-prices.csv` 開著時同一輪也寫 CSV），網頁每 30 秒重新拿一次（不會蓋掉正在填的表單）。訊號讀 `portfolio-now.xlsx`、還沒在網頁記帳時，在 Calc 改完存檔後要**重新匯入**網頁才會變；xlsx 比匯入的版本新時，網頁會提醒。
- **匯出 xlsx**：頁首的「匯出 xlsx」用 `portfolio-now.xlsx` 當底稿（版面、公式、圖表照它），填入資料庫的帳本、重算公式，存成 `reports/portfolio-now-export-<時間>.xlsx`。資料超過底稿的列時自動往下延伸。`portfolio-now.xlsx` 找不到時（例如切換後搬走了），自動改用 `reports/` 裡最新的匯出檔當底稿。匯出檔是單向的：在 Calc 改它不會回到資料庫，程式也不會覆蓋 `portfolio-now.xlsx`。
- **只接受本機連線**：伺服器只綁 `127.0.0.1`，別台電腦連不到；記帳與匯出只接受從本機這個網頁送出的 JSON，網頁也不能被其他網站內嵌。
- 說明見 TRADING_GUIDE.md §2.13。

**離線唯讀檢視**：主程式沒開時，用 Chrome 或 Edge 直接點開 `reports/portfolio-now.html`（頁首有「離線唯讀檢視」標示，最上方的「開啟記帳頁」連到 `http://localhost:8080/`）。
這個模式沒有記帳功能，數字是網頁自己從選的檔案算的，不是主程式算的：

1. 按「選擇檔案」，選最新的匯出檔 `reports/portfolio-now-export-*.xlsx`（不用選 CSV，匯出檔裡有匯出當時的現價）。主程式沒開時沒辦法匯出，所以平常記得偶爾按一次「匯出 xlsx」。
2. 之後再打開，瀏覽器可能會要求按「開啟上次的檔案」並允許讀取。

還在用 Calc 記帳時，也可以按住 Ctrl 同時選 `portfolio-now.xlsx` 和 `portfolio-now-prices.csv`。

- **現價**：`LivePrices` 整張由 CSV 取代，不需要 Calc 的外部連結。網頁每 15 秒檢查兩個檔案，有變動就更新；只選 xlsx 時用上次存檔的價格。
- **公式**：網頁讀活頁簿裡的公式自己重算，不使用存檔的結果。頁首的「公式核對」是用活頁簿自己的資料重算後，和存檔結果一致的格數；不支援的公式會沿用存檔結果並列出來。
- **隱私**：網頁只能向提供它的主程式（本機）拿資料，不能連到其他網站；離線檢視的資料只在這台電腦處理，瀏覽器只記住檔案位置，不存內容。
- Firefox、Safari 也能看，但不會自動更新，每次都要重新選檔。
- 離線檢視讀的是**已存檔**的內容，在 Calc 改完要存檔才看得到。

`reports/` 裡只有這個網頁會提交到 git，其他報表都有個人資料，已經排除。

### 其他可選檔案

| 檔案 | 用途 | 格式 |
|---|---|---|
| `muted-symbols.txt` | 讓某檔股票或某種提醒暫時不通知（由 `muted-symbols.example.txt` 複製） | 見檔案開頭註解，或 TRADING_GUIDE.md 第 2.7 節 |
| `macro-events.txt` | 列進每日簡報的總經事件 | 每行 `yyyy-MM-dd 說明`，例如 `2099-01-01 FOMC 利率決議（美東 14:00）` |
| `paper-trading-settings.xlsx` | 🧪 模擬交易的規則（兩組的停利停損、部位大小、訊號來源…）。專案已附預設檔（不含個人資料），直接改這份；存檔後下一輪生效 | 工作表「設定」：`項目｜第一組｜第二組｜說明`，見 TRADING_GUIDE.md 第 2.10 節 |

## 5. 檔案路徑

`application.yml` 的預設路徑是開發機的 `G:/ws_2026/stock/...`。專案放在別的位置時，用環境變數覆寫（可以一起寫進 `.env.local`）：

| 環境變數 | 指向 |
|---|---|
| `STOCK_SYMBOLS_FILE` | `stock-symbols.txt` |
| `PORTFOLIO_FILE` | `portfolio.xlsx` |
| `PORTFOLIO_NOW_FILE` | `portfolio-now.xlsx` |
| `PORTFOLIO_NOW_PRICES_CSV` | 程式輸出的即時報價 CSV（給 Calc 連結用） |
| `MUTE_FILE` | `muted-symbols.txt` |
| `MACRO_EVENTS_FILE` | `macro-events.txt` |
| `REPORT_DIR` | Excel 報表輸出資料夾（預設 `reports/`） |
| `PAPER_TRADING_SETTINGS_FILE` | `paper-trading-settings.xlsx`（模擬交易的規則） |
| `STOCK_LOG_FILE` | log 檔（預設 `logs/stock.log`，說明見第 8 節） |
| `LEDGER_DB_FILE` | SQLite 帳本（預設 `data/portfolio-ledger.db`）；帳本匯入、主程式的網頁（看帳與記帳）、現價排程、持股快照、每日總資產自動記錄都用它 |
| `LEDGER_BACKUP_DIR` | SQLite 帳本的每日備份資料夾（預設 `data/backups`）；每天第一次寫入帳本資料前備份，保留 30 份 |
| `LEDGER_EXPORT_BASE_FILE` | 網頁「匯出 xlsx」的底稿（預設和 `PORTFOLIO_NOW_FILE` 相同；不存在時改用 `reports/` 裡最新的匯出檔）；只讀，不會被改 |
| `LEDGER_READ_FROM` | 不是路徑：持股、股票清單與總資產讀哪一邊。`xlsx`（預設）＝ `portfolio-now.xlsx`；`sqlite` ＝ SQLite 帳本。其他值主程式啟動失敗；改了要重啟（TRADING_GUIDE.md §2.14） |
| `PORTFOLIO_NOW_CSV_EXPORT` | 不是路徑：`false` 時現價排程不再寫 `portfolio-now-prices.csv`（檔案留著），現價照樣寫進資料庫。預設 `true` |

範例（專案放在 `D:\stock`）：

```dotenv
STOCK_SYMBOLS_FILE=D:/stock/stock-symbols.txt
PORTFOLIO_FILE=D:/stock/portfolio.xlsx
PORTFOLIO_NOW_FILE=D:/stock/portfolio-now.xlsx
PORTFOLIO_NOW_PRICES_CSV=D:/stock/portfolio-now-prices.csv
MUTE_FILE=D:/stock/muted-symbols.txt
MACRO_EVENTS_FILE=D:/stock/macro-events.txt
REPORT_DIR=D:/stock/reports
STOCK_LOG_FILE=D:/stock/logs/stock.log
LEDGER_DB_FILE=D:/stock/data/portfolio-ledger.db
LEDGER_BACKUP_DIR=D:/stock/data/backups
```

其餘參數（門檻、排程時間等）直接改 `src/main/resources/application.yml`，說明見 TRADING_GUIDE.md 第 9 節，改完要重啟。

## 6. 啟動

主類別：`idv.anlick.stock.SpringBootApplication`。網頁伺服器預設用 8080 埠，被占用時加 `-Dserver.port=8001` 之類換一個。

### 方法一：IntelliJ IDEA

1. 安裝 **EnvFile** 外掛。
2. 建立 Spring Boot 執行設定，主類別選 `idv.anlick.stock.SpringBootApplication`，JRE 選 17。
3. 在 EnvFile 分頁勾選啟用，加入 `.env.local`。
4. 公司網路或防毒軟體會攔截 HTTPS 時，VM options 加上 `-Djavax.net.ssl.trustStoreType=Windows-ROOT`（見第 8 節）。
5. 執行。

### 方法二：PowerShell 命令列

在專案根目錄執行，先把 `.env.local` 載入成這個視窗的環境變數，再啟動：

```powershell
Get-Content .env.local | Where-Object { $_ -match '^\s*([A-Za-z_]\w*)\s*=\s*(.*?)\s*$' } | ForEach-Object { [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2].Trim('"'), 'Process') }
```

```powershell
mvn spring-boot:run "-Dspring-boot.run.jvmArguments=-Djavax.net.ssl.trustStoreType=Windows-ROOT"
```

不在 Windows 上執行時，拿掉 `-Djavax.net.ssl.trustStoreType=Windows-ROOT`。

### 只產生今天的每日簡報（不發 Telegram）

雙擊 `export-briefing.bat`（或執行 `export-briefing.ps1`）。它會自己讀 `.env.local`，產生 `reports/daily-briefing.xlsx` 後結束；
不開網頁伺服器、不跑排程，主程式執行中也可以用。
腳本裡寫死了開發機的 JDK 與 Maven 路徑當備用值，你的環境不同時，先設好 `JAVA_HOME` 並讓 `mvn` 在 PATH 上。

### 模擬交易（即時，跟著真實訊號跑）

主程式啟動時就會一起執行（`stock.paper-trading.enabled: true`），不用另外啟動。不下真單、不碰券商，也不改 `portfolio-now.xlsx`。

- **開戶**：第一次啟動（`reports/` 裡還沒有 `paper-trading*.xlsx`）時，用帳本的「總資產 (USD)」當起始資金，兩組相同：`LEDGER_READ_FROM=xlsx` 時是 `portfolio-now.xlsx` Dashboard 存檔時的數字；`sqlite` 時是網頁帳本總覽的總資產（用資料庫裡的現價，持有中的股票沒有現價時不開戶，下一輪再試）。
- **看結果**：
  - Telegram：每筆模擬買賣一則 🧪（靜音），每個交易日收盤後（美東 16:36）一則兩組的摘要。
  - Excel：`reports/paper-trading.xlsx`，有交易明細、目前持倉、每日淨值、待成交、設定五個工作表。請用唯讀開啟，不要在裡面存檔。
- **改規則**：編輯專案根目錄的 `paper-trading-settings.xlsx`，存檔後約 1 分鐘生效，不用重啟。已持有的部位也會改用新的停利停損線。
- **重新開始**：停掉主程式 → 刪除 `reports/paper-trading*.xlsx`（含帶日期的備用檔）→ 再啟動，就會用當下帳本的總資產重新開戶。
- **程式關掉期間**：重開時會用日 K 補算停利、停損和每日淨值；漏掉的進場訊號不補。
- **關掉模擬交易**：把 `application.yml` 的 `stock.paper-trading.enabled` 改成 `false`。

規則、訊息格式、報表欄位、怎麼比較兩組，見 TRADING_GUIDE.md §2.10。

### 回測（用歷史資料重跑模擬交易規則）

雙擊 `backtest.bat`（或執行 `backtest.ps1`）：用過去幾年的日 K 重跑 `paper-trading-settings.xlsx` 的兩組規則，和 SPY、觀察清單等權重買進持有比較，
報表寫在 `reports/backtest-<時間>.xlsx`，每次執行都產生新檔、不覆寫舊的。不發 Telegram，主程式執行中也可以用；第一次要下載資料，約需數分鐘，之後有快取就快很多。

- **改參數**：在同一個 PowerShell 視窗先設環境變數再執行，例如起始資金改成 5 萬：

  ```powershell
  $env:BACKTEST_INITIAL_CAPITAL = '50000'; powershell -ExecutionPolicy Bypass -File .\backtest.ps1
  ```

  可以改起始資金、調參數期與驗證期的起訖日、指定清單檔、對照組，完整清單見 TRADING_GUIDE.md §2.11。
- **建議用法**：改 `paper-trading-settings.xlsx` → 跑回測 → 只看**調參數期**（預設 2021–2025）的結果來調整。調好之後才看**驗證期**（預設 2026 起），驗證期的結果不要拿來回頭調，否則等於對著答案調參數。
- **限制**：
  - 觀察清單是現在挑的，有選股偏差，結果會偏樂觀。
  - Finnhub 免費方案查不到 2021–2025 的財報，調參數期等於沒有「財報前不買／財報前出場」規則。
  - 觀察買點、盤中停利停損是用日 K 近似。

詳見 TRADING_GUIDE.md §2.11。

### 帳本匯入 SQLite 並核對

雙擊 `ledger-import.bat`（或執行 `ledger-import.ps1`）：把 `portfolio-now.xlsx` 的**副本**匯入 `data/portfolio-ledger.db`，由 Java 重算後和 xlsx 存檔的結果逐格比對，
核對報表寫在 `reports/ledger-check-<時間>.xlsx`。執行前先用 Calc 開啟帳本並存檔。不會修改 xlsx，不發 Telegram，不需要金鑰，主程式執行中也可以用。

**訊號讀哪一邊依 `LEDGER_READ_FROM`**：預設 `xlsx` 時訊號仍然讀 `portfolio-now.xlsx`，`sqlite` 時讀這個資料庫。主程式的網頁（`http://localhost:8080/`）讀寫這個資料庫（可以直接在網頁記帳），現價排程把現價寫進資料庫。
**切換到網頁帳本之後（`sqlite`），不要再用 `ledger-reimport.bat`。**
還沒在網頁記帳時，在 Calc 改完帳本後要重新匯入，網頁才會更新：雙擊 `ledger-reimport.bat`，確認後輸入 `y`（舊資料庫會先改名備份；等於 `LEDGER_IMPORT_REPLACE=true`，只在這次有效）。`ledger-import.bat` 遇到已有的資料庫一律拒絕，不會覆蓋；主程式開著也可以重新匯入，資料庫剛好在使用中時會停止，稍後再跑一次即可。
**開始在網頁記帳之後，重新匯入會被擋下**（不管 `LEDGER_IMPORT_REPLACE`）：訊息是「資料庫已有網頁記的帳（最後一次是 …）…所以停止」，資料庫不會變。
真的要用 xlsx 重來，先關閉主程式，自己把 `data/portfolio-ledger.db` 移到別的資料夾保存，再匯入。資料庫的版本是匯入工具不認得的，也會停止。
重新匯入時，舊資料庫的持股快照會帶到新資料庫。
資料庫、備份與核對報表都有個人資料，已經排除在 git 之外。怎麼讀核對報表、怎麼重新匯入，見 TRADING_GUIDE.md §2.12。

### 切換到網頁帳本

預設（`LEDGER_READ_FROM=xlsx`）是並行期：訊號照舊讀 `portfolio-now.xlsx`，主程式每個交易日比對 `portfolio-now.xlsx` 和網頁帳本（台北 16:40，美國夏令時間 15:40），不一致時發 📒 訊息，連續 10 次一致時提醒可以切換。
切換：在 `.env.local` 加 `LEDGER_READ_FROM=sqlite` 並重新啟動，之後只在網頁記帳；確定不會切回後再加 `PORTFOLIO_NOW_CSV_EXPORT=false`。
三個時期、怎麼避免雙邊記帳出錯、切換與切回的步驟，見 TRADING_GUIDE.md §2.14。

## 7. 確認有跑起來

1. **Finnhub / Yahoo 連得上**：先跑一次 `export-briefing.bat`，`reports/daily-briefing.xlsx` 有產生、內容有數字就代表金鑰與網路都沒問題。
2. **程式在跑**：啟動 log 有一行 `Ledger read-from=xlsx: …` 或 `Ledger read-from=sqlite: …`（讀取來源與檔案路徑）；啟動後約 30 秒，帳本網頁「現價」分頁的更新時間會變成現在（`PORTFOLIO_NOW_CSV_EXPORT` 開著時，專案根目錄的 `portfolio-now-prices.csv` 也會出現或更新）。
3. **Telegram 收得到**：所有排程都以**美東時間**為準（例如每日簡報是美東平日 03:45，收盤訊號 16:30），剛啟動時不一定馬上有訊息。
   各訊息的發送時間（換算成台北時間）見 TRADING_GUIDE.md 第 1 節。

## 8. 常見問題

| 症狀 | 原因與處理 |
|---|---|
| 啟動時 `Could not resolve placeholder 'FINNHUB_API_KEY'`，或推播一直失敗 | `.env.local` 沒載入。IntelliJ 確認 EnvFile 有勾；命令列確認在同一個視窗先執行第 6 節的載入指令 |
| `PKIX path building failed` / SSL 錯誤 | 公司網路或防毒軟體替換了 HTTPS 憑證。加上 `-Djavax.net.ssl.trustStoreType=Windows-ROOT`，讓 Java 使用 Windows 憑證存放區 |
| `Port 8080 was already in use` | 加 `-Dserver.port=8001` 換一個埠 |
| `reports/` 出現帶日期的 Excel 檔 | 原檔正被 Excel / LibreOffice Calc 開著而鎖住，程式改存成備用檔。關掉原檔後下次寫入會寫回原檔 |
| log 出現 `Cannot read ... portfolio-now.xlsx` | 檔案不存在、工作表名稱不對，或缺少必要表頭（見第 4 節）。只在 `LEDGER_READ_FROM=xlsx` 時會讀這個檔 |
| 啟動失敗，訊息有 `stock.ledger.read-from（環境變數 LEDGER_READ_FROM）只能是 xlsx 或 sqlite` | `.env.local` 的 `LEDGER_READ_FROM` 打錯，改成 `xlsx` 或 `sqlite` |
| `LEDGER_READ_FROM=sqlite` 時 log 出現 `Ledger holdings read for portfolio signals skipped: 找不到資料庫：…`（或 `Ledger tickers read for the watchlist`、`Ledger ticker list read` 等） | 還沒匯入，或 `LEDGER_DB_FILE` 指錯：先跑 `ledger-import.bat`，或改回正確的路徑。讀不到期間訊號與關注清單沿用上一次讀到的內容（從來沒讀到過就不檢查）、模擬交易不開戶 |
| `LEDGER_READ_FROM=sqlite` 時 log 出現 `… failed: …`（例如「檔案不是 SQLite 資料庫」「版本是 5」） | 資料庫壞了：先關主程式，從 `data/backups/` 拿最近的備份換回。版本不認得是被更新版的程式升級過，要改用更新版的程式。恢復時 log 有一行 `… resumed` |
| 收到「📒 帳本比對不一致」 | 並行期 `portfolio-now.xlsx` 和網頁帳本記的帳不同，照訊息把記錯的那一邊改好（TRADING_GUIDE.md §2.14） |
| Finnhub 回 429 | 超過免費方案每分鐘 60 次。觀察清單很長時，調大 `stock.price.refresh-delay-ms` |
| 收到「⚠️ 報價中斷」 | 全部代號都抓不到報價，停損停利沒有在檢查，先看券商報價。原因看 log 檔的 `Failed to get` 或 `Cannot parse`；規則見 TRADING_GUIDE.md 第 1 節 |
| 啟動時主控台最前面出現 `ERROR in ...RollingFileAppender[FILE] - openFile(...) call failed`（下面有很長的堆疊），後面夾著 `Attempted to append to non started appender [FILE]` | log 檔打不開：磁碟機不存在（會多一行 `Failed to create parent directories`）、沒有寫入權限，或路徑其實是資料夾。**程式照常啟動與推播，但只寫主控台，沒有 log 檔**。把 `STOCK_LOG_FILE` 改成可以寫入的檔案路徑，再重啟。只是資料夾不存在時不會出錯，程式會自己建立 |

### log 檔

- **位置**：`logs/stock.log`（UTF-8），用 `STOCK_LOG_FILE` 改。內容和主控台相同，關掉視窗後還在。
- **換檔**：每天午夜（電腦時區）或滿 10 MB 換檔。舊檔壓縮成 `logs/stock.log.<日期>.<序號>.gz`，保留 30 天，總量最多 500 MB。
- **回測與簡報匯出只寫主控台，不寫檔**，就算設了 `STOCK_LOG_FILE` 也一樣。
- **Telegram 訊息**：送達的有一行 `Telegram 已送出：<第一行>`（INFO）；放棄的在 ERROR、關閉時沒送出的在 WARN，都有全文。
- bot token 與 Finnhub 金鑰在 log 裡會換成 `***`。log 仍有代號與價位，**不要提交或公開**（`.gitignore` 已排除 `/logs/`）。

## 9. 開發

- 跑測試：`mvn test`（全部離線，不需要金鑰）。
- 開發規範與多 agent 開發流程見 [CLAUDE.md](CLAUDE.md)。
