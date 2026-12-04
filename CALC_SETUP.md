# LibreOffice Calc 即時價格連結設定

> **只有用 Calc 記帳（`LEDGER_READ_FROM=xlsx`，預設）時需要這份設定。** 切換到網頁帳本
> （`LEDGER_READ_FROM=sqlite`，TRADING_GUIDE.md §2.14）之後，網頁的現價直接來自資料庫，不用連結 CSV。
> 設了 `PORTFOLIO_NOW_CSV_EXPORT=false` 之後，程式不再更新 `portfolio-now-prices.csv`（檔案留著不刪），
> 這個連結的價格就停在最後一次更新。

程式啟動後會每 30 秒更新專案根目錄的
`portfolio-now-prices.csv`。此檔案不會鎖定
`portfolio-now.xlsx`，因此 Calc 開啟活頁簿時仍可持續更新報價。

若某個 Ticker 本次沒有有效即時價格，程式會保留 CSV 上一次的
`CurrentPrice` 與 `UpdatedAt`，不會以空白覆寫。第一次建立 CSV
而且尚無歷史報價時，程式會再嘗試沿用 `Settings` 現有的即時價格
（讀網頁帳本時改用資料庫裡那一檔的現價）。

CSV 標的為帳本股票清單（`Settings`，讀網頁帳本時是網頁的股票清單）與 `stock-symbols.txt` 的聯集；
股票清單維持原本的順序，文字檔額外新增的標的接在其後。為避免空白價格，
新標的會在取得第一筆有效報價後才出現在 CSV。

## 第一次設定

1. 啟動 Spring Boot 程式，等候 `portfolio-now-prices.csv` 產生。
2. 使用 LibreOffice Calc 開啟 `portfolio-now.xlsx`。
3. 新增工作表並命名為 `LivePrices`。
4. 在 `LivePrices.A1` 選擇「工作表 → 外部連結」
   （部分版本顯示為「資料 → 外部連結」）。
5. 選擇 `portfolio-now-prices.csv`，匯入編碼使用 UTF-8，
   分隔符號選擇逗號。
6. 將自動更新間隔設定為 30 秒。
7. 在 `Settings.H14` 輸入下列公式，並向下填滿至股票清單末列：

```text
=IFERROR(VLOOKUP(A14;$LivePrices.$A$2:$C$100;2;0);"")
```

CSV 欄位依序為：

```text
Ticker,CurrentPrice,UpdatedAt
```
