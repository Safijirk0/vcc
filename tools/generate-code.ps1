<#
.SYNOPSIS
    Generates VCC access codes (tokens) using a cryptographically secure RNG.

.DESCRIPTION
    The code alphabet excludes ambiguous characters (0, O, 1, I, L).
    By default the script only prints codes. Use -WriteConfig to replace the
    token in agent\config.json. Restart the agent afterwards, then enter the
    new code in the Android app.

.PARAMETER Length
    Code length, 6-32 characters. Default: 8.

.PARAMETER Count
    Number of codes to print, 1-50. Default: 1.

.PARAMETER WriteConfig
    Write the first generated code to agent\config.json.

.PARAMETER ConfigPath
    Path to config.json. Default: ..\agent\config.json relative to this script.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\generate-code.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\generate-code.ps1 -Count 5

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\tools\generate-code.ps1 -WriteConfig
#>
param(
    [ValidateRange(6, 32)]
    [int]$Length = 8,

    [ValidateRange(1, 50)]
    [int]$Count = 1,

    [switch]$WriteConfig,

    [string]$ConfigPath = (Join-Path $PSScriptRoot "..\agent\config.json")
)

$ErrorActionPreference = "Stop"
$alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

function New-VccCode {
    param([int]$CodeLength)

    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $bytes = New-Object byte[] ($CodeLength * 2)
        $chars = New-Object char[] $CodeLength
        $index = 0
        while ($index -lt $CodeLength) {
            $rng.GetBytes($bytes)
            foreach ($value in $bytes) {
                # Alphabet has exactly 32 characters, so the low 5 bits are uniform.
                $chars[$index] = $alphabet[$value -band 31]
                $index++
                if ($index -ge $CodeLength) {
                    break
                }
            }
        }
        return -join $chars
    } finally {
        $rng.Dispose()
    }
}

if ($WriteConfig -and $Count -gt 1) {
    throw "Use -Count 1 together with -WriteConfig."
}

$codes = @()
for ($i = 0; $i -lt $Count; $i++) {
    $codes += New-VccCode -CodeLength $Length
}

Write-Host ""
Write-Host "VCC code generator"
Write-Host "=================="
Write-Host "Length: $Length, entropy: $([math]::Round($Length * 5, 1)) bits"
Write-Host ""
Write-Host "Generated code(s):"
foreach ($code in $codes) {
    Write-Host "  $code"
}

if (-not $WriteConfig) {
    Write-Host ""
    Write-Host "To apply a code, put it into agent\config.json (token) and restart the agent."
    Write-Host "Or run: .\tools\generate-code.ps1 -WriteConfig"
    exit 0
}

$resolved = $ConfigPath
if (-not [System.IO.Path]::IsPathRooted($resolved)) {
    $resolved = Join-Path (Get-Location).Path $resolved
}
$resolved = [System.IO.Path]::GetFullPath($resolved)
if (-not (Test-Path (Split-Path -Parent $resolved))) {
    New-Item -ItemType Directory -Force (Split-Path -Parent $resolved) | Out-Null
}

$config = $null
if (Test-Path $resolved) {
    try {
        $config = Get-Content $resolved -Raw -Encoding UTF8 | ConvertFrom-Json
    } catch {
        throw "Cannot read ${resolved}: $($_.Exception.Message)"
    }
}

if ($null -eq $config) {
    $config = [pscustomobject]@{
        bind               = "0.0.0.0"
        port               = 8765
        token              = $codes[0]
        shutdown_delay     = 15
        allowed_actions    = @("shutdown", "restart", "sleep", "lock", "cancel")
        screenshot_enabled = $true
        screenshot_width   = 1280
        screenshot_quality = 75
        log_level          = "INFO"
    }
} else {
    if ($config.PSObject.Properties.Name -contains "token") {
        $config.token = $codes[0]
    } else {
        $config | Add-Member -NotePropertyName token -NotePropertyValue $codes[0]
    }
}

$json = $config | ConvertTo-Json -Depth 10
[System.IO.File]::WriteAllText($resolved, $json + "`n", (New-Object System.Text.UTF8Encoding($false)))

$port = 8765
if ($config.PSObject.Properties.Name -contains "port") {
    $port = [int]$config.port
}

$candidates = @()
try {
    $candidates = @(Get-NetIPConfiguration -ErrorAction SilentlyContinue |
        Where-Object { $_.IPv4DefaultGateway -ne $null -and $_.NetAdapter.Status -eq "Up" } |
        ForEach-Object { $_.IPv4Address.IPAddress } |
        Where-Object { $_ -and $_ -notlike "127.*" -and $_ -notlike "169.254.*" } |
        Select-Object -Unique)
} catch {
    $candidates = @()
}
if ($candidates.Count -eq 0) {
    try {
        $candidates = @([System.Net.Dns]::GetHostAddresses([System.Net.Dns]::GetHostName()) |
            Where-Object {
                $_.AddressFamily -eq [System.Net.Sockets.AddressFamily]::InterNetwork -and
                -not $_.IPAddressToString.StartsWith("127.")
            } |
            ForEach-Object { $_.IPAddressToString } |
            Select-Object -Unique)
    } catch {
        $candidates = @()
    }
}
$address = $candidates |
    Where-Object { $_ -match "^(10\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[01])\.)" } |
    Select-Object -First 1
if (-not $address) {
    $address = $candidates | Select-Object -First 1
}
if (-not $address) {
    $address = "<PC-IP>"
}

Write-Host ""
Write-Host "Token written to $resolved"
Write-Host "Restart the agent: start-agent.bat"
Write-Host "Then update the access code in the Android app."
Write-Host ""
Write-Host ("Pairing URL: http://{0}:{1}/#t={2}" -f $address, $port, $codes[0])
Write-Host "If the URL does not open, check agent\pairing.txt after restart."
Write-Host ""
