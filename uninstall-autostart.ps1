# VCC — удаление автозапуска агента и правил брандмауэра.
#
# Запуск (желательно от имени администратора):
#   powershell -ExecutionPolicy Bypass -File .\uninstall-autostart.ps1
#
# Настройки и код доступа в agent\config.json не удаляются.

[CmdletBinding()]
param()

$ErrorActionPreference = "SilentlyContinue"
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

function Test-Admin {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($identity)
    return $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

$admin = Test-Admin
$taskName = "VCC Agent"

Write-Host ""
Write-Host "VCC — удаление автозапуска" -ForegroundColor White
Write-Host "Права администратора: $(if ($admin) { 'да' } else { 'нет' })"

Stop-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
Unregister-ScheduledTask -TaskName $taskName -Confirm:$false -ErrorAction SilentlyContinue

if (Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue) {
    Write-Host "  [x] Не удалось удалить задачу «$taskName»" -ForegroundColor Red
    Write-Host "      Запустите скрипт от имени администратора."
} else {
    Write-Host "  [OK] Задача «$taskName» удалена" -ForegroundColor Green
}

$rules = @("VCC Agent (TCP 8765)", "VCC Agent (UDP 8766)")
foreach ($rule in $rules) {
    $existing = Get-NetFirewallRule -DisplayName $rule -ErrorAction SilentlyContinue
    if ($existing) {
        Remove-NetFirewallRule -DisplayName $rule -ErrorAction SilentlyContinue
        if (Get-NetFirewallRule -DisplayName $rule -ErrorAction SilentlyContinue) {
            Write-Host "  [x] Не удалось удалить правило «$rule»" -ForegroundColor Red
            Write-Host "      Нужны права администратора."
        } else {
            Write-Host "  [OK] Правило «$rule» удалено" -ForegroundColor Green
        }
    } else {
        Write-Host "  [OK] Правила «$rule» нет" -ForegroundColor Green
    }
}

Write-Host ""
Write-Host "Автозапуск удалён. Код доступа и настройки сохранены в agent\config.json."
Write-Host "Если агент запущен вручную, закройте его окно."
Write-Host ""
