@echo off
if not exist "%~dp0agent\pairing.txt" (
    echo.
    echo agent\pairing.txt was not found.
    echo Start VCC Agent first: start-agent.bat
    echo.
    pause
    exit /b 1
)
start "" notepad "%~dp0agent\pairing.txt"
