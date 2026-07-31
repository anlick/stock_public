# LibreOffice Calc 即時價格連結設定

程式啟動後會每 30 秒更新專案根目錄的
`portfolio-now-prices.csv`。此檔案不會鎖定
`portfolio-now.xlsx`，因此 Calc 開啟活頁簿時仍可持續更新報價。

若某個 Ticker 本次沒有有效即時價格，程式會保留 CSV 上一次的
`CurrentPrice` 與 `UpdatedAt`，不會以空白覆寫。第一次建立 CSV
而且尚無歷史報價時，程式會再嘗試沿用 `Settings` 現有的即時價格。

CSV 標的為 `Settings` 與 `stock-symbols.txt` 的聯集；`Settings`
標的維持活頁簿順序，文字檔額外新增的標的接在其後。為避免空白價格，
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

## 可選：恢復直接寫入活頁簿

預設已停用直接寫入，以避免 Calc 或 Excel 開啟檔案時產生鎖定錯誤。
若要在活頁簿關閉時使用舊模式，可將 `application.yml` 設定改為：

```yaml
stock:
  portfolio-now:
    direct-write-enabled: true
```
