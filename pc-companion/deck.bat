@echo off
title DotStandby Deck
cd /d "%~dp0"
where python >nul 2>nul
if %errorlevel%==0 (
  python deck.py serve
) else (
  py -3 deck.py serve
)
echo.
echo Deck server stopped.
pause
