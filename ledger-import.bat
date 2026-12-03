@echo off
rem Double-click to import a COPY of portfolio-now.xlsx into the SQLite ledger and compare every number.
rem Writes data\portfolio-ledger.db and reports\ledger-check-yyyyMMdd-HHmmss.xlsx. The workbook itself is never changed.
rem No Telegram message is sent; safe to run while the main program is running.
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0ledger-import.ps1"
set LEDGER_EXIT=%ERRORLEVEL%
echo.
pause
exit /b %LEDGER_EXIT%
