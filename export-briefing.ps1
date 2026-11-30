<#
立即產生今天的每日簡報 Excel（reports\daily-briefing.xlsx），不發 Telegram。
主程式執行中也可以使用：這個模式不開網頁伺服器、不跑任何排程，做完就結束。

用法（在專案根目錄）：
  powershell -ExecutionPolicy Bypass -File .\export-briefing.ps1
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

Write-Host '正在產生今天的每日簡報 Excel（約 30 秒）...'
& $mvn -q -B spring-boot:run '-Dspring-boot.run.profiles=briefing-export' '-Dspring-boot.run.jvmArguments=-Djavax.net.ssl.trustStoreType=Windows-ROOT'
$code = $LASTEXITCODE

Write-Host ''
if ($code -eq 0) {
    $latest = Get-ChildItem -LiteralPath 'reports' -Filter 'daily-briefing*.xlsx' |
            Sort-Object LastWriteTime -Descending | Select-Object -First 1
    Write-Host "完成：$($latest.FullName)" -ForegroundColor Green
    if ($latest.Name -ne 'daily-briefing.xlsx') {
        Write-Host '原檔 daily-briefing.xlsx 正在 Excel / Calc 開著，所以改存成上面這個帶日期的檔名。' -ForegroundColor Yellow
        Write-Host '關掉原檔後再執行一次，就會寫回原檔並自動刪掉帶日期的檔案。' -ForegroundColor Yellow
    }
} else {
    Write-Host "失敗（結束碼 $code），請看上面的錯誤訊息。" -ForegroundColor Red
}
exit $code
