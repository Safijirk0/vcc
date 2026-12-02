# VCC — настройка Wake-on-LAN и брандмауэра для Windows.
#
# Запуск от имени администратора:
#   powershell -ExecutionPolicy Bypass -File .\setup-wol.ps1
#
# Только проверка, без изменений:
#   powershell -ExecutionPolicy Bypass -File .\setup-wol.ps1 -CheckOnly
#
# Параметры:
#   -KeepFastStartup     не отключать быстрый запуск Windows
#   -SkipFirewall        не создавать правила брандмауэра
#   -SkipAdapterRestart  не перезапускать сетевой адаптер

[CmdletBinding()]
param(
    [switch]$CheckOnly,
    [switch]$KeepFastStartup,
    [switch]$SkipFirewall,
    [switch]$SkipAdapterRestart
)

$ErrorActionPreference = "Stop"
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

function Test-Admin {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($identity)
    return $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

function Get-BroadcastAddress([string]$ipAddress, [int]$prefixLength) {
    try {
        $bytes = [System.Net.IPAddress]::Parse($ipAddress).GetAddressBytes()
        if ($bytes.Length -ne 4) { return "" }
        $result = New-Object int[] 4
        for ($i = 0; $i -lt 4; $i++) {
            $bits = $prefixLength - ($i * 8)
            if ($bits -ge 8) {
                $maskByte = 255
            } elseif ($bits -le 0) {
                $maskByte = 0
            } else {
                $maskByte = 255 - [int]([math]::Pow(2, 8 - $bits) - 1)
            }
            $result[$i] = ([int]$bytes[$i] -band $maskByte) -bor (255 - $maskByte)
        }
        return ($result -join ".")
    } catch {
        return ""
    }
}

function Step([string]$text) {
    Write-Host ""
    Write-Host "== $text ==" -ForegroundColor Cyan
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

Write-Host ""
Write-Host "VCC — настройка Wake-on-LAN" -ForegroundColor White
Write-Host "Права администратора: $(if ($admin) { 'да' } else { 'нет' })"

# ---------------------------------------------------------------------------
# Поиск основного Ethernet-адаптера
# ---------------------------------------------------------------------------

Step "Сетевой адаптер"

$adapters = @(Get-NetAdapter -Physical -ErrorAction SilentlyContinue | Where-Object {
    $_.Status -eq "Up" -and
    $_.MediaType -eq "802.3" -and
    $_.InterfaceDescription -notmatch "Virtual|VMware|VirtualBox|Hyper-V|Loopback|TAP|VPN|Radmin"
})

if ($adapters.Count -eq 0) {
    Fail "Не найден активный Ethernet-адаптер."
    Write-Host "  Подключите кабель Ethernet. Wi-Fi для Wake-on-LAN обычно не подходит."
    exit 1
}

$adapter = $adapters[0]
foreach ($candidate in $adapters) {
    $candidateConfig = Get-NetIPConfiguration -InterfaceIndex $candidate.ifIndex -ErrorAction SilentlyContinue
    if ($candidateConfig -and $candidateConfig.IPv4DefaultGateway) {
        $adapter = $candidate
        break
    }
}

$ipConfig = Get-NetIPConfiguration -InterfaceIndex $adapter.ifIndex -ErrorAction SilentlyContinue
$ip = ""
$prefix = 24
if ($ipConfig -and $ipConfig.IPv4Address) {
    $ip = ($ipConfig.IPv4Address | Select-Object -First 1).IPAddress
    $prefix = ($ipConfig.IPv4Address | Select-Object -First 1).PrefixLength
}

$mac = $adapter.MacAddress.ToUpper().Replace("-", ":")
$broadcast = ""
if ($ip) {
    $broadcast = Get-BroadcastAddress $ip $prefix
}

Write-Host "  Адаптер : $($adapter.Name)"
Write-Host "  Модель  : $($adapter.InterfaceDescription)"
Write-Host "  MAC     : $mac"
Write-Host "  IP      : $ip$(if ($prefix) { "/$prefix" })"
if ($broadcast) {
    Write-Host "  Broadcast: $broadcast"
}
Write-Host "  Скорость: $($adapter.LinkSpeed)"

$driver = Get-CimInstance Win32_PnPSignedDriver -ErrorAction SilentlyContinue |
    Where-Object { $_.DeviceID -eq $adapter.PnPDeviceID } |
    Select-Object -First 1
if ($driver) {
    Write-Host "  Драйвер : $($driver.DriverVersion) от $($driver.DriverDate.ToString('yyyy-MM-dd'))"
}

# ---------------------------------------------------------------------------
# Текущее состояние WoL
# ---------------------------------------------------------------------------

Step "Состояние Wake-on-LAN"

$wakeProgrammable = @()
$wakeArmed = @()
try { $wakeProgrammable = @(powercfg /devicequery wake_programmable 2>$null) } catch { }
try { $wakeArmed = @(powercfg /devicequery wake_armed 2>$null) } catch { }

$supportsWol = $false
foreach ($line in $wakeProgrammable) {
    if ($line.Trim() -eq $adapter.InterfaceDescription) {
        $supportsWol = $true
        break
    }
}

$isArmed = $false
foreach ($line in $wakeArmed) {
    if ($line.Trim() -eq $adapter.InterfaceDescription) {
        $isArmed = $true
        break
    }
}

if ($supportsWol) {
    Ok "Windows видит поддержку Wake-on-LAN у адаптера"
} else {
    Warn "Windows не видит поддержку Wake-on-LAN у адаптера"
    Warn "Обычно помогает обновление драйвера Realtek с сайта производителя платы"
}

if ($isArmed) {
    Ok "Адаптер разрешён как устройство пробуждения"
} else {
    Warn "Адаптер не разрешён как устройство пробуждения"
}

try {
    $pm = Get-NetAdapterPowerManagement -Name $adapter.Name -ErrorAction Stop
    Write-Host "  WakeOnMagicPacket: $($pm.WakeOnMagicPacket)"
} catch {
    Warn "Драйвер не предоставляет управление питанием через Windows"
}

$wolProps = @(Get-NetAdapterAdvancedProperty -Name $adapter.Name -ErrorAction SilentlyContinue |
    Where-Object { $_.RegistryKeyword -match "Wake|PME|Magic" -or $_.DisplayName -match "Wake|Magic|PME" })
if ($wolProps.Count -gt 0) {
    foreach ($prop in $wolProps) {
        Write-Host "  $($prop.DisplayName): $($prop.DisplayValue)"
    }
} else {
    Warn "В свойствах драйвера нет параметров Wake on Magic Packet"
}

# Ключ адаптера в реестре
$classKey = "HKLM:\SYSTEM\CurrentControlSet\Control\Class\{4d36e972-e325-11ce-bfc1-08002be10318}"
$adapterKey = $null
foreach ($subKey in Get-ChildItem $classKey -ErrorAction SilentlyContinue) {
    $props = Get-ItemProperty $subKey.PSPath -ErrorAction SilentlyContinue
    if ($props.NetCfgInstanceId -eq $adapter.InterfaceGuid) {
        $adapterKey = $subKey.PSPath
        break
    }
}

if ($adapterKey) {
    $wolMagic = (Get-ItemProperty -Path $adapterKey -Name "*WakeOnMagicPacket" -ErrorAction SilentlyContinue)."*WakeOnMagicPacket"
    $wolPattern = (Get-ItemProperty -Path $adapterKey -Name "*WakeOnPattern" -ErrorAction SilentlyContinue)."*WakeOnPattern"
    $pme = (Get-ItemProperty -Path $adapterKey -Name "EnablePME" -ErrorAction SilentlyContinue).EnablePME
    Write-Host "  Реестр *WakeOnMagicPacket: $wolMagic"
    Write-Host "  Реестр *WakeOnPattern  : $wolPattern"
    Write-Host "  Реестр EnablePME       : $pme"
} else {
    Warn "Не найден ключ реестра адаптера"
}

# ---------------------------------------------------------------------------
# Быстрый запуск
# ---------------------------------------------------------------------------

Step "Быстрый запуск Windows"

$fastKey = "HKLM:\SYSTEM\CurrentControlSet\Control\Session Manager\Power"
$fastStartup = (Get-ItemProperty -Path $fastKey -Name "HiberbootEnabled" -ErrorAction SilentlyContinue).HiberbootEnabled
if ($fastStartup -eq 0) {
    Ok "Быстрый запуск отключён"
} elseif ($null -eq $fastStartup) {
    Warn "Параметр HiberbootEnabled не найден"
} else {
    Warn "Быстрый запуск включён — он мешает пробуждению из выключенного состояния"
}

# ---------------------------------------------------------------------------
# Брандмауэр
# ---------------------------------------------------------------------------

Step "Брандмауэр Windows"

$rules = @(
    @{ Name = "VCC Agent (TCP 8765)"; Protocol = "TCP"; Port = 8765 },
    @{ Name = "VCC Agent (UDP 8766)"; Protocol = "UDP"; Port = 8766 }
)

foreach ($rule in $rules) {
    $existing = Get-NetFirewallRule -DisplayName $rule.Name -ErrorAction SilentlyContinue
    if ($existing) {
        Ok "$($rule.Name): правило есть"
    } else {
        Warn "$($rule.Name): правила нет"
    }
}

# ---------------------------------------------------------------------------
# Режим только проверки
# ---------------------------------------------------------------------------

if ($CheckOnly) {
    Step "Итог"
    if ($supportsWol) {
        Ok "Wake-on-LAN поддерживается Windows"
    } else {
        Warn "Windows не видит WoL. Обновите драйвер Realtek и проверьте BIOS."
    }
    if ($fastStartup -eq 0) {
        Ok "Быстрый запуск отключён"
    } else {
        Warn "Быстрый запуск включён — запустите скрипт без -CheckOnly"
    }
    Write-Host ""
    Write-Host "Для применения настроек запустите PowerShell от имени администратора:"
    Write-Host "  powershell -ExecutionPolicy Bypass -File `"$PSCommandPath`""
    exit 0
}

if (-not $admin) {
    Step "Нужны права администратора"
    Fail "Изменение настроек WoL и брандмауэра требует прав администратора."
    Write-Host ""
    Write-Host "Откройте PowerShell от имени администратора и выполните:"
    Write-Host "  powershell -ExecutionPolicy Bypass -File `"$PSCommandPath`""
    exit 1
}

# ---------------------------------------------------------------------------
# Применение настроек WoL
# ---------------------------------------------------------------------------

Step "Включение Wake-on-Magic-Packet"

if ($adapterKey) {
    $changed = $false

    $currentMagic = (Get-ItemProperty -Path $adapterKey -Name "*WakeOnMagicPacket" -ErrorAction SilentlyContinue)."*WakeOnMagicPacket"
    if ($currentMagic -ne "1") {
        Set-ItemProperty -Path $adapterKey -Name "*WakeOnMagicPacket" -Value "1" -Type String
        $changed = $true
    }

    $currentPattern = (Get-ItemProperty -Path $adapterKey -Name "*WakeOnPattern" -ErrorAction SilentlyContinue)."*WakeOnPattern"
    if ($currentPattern -ne "1") {
        Set-ItemProperty -Path $adapterKey -Name "*WakeOnPattern" -Value "1" -Type String
        $changed = $true
    }

    $currentPme = (Get-ItemProperty -Path $adapterKey -Name "EnablePME" -ErrorAction SilentlyContinue).EnablePME
    if ($currentPme -ne 1) {
        Set-ItemProperty -Path $adapterKey -Name "EnablePME" -Value 1 -Type DWord
        $changed = $true
    }

    if ($changed) {
        Ok "Параметры WoL записаны в реестр"
    } else {
        Ok "Параметры WoL уже включены"
    }
} else {
    Warn "Не удалось записать параметры WoL в реестр"
}

try {
    Set-NetAdapterPowerManagement -Name $adapter.Name -WakeOnMagicPacket Enabled -ErrorAction Stop
    Ok "WakeOnMagicPacket включён через управление питанием"
} catch {
    Warn "Драйвер не принял WakeOnMagicPacket: $($_.Exception.Message)"
}

$powercfgResult = & powercfg /deviceenablewake "$($adapter.InterfaceDescription)" 2>&1
if ($LASTEXITCODE -eq 0) {
    Ok "Адаптер добавлен в список устройств пробуждения"
} else {
    $powercfgResult2 = & powercfg /deviceenablewake "$($adapter.Name)" 2>&1
    if ($LASTEXITCODE -eq 0) {
        Ok "Адаптер добавлен в список устройств пробуждения"
    } else {
        Warn "powercfg не смог включить пробуждение: $powercfgResult"
    }
}

if (-not $SkipAdapterRestart) {
    Warn "Перезапускаю сетевой адаптер, связь прервётся на несколько секунд…"
    try {
        Restart-NetAdapter -Name $adapter.Name -Confirm:$false -ErrorAction Stop
        Start-Sleep -Seconds 2
        Ok "Адаптер перезапущен"
    } catch {
        Warn "Не удалось перезапустить адаптер: $($_.Exception.Message)"
        Warn "Перезагрузите компьютер, чтобы настройки вступили в силу"
    }
}

# ---------------------------------------------------------------------------
# Быстрый запуск
# ---------------------------------------------------------------------------

if (-not $KeepFastStartup) {
    Step "Отключение быстрого запуска"
    $currentFast = (Get-ItemProperty -Path $fastKey -Name "HiberbootEnabled" -ErrorAction SilentlyContinue).HiberbootEnabled
    if ($currentFast -ne 0) {
        Set-ItemProperty -Path $fastKey -Name "HiberbootEnabled" -Value 0 -Type DWord
        Ok "Быстрый запуск отключён"
        Warn "Изменение применится после следующего выключения или перезагрузки"
    } else {
        Ok "Быстрый запуск уже отключён"
    }
} else {
    Warn "Быстрый запуск не изменён (параметр -KeepFastStartup)"
}

# ---------------------------------------------------------------------------
# Брандмауэр
# ---------------------------------------------------------------------------

if (-not $SkipFirewall) {
    Step "Правила брандмауэра"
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
    Warn "Правила брандмауэра не изменялись (параметр -SkipFirewall)"
}

# ---------------------------------------------------------------------------
# Итог
# ---------------------------------------------------------------------------

Step "Готово"

$wakeArmedAfter = @()
try { $wakeArmedAfter = @(powercfg /devicequery wake_armed 2>$null) } catch { }
$armedAfter = $false
foreach ($line in $wakeArmedAfter) {
    if ($line.Trim() -eq $adapter.InterfaceDescription) {
        $armedAfter = $true
        break
    }
}
if ($armedAfter) {
    Ok "Windows разрешает пробуждение по этому адаптеру"
} else {
    Warn "Windows всё ещё не видит адаптер как устройство пробуждения"
    Warn "Обновите драйвер Realtek и проверьте настройки BIOS"
}

Write-Host ""
Write-Host "Что проверить в BIOS (при загрузке: Del или F2):" -ForegroundColor White
Write-Host "  • Power On By PCI-E / Wake on LAN / Wake Up Event Setup — Enabled"
Write-Host "  • ErP / EuP — Disabled (иначе сетевая карта обесточена)"
Write-Host "  • Deep Sleep / Deep S5 — Disabled, если есть"
Write-Host ""
Write-Host "Проверка:" -ForegroundColor White
Write-Host "  1. Запустите агент: start-agent.bat"
Write-Host "  2. Выключите ПК из Android-приложения (или через Пуск)."
Write-Host "  3. Подождите 15–20 секунд и нажмите «Включить» в приложении."
Write-Host ""
Write-Host "Если не просыпается:"
Write-Host "  • нужен кабель Ethernet (Wi-Fi обычно не поддерживает WoL);"
Write-Host "  • обновите драйвер Realtek с сайта производителя платы;"
Write-Host "  • отключите изоляцию клиентов на роутере;"
Write-Host "  • проверьте, что блок питания подаёт дежурное питание (ErP off)."
Write-Host ""
Write-Host "MAC для приложения: $mac"
if ($broadcast) {
    Write-Host "Broadcast: $broadcast"
}
Write-Host ""
