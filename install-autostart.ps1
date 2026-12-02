# VCC — автозапуск агента при входе в Windows и правила брандмауэра.
#
# Запуск (желательно от имени администратора):
#   powershell -ExecutionPolicy Bypass -File .\install-autostart.ps1
#
# Параметры:
#   -NoStart        не запускать агент сразу после установки
#   -SkipFirewall   не создавать правила брандмауэра

[CmdletBinding()]
param(
    [switch]$NoStart,
    [switch]$SkipFirewall
)

$ErrorActionPreference = "Stop"
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

function Test-Admin {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($identity)
    return $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

function Ok([string]$text) {
    Write-Host "  [OK] $text" -ForegroundColor Green
}

function Warn([string]$text) {
    Write-Host "  [!] $text" -ForegroundColor Yellow
}

function Fail([string]$text) {
    Write-Host "  [x] $text" -ForegroundColor Red
}

$admin = Test-Admin
$root = $PSScriptRoot
$agentDir = Join-Path $root "agent"
$agent = Join-Path $agentDir "vcc_agent.py"
$taskName = "VCC Agent"

Write-Host ""
Write-Host "VCC — автозапуск агента" -ForegroundColor White
Write-Host "Права администратора: $(if ($admin) { 'да' } else { 'нет' })"

if (-not (Test-Path $agent)) {
    Fail "Не найден файл агента: $agent"
    exit 1
}

# ---------------------------------------------------------------------------
# Поиск pythonw.exe (запуск без чёрного окна консоли)
# ---------------------------------------------------------------------------

$pythonw = $null

$pythonCmd = Get-Command python.exe -ErrorAction SilentlyContinue
if ($pythonCmd) {
    $candidate = Join-Path (Split-Path $pythonCmd.Source) "pythonw.exe"
    if (Test-Path $candidate) {
        $pythonw = $candidate
    }
}

if (-not $pythonw) {
    $pyCmd = Get-Command py.exe -ErrorAction SilentlyContinue
    if ($pyCmd) {
        $candidate = Join-Path (Split-Path $pyCmd.Source) "pyw.exe"
        if (Test-Path $candidate) {
            $pythonw = $candidate
        }
    }
}

if (-not $pythonw) {
    $candidates = @(
        (Join-Path $env:LOCALAPPDATA "Programs\Python\Python314\pythonw.exe"),
        (Join-Path $env:LOCALAPPDATA "Programs\Python\Python313\pythonw.exe"),
        (Join-Path $env:LOCALAPPDATA "Programs\Python\Python312\pythonw.exe"),
        (Join-Path $env:LOCALAPPDATA "Programs\Python\Python311\pythonw.exe")
    )
    foreach ($candidate in $candidates) {
        if (Test-Path $candidate) {
            $pythonw = $candidate
            break
        }
    }
}

if (-not $pythonw) {
    Fail "Не найден pythonw.exe."
    Write-Host "  Установите Python 3.11+ с python.org и включите «Add python.exe to PATH»."
    exit 1
}

Write-Host "  Python  : $pythonw"

# ---------------------------------------------------------------------------
# Задача планировщика
# ---------------------------------------------------------------------------

$user = [Security.Principal.WindowsIdentity]::GetCurrent().Name

$action = New-ScheduledTaskAction `
    -Execute $pythonw `
    -Argument "`"$agent`"" `
    -WorkingDirectory $agentDir

$trigger = New-ScheduledTaskTrigger -AtLogOn -User $user

$settings = New-ScheduledTaskSettingsSet `
    -AllowStartIfOnBatteries `
    -DontStopIfGoingOnBatteries `
    -ExecutionTimeLimit ([TimeSpan]::Zero) `
    -StartWhenAvailable `
    -MultipleInstances IgnoreNew

$principal = New-ScheduledTaskPrincipal `
    -UserId $user `
    -LogonType Interactive `
    -RunLevel Limited

Register-ScheduledTask `
    -TaskName $taskName `
    -Action $action `
    -Trigger $trigger `
    -Settings $settings `
    -Principal $principal `
    -Description "VCC Agent — управление компьютером с телефона" `
    -Force | Out-Null

Ok "Задача «$taskName» создана: запуск при входе пользователя $user"

# ---------------------------------------------------------------------------
# Брандмауэр
# ---------------------------------------------------------------------------

$rules = @(
    @{ Name = "VCC Agent (TCP 8765)"; Protocol = "TCP"; Port = 8765 },
    @{ Name = "VCC Agent (UDP 8766)"; Protocol = "UDP"; Port = 8766 }
)

if (-not $SkipFirewall) {
    if ($admin) {
        foreach ($rule in $rules) {
            try {
                Remove-NetFirewallRule -DisplayName $rule.Name -ErrorAction SilentlyContinue
                New-NetFirewallRule `
                    -DisplayName $rule.Name `
                    -Direction Inbound `
                    -Action Allow `
                    -Protocol $rule.Protocol `
                    -LocalPort $rule.Port `
                    -Profile Any `
                    -RemoteAddress LocalSubnet `
                    -Description "VCC Agent — доступ с телефона в локальной сети" `
                    -ErrorAction Stop | Out-Null
                Ok "$($rule.Name): разрешено из локальной сети"
            } catch {
                Warn "Не удалось создать правило $($rule.Name): $($_.Exception.Message)"
            }
        }
    } else {
        Warn "Правила брандмауэра не созданы: нужны права администратора."
        Write-Host "  Запустите этот скрипт от имени администратора или выполните setup-wol.ps1."
    }
} else {
    Warn "Правила брандмауэра не изменялись (-SkipFirewall)"
}

