@echo off
rem Double-click to regenerate today's daily briefing Excel (reports\daily-briefing.xlsx).
rem No Telegram message is sent; safe to run while the main program is running.
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0export-briefing.ps1"
echo.
pause
