# stock — 美股警示推播系統

Spring Boot 3.5 / Java 17。盯住觀察清單（`stock-symbols.txt` ∪ `portfolio.xlsx` ∪ 帳本的股票清單與持股），
用 Telegram 推播買賣訊號、盤前盤後警示、每日簡報與便宜區，並把報表寫成 Excel（`reports/`）。

- 盤中報價：Finnhub（免費方案 60 次/分）；盤前盤後與日 K：Yahoo v8 chart；財報日：Finnhub `/calendar/earnings`
- 套件：`api`（外部 API）、`config`、`model`、`service`（計算邏輯）、`task`（排程與報表）、`web`（網頁與帳本介面）
- 使用者規則手冊：`TRADING_GUIDE.md`（訊號怎麼讀、參數說明都在這裡）
- 帳本：SQLite `data/portfolio-ledger.db`（`service/ledger`），網頁 `reports/portfolio-now.html` 由主程式提供（`http://localhost:8080/`，只綁 127.0.0.1）。持股、股票清單、總資產讀哪一邊由 `stock.ledger.read-from` 決定（`sqlite`，或舊做法 `xlsx` ＝ `portfolio-now.xlsx`）

## 建置與測試

Maven 和 JDK 都不在 PATH 上，要明確指定。用 Bash 工具（Git Bash）執行；每次 Bash 呼叫都是新的 shell，所以環境變數要寫在同一行：

```bash
# 全部測試（約 160 秒，793 個）
cd /g/ws_2026/stock && JAVA_HOME='C:\Users\anlic\.jdks\corretto-17.0.21' MAVEN_OPTS='-Djavax.net.ssl.trustStoreType=Windows-ROOT' "/c/Program Files/JetBrains/IntelliJ IDEA 2026.2.3/plugins/maven-plugin/lib/maven3/bin/mvn.cmd" -q -B test

# 單一測試類別：最後改成 test -Dtest=CheapZoneTest
```

- 成功與否看結束碼（0 = 全過）。`-q` 下測試本身的 log 仍會印出，中文亂碼是 Windows 主控台編碼，不是錯誤。
- 要看總數：`grep -h "Tests run:" target/surefire-reports/*.txt`。
- 參數值含空白會讓 `mvn.cmd` 的引號解析壞掉：額外的值改用環境變數傳。
- 測試要連網時，加 `-DargLine=-Djavax.net.ssl.trustStoreType=Windows-ROOT`（沙盒裡的 JVM 不用 Windows 憑證存放區就過不了 TLS）。
- git 用 Bash 工具跑，不要用 PowerShell。
- 要跑 Python 做臨時分析時，用完整路徑 `C:\Users\anlic\AppData\Local\Programs\Python\Python312\python.exe`（裸 `python` 是 Windows Store 空殼，什麼都不做）。

## 一定要遵守

- **機密**：`.env.local` 放 `FINNHUB_API_KEY`、`TELEGRAM_BOT_TOKEN`、`TELEGRAM_CHAT_ID`，絕不印出、不提交。
- **測試全部離線**：單元測試不打真 API、不發 Telegram；回應用字串假資料（參考 `FinnhubApiTest`）。時間一律從注入的 `Clock`（`ClockConfig`）取，測試用 `Clock.fixed`。
- **新功能要附測試**，放在 `src/test/java` 對應套件。
- **行為改了就同步改 `TRADING_GUIDE.md`** 的對應章節；新增 `application.yml` 參數要補進 §9。
- **買賣訊號格式一致**：每則買賣訊號都帶 🟢買進/🔴賣出 標頭和 `service/SignalStrength` 算出的 1–3 強度（§2.0）。新的訊號來源要把 `TradeSignal` 交給 `SignalLog`。非訊號訊息靜音發送（`telegram.silent-non-signal`）。
- **Excel**：`ExcelReportWriter` 依表頭名稱讀既有資料列，所以欄位可以插在中間。LibreOffice Calc 開著檔案時會鎖住，寫入會改存帶日期的備用檔。
- **不要提交**：`.~lock.*#`（LibreOffice 鎖檔）、`reports/`（`reports/portfolio-now.html` 除外）、`data/`、`*.db`、`portfolio-now*.xlsx`、`portfolio.xlsx`、`stock-symbols.txt`、`muted-symbols.txt`（個人資料，repo 是公開的）。
  要提交的是範本：`portfolio-now-template.xlsx`、`portfolio-template.xlsx`、`stock-symbols.example.txt`、`muted-symbols.example.txt`；
  更新範本時不能帶入個人持股、交易、價位或資產數字（`ProjectTemplatesTest` 會檢查）。
- 註解、文件、commit 訊息用**繁體中文**。

## 多 agent 開發流程

需求開發走 `/feature <需求描述>`：SD 寫規格 → DEV 實作 → QA 驗證 → SD 驗收。

- 角色定義：`.claude/agents/sd.md`、`dev.md`、`qa.md`
- 流程定義：`.claude/skills/feature/SKILL.md`
- 交接文件：`docs/tasks/<YYYYMMDD>-<代號>/`（格式見 `docs/tasks/README.md`）
