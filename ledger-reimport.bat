@echo off
rem Double-click to RE-import portfolio-now.xlsx and REPLACE data\portfolio-ledger.db. It asks before replacing.
rem The old database is kept as data\portfolio-ledger.db.bak-yyyyMMdd-HHmmss. Refused once the web page has saved anything.
rem Same as ledger-import.bat otherwise: imports a COPY, never changes the workbook, sends no Telegram message.
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0ledger-import.ps1" -Replace
set LEDGER_EXIT=%ERRORLEVEL%
echo.
pause
exit /b %LEDGER_EXIT%
