@echo off
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -Command "$p = Join-Path '%~dp0' 'agent\config.json'; if (Test-Path $p) { $c = Get-Content $p -Raw -Encoding UTF8 | ConvertFrom-Json; Start-Process ('http://127.0.0.1:' + $c.port + '/#t=' + $c.token) } else { Start-Process 'http://127.0.0.1:8765/' }"
