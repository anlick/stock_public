<#
帳本匯入：把 portfolio-now.xlsx 的「副本」匯入 SQLite（data\portfolio-ledger.db），再用 Java 重算、逐格核對，
結果寫成 reports\ledger-check-<時間>.xlsx。原本的 xlsx 只會被複製，不會被修改；副本用完就刪除。
不發 Telegram，不呼叫 Finnhub / Yahoo；主程式執行中也可以使用。目前訊號仍然讀 portfolio-now.xlsx。
說明見 TRADING_GUIDE.md §2.12。

可以用環境變數調整（不需要任何金鑰，所以不讀金鑰設定檔）：
  LEDGER_SOURCE_FILE     要匯入的 xlsx（沒設時用 PORTFOLIO_NOW_FILE，再沒有就用這個資料夾的 portfolio-now.xlsx）
  LEDGER_DB_FILE         資料庫檔（預設 data\portfolio-ledger.db）
  LEDGER_IMPORT_REPLACE  true = 資料庫已存在時，先備份再整個換掉

用法（在專案根目錄）：
  powershell -ExecutionPolicy Bypass -File .\ledger-import.ps1
  powershell -ExecutionPolicy Bypass -File .\ledger-import.ps1 -Replace   （重新匯入：先問一次，確定才取代既有的資料庫；雙擊 ledger-reimport.bat 相同）
#>
param(
    # 重新匯入：資料庫已存在時先問使用者，回答 y 才設 LEDGER_IMPORT_REPLACE=true（只在這次執行有效）
    [switch]$Replace
)
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot

$source = if ($env:LEDGER_SOURCE_FILE) { $env:LEDGER_SOURCE_FILE }
          elseif ($env:PORTFOLIO_NOW_FILE) { $env:PORTFOLIO_NOW_FILE }
          else { Join-Path $PSScriptRoot 'portfolio-now.xlsx' }
if (-not (Test-Path -LiteralPath $source -PathType Leaf)) {
    Write-Host "找不到要匯入的檔案：$source" -ForegroundColor Red
    exit 1
}

if ($Replace) {
    $dbFile = if ($env:LEDGER_DB_FILE) { $env:LEDGER_DB_FILE } else { Join-Path $PSScriptRoot 'data\portfolio-ledger.db' }
    if (Test-Path -LiteralPath $dbFile -PathType Leaf) {
        Write-Host '重新匯入：用目前的帳本整個取代資料庫。'
        Write-Host "  帳本：$source"
        Write-Host "  資料庫：$dbFile（舊的會先改名為 .bak-<時間> 保留）"
        Write-Host '  資料庫已有網頁記的帳時，匯入工具會停止，不會覆蓋。'
        $answer = Read-Host '確定要用目前的帳本取代資料庫嗎？輸入 y 後按 Enter 繼續，其他按鍵取消'
        if ($answer.Trim() -notin @('y', 'Y')) {
            Write-Host '已取消，資料庫沒有變動。' -ForegroundColor Yellow
            exit 1
        }
    }
    $env:LEDGER_IMPORT_REPLACE = 'true'
}

if (-not $env:JAVA_HOME) {
    $env:JAVA_HOME = 'C:\Users\anlic\.jdks\corretto-17.0.21'
}
$mvn = (Get-Command mvn -ErrorAction SilentlyContinue).Source
if (-not $mvn) {
    $mvn = 'C:\Program Files\JetBrains\IntelliJ IDEA 2026.2.3\plugins\maven-plugin\lib\maven3\bin\mvn.cmd'
}
# 第一次執行要下載 SQLite 驅動；使用 Windows 憑證存放區，避免公司網路或防毒軟體攔截 HTTPS 時連不上
$env:MAVEN_OPTS = '-Djavax.net.ssl.trustStoreType=Windows-ROOT'

# 報表資料夾：和 application-ledger-import.yml 相同（REPORT_DIR，沒設時是專案底下的 reports）
$reportDir = if ($env:REPORT_DIR) { $env:REPORT_DIR } else { Join-Path $PSScriptRoot 'reports' }
$existing = @()
if (Test-Path -LiteralPath $reportDir) {
    $existing = @(Get-ChildItem -LiteralPath $reportDir -Filter 'ledger-check-*.xlsx' | ForEach-Object { $_.FullName })
}

# 核對只能用副本：複製到暫存資料夾，檔名不變
$tempDir = Join-Path ([System.IO.Path]::GetTempPath()) ('ledger-import-' + [guid]::NewGuid().ToString('N'))
$code = 1
try {
    New-Item -ItemType Directory -Path $tempDir | Out-Null
    $copy = Join-Path $tempDir (Split-Path -Leaf $source)
    Copy-Item -LiteralPath $source -Destination $copy
    $env:LEDGER_IMPORT_FILE = $copy

    Write-Host '正在匯入並核對...'
    & $mvn -q -B spring-boot:run '-Dspring-boot.run.profiles=ledger-import'
    $code = $LASTEXITCODE
} finally {
    if (Test-Path -LiteralPath $tempDir) {
        Remove-Item -LiteralPath $tempDir -Recurse -Force
    }
}

# mvn 會把程式的結束碼 2 變成 1，所以用「這次有沒有產生新的核對報表」分辨是不是匯入失敗
$report = $null
if (Test-Path -LiteralPath $reportDir) {
    $report = Get-ChildItem -LiteralPath $reportDir -Filter 'ledger-check-*.xlsx' |
            Where-Object { $existing -notcontains $_.FullName } |
            Sort-Object LastWriteTime -Descending | Select-Object -First 1
}
Write-Host ''
if ($report -and $code -eq 0) {
    Write-Host "完成，全部一致：$($report.FullName)" -ForegroundColor Green
} elseif ($report) {
    Write-Host "已匯入，但有不一致或無法比對的項目，請看：$($report.FullName)" -ForegroundColor Yellow
} else {
    Write-Host "匯入失敗（結束碼 $code），請看上面的錯誤訊息。" -ForegroundColor Red
}
exit $code
