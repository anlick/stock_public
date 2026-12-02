<#
回測：用免費的歷史日 K，照 paper-trading-settings.xlsx 的兩組規則重跑過去幾年，
和「SPY 買進持有」「觀察清單等權重買進持有」比較，結果寫成 reports\backtest-<時間>.xlsx。
不發 Telegram，不碰模擬交易與真實持股檔；主程式執行中也可以使用（不開網頁伺服器、不跑任何排程）。
說明見 TRADING_GUIDE.md §2.11。

參數放在 src\main\resources\application-backtest.yml，可以用環境變數覆蓋（例如 BACKTEST_INITIAL_CAPITAL），
這個腳本不用 -D 傳值，值裡有空白也不會壞。

用法（在專案根目錄）：
  powershell -ExecutionPolicy Bypass -File .\backtest.ps1
#>
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot

# 讀取 .env.local 的 API key 等設定：只放進這次執行的環境變數，不顯示內容
if (Test-Path -LiteralPath '.env.local') {
    foreach ($line in Get-Content -LiteralPath '.env.local') {
        if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*$') {
            [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2].Trim('"'), 'Process')
        }
    }
}

if (-not $env:JAVA_HOME) {
    $env:JAVA_HOME = 'C:\Users\anlic\.jdks\corretto-17.0.21'
}
$mvn = (Get-Command mvn -ErrorAction SilentlyContinue).Source
if (-not $mvn) {
    $mvn = 'C:\Program Files\JetBrains\IntelliJ IDEA 2026.2.3\plugins\maven-plugin\lib\maven3\bin\mvn.cmd'
}
# 使用 Windows 憑證存放區，避免公司網路或防毒軟體攔截 HTTPS 時連不上 Yahoo / Finnhub
$env:MAVEN_OPTS = '-Djavax.net.ssl.trustStoreType=Windows-ROOT'

# 報表資料夾：和主程式相同（REPORT_DIR，沒設時是專案底下的 reports）
$reportDir = if ($env:REPORT_DIR) { $env:REPORT_DIR } else { Join-Path $PSScriptRoot 'reports' }
$started = Get-Date

Write-Host '正在回測（第一次執行要下載資料，約需數分鐘）...'
& $mvn -q -B spring-boot:run '-Dspring-boot.run.profiles=backtest' '-Dspring-boot.run.jvmArguments=-Djavax.net.ssl.trustStoreType=Windows-ROOT'
$code = $LASTEXITCODE

Write-Host ''
if ($code -eq 0) {
    # 程式最後一行 log 是「Backtest report ready: <路徑>」；這裡找這次執行之後新產生的報表
    $latest = $null
    if (Test-Path -LiteralPath $reportDir) {
        $latest = Get-ChildItem -LiteralPath $reportDir -Filter 'backtest-*.xlsx' |
                Where-Object { $_.LastWriteTime -ge $started.AddSeconds(-2) } |
                Sort-Object LastWriteTime -Descending | Select-Object -First 1
    }
    if ($latest) {
        Write-Host "完成：$($latest.FullName)" -ForegroundColor Green
    } else {
        Write-Host "完成：報表路徑請看上面 log 最後一行「Backtest report ready: ...」" -ForegroundColor Green
    }
} else {
    Write-Host "失敗（結束碼 $code），請看上面的錯誤訊息。" -ForegroundColor Red
}
exit $code
