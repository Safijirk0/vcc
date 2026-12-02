@echo off
setlocal
chcp 65001 >nul
cd /d "%~dp0agent"

set "PY="
where python >nul 2>nul
if not errorlevel 1 set "PY=python"

if not defined PY (
    where py >nul 2>nul
    if not errorlevel 1 set "PY=py -3"
)

if not defined PY (
    echo.
    echo Python 3.11 or newer was not found.
    echo Install it from https://www.python.org/downloads/
    echo During installation enable "Add python.exe to PATH".
    echo.
    pause
    exit /b 1
)

echo Starting VCC Agent...
echo.
%PY% vcc_agent.py %*

echo.
echo VCC Agent stopped.
pause