# ---------------------------------------------------------------------------
# Запуск и проверка
# ---------------------------------------------------------------------------

$port = 8765
$configPath = Join-Path $agentDir "config.json"
if (Test-Path $configPath) {
    try {
        $config = Get-Content -Path $configPath -Raw -Encoding UTF8 | ConvertFrom-Json
        if ($config.port) {
            $port = [int]$config.port
        }
    } catch {
        Warn "Не удалось прочитать config.json, использую порт 8765"
    }
}

if (-not $NoStart) {
    $alreadyRunning = $false
    try {
        Invoke-RestMethod -Uri "http://127.0.0.1:$port/api/ping" -TimeoutSec 2 | Out-Null
        $alreadyRunning = $true
    } catch {
        $alreadyRunning = $false
    }

    if ($alreadyRunning) {
        Ok "Агент уже запущен на порту $port"
    } else {
        Start-ScheduledTask -TaskName $taskName
        Write-Host "  Запускаю агент…"

        $started = $false
        for ($i = 0; $i -lt 20; $i++) {
            Start-Sleep -Milliseconds 500
            try {
                $ping = Invoke-RestMethod -Uri "http://127.0.0.1:$port/api/ping" -TimeoutSec 2
                $started = $true
                Ok "Агент отвечает: $($ping.name), порт $port"
                break
            } catch {
                $started = $false
            }
        }

        if (-not $started) {
            Warn "Агент не ответил за 10 секунд."
            Write-Host "  Проверьте agent\vcc-agent.log и запустите start-agent.bat вручную."
        }
    }
} else {
    Warn "Агент не запускался (-NoStart). Он запустится при следующем входе в Windows."
}

# ---------------------------------------------------------------------------
# Итог
# ---------------------------------------------------------------------------

Write-Host ""
Write-Host "Готово." -ForegroundColor White
Write-Host "Задача автозапуска: $taskName"
Write-Host "Остановить сейчас: Stop-ScheduledTask -TaskName `"$taskName`""
Write-Host "Удалить автозапуск: .\uninstall-autostart.ps1"
Write-Host ""

$pairing = Join-Path $agentDir "pairing.txt"
if (Test-Path $pairing) {
    Write-Host "Данные для подключения телефона:" -ForegroundColor White
    Get-Content -Path $pairing -Encoding UTF8 | ForEach-Object { Write-Host "  $_" }
    Write-Host ""
}
