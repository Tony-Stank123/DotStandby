@echo off
rem Starts the deck in the background. Look for its icon in the system tray.
cd /d "%~dp0"
where pythonw >nul 2>nul
if %errorlevel%==0 (
  start "" pythonw -S -E -s deck_tray.pyw
) else (
  start "" pyw -3 -S -E -s deck_tray.pyw
)
