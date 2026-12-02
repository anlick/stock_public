@echo off
rem Double-click to backtest the two paper-trading rule sets (paper-trading-settings.xlsx) on past daily bars.
rem Writes reports\backtest-yyyyMMdd-HHmmss.xlsx. No Telegram message is sent; safe to run while the main program is running.
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0backtest.ps1"
set BACKTEST_EXIT=%ERRORLEVEL%
echo.
pause
exit /b %BACKTEST_EXIT%
