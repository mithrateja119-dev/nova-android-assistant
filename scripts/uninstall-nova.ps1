<#
.SYNOPSIS
  Portable guarded full-uninstallation script for Nova Android (com.skyagent).

.DESCRIPTION
  Completely removes ONLY `com.skyagent` from the specified authorized Android
  device when the user intentionally wants to remove Nova (for example, to use
  a payment app such as Google Pay without Nova installed).

  Full uninstallation deletes ALL Nova app-private data (stored API keys,
  Android Keystore credentials, preferences, captured photos, and the
  downloaded Qwen local model).

  Supports standard PowerShell -WhatIf (dry-run mode). Never uses `-k`,
  never runs `pm clear`, and never removes any other package.
#>
[CmdletBinding(SupportsShouldProcess = $true, ConfirmImpact = 'High')]
param(
    [Parameter(Mandatory = $true)]
    [string]$Serial,
    [string]$ExpectedModel = "",
    [string]$AdbPath = ""
)

$ErrorActionPreference = 'Stop'
$PackageToRemove = 'com.skyagent'
$RequiredPhrase = "UNINSTALL $PackageToRemove"

function Resolve-AdbPath {
    param([string]$Explicit)
    if ($Explicit) {
        if (-not (Test-Path $Explicit)) { throw "Specified ADB path not found: $Explicit" }
        return (Resolve-Path $Explicit).Path
    }
    $cmd = Get-Command 'adb' -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $sdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
    $fallback = Join-Path $sdkRoot 'platform-tools\adb.exe'
    if (Test-Path $fallback) { return $fallback }
    throw "ADB not found. Install Android SDK Platform-Tools or pass -AdbPath."
}

Write-Host "=== Nova Guarded Uninstaller ($PackageToRemove) ===" -ForegroundColor Cyan

# 1. Verify ADB availability.
$adb = Resolve-AdbPath -Explicit $AdbPath
Write-Host "[OK] ADB: $adb"

# 2. Verify target device is connected, authorized, and matches expected model (when provided).
$deviceLines = & $adb devices
$matchedLine = $deviceLines | Where-Object { $_ -match "^$([regex]::Escape($Serial))\s+" } | Select-Object -First 1
if (-not $matchedLine) {
    throw "Target device '$Serial' is not connected. Connected devices:`n$($deviceLines -join "`n")"
}
$state = ($matchedLine -split '\s+')[1].Trim()
if ($state -ne 'device') {
    throw "Target device '$Serial' is not authorized/ready (state='$state'). Authorize USB debugging and retry."
}
$actualModel = (& $adb -s $Serial shell getprop ro.product.model).Trim()
if ($ExpectedModel -and ($actualModel -ne $ExpectedModel)) {
    throw "Device model mismatch on '$Serial': expected '$ExpectedModel', got '$actualModel'. Aborting safely."
}
Write-Host "[OK] Device: $Serial (model=$actualModel, state=$state)"

# 3. Check current installation status.
$pmPath = (& $adb -s $Serial shell pm path $PackageToRemove).Trim()
$isInstalled = ($pmPath -match '^package:')
Write-Host "[INFO] Package targeted for removal: $PackageToRemove (currently installed: $isInstalled)"

# 4. Clearly explain data loss.
Write-Host ""
Write-Host "WARNING - FULL UNINSTALLATION DATA LOSS NOTICE:" -ForegroundColor Yellow
Write-Host "  Package to remove : $PackageToRemove"
Write-Host "  Target device     : $Serial ($actualModel)"
Write-Host "  Command           : adb -s $Serial uninstall $PackageToRemove"
Write-Host "  Data deleted      : ALL app-private data, including:"
Write-Host "                      - Stored cloud API credentials and Android Keystore entries"
Write-Host "                      - Downloaded Qwen3 0.6B local model file (filesDir/models/)"
Write-Host "                      - Saved preferences, chat history, and app-private photos"
Write-Host "                      - Accessibility Service & microphone permission grants"
Write-Host "  You will need to reinstall Nova, re-enable Accessibility, re-enter API keys,"
Write-Host "  and re-download the Qwen model the next time you use Nova."
Write-Host ""

# 5. Honor -WhatIf cleanly (zero changes made to device).
if ($WhatIfPreference) {
    Write-Host "[WHATIF] Would prompt for exact confirmation phrase '$RequiredPhrase' and run:" -ForegroundColor Green
    Write-Host "[WHATIF]   $adb -s $Serial uninstall $PackageToRemove" -ForegroundColor Green
    Write-Host "[WHATIF] No package was uninstalled and no data was cleared." -ForegroundColor Green
    exit 0
}

if (-not $isInstalled) {
    Write-Host "[INFO] '$PackageToRemove' is not currently installed on $Serial. Nothing to remove." -ForegroundColor Green
    exit 0
}

# 6. Require explicit typed confirmation phrase before executing.
$typed = Read-Host "To proceed with FULL UNINSTALLATION, type exactly: $RequiredPhrase"
if ($typed -cne $RequiredPhrase) {
    Write-Host "[ABORTED] Confirmation phrase did not match. '$PackageToRemove' was NOT uninstalled." -ForegroundColor Yellow
    exit 1
}

# 7. Execute strictly `adb uninstall com.skyagent` (no `-k`, no `pm clear`, no other package).
if ($PSCmdlet.ShouldProcess("$PackageToRemove on $Serial ($actualModel)", "adb uninstall $PackageToRemove")) {
    Write-Host "Executing: adb -s $Serial uninstall $PackageToRemove" -ForegroundColor Yellow
    $uninstallOut = & $adb -s $Serial uninstall $PackageToRemove 2>&1
    $uninstallExit = $LASTEXITCODE
    Write-Host ($uninstallOut -join "`n")
    if ($uninstallExit -ne 0 -or ($uninstallOut -notmatch '\bSuccess\b')) {
        throw "Uninstallation failed (exit=$uninstallExit)."
    }

    # 8. Verify package is no longer installed.
    $postPath = (& $adb -s $Serial shell pm path $PackageToRemove).Trim()
    if ($postPath -match '^package:') {
        throw "Post-uninstall verification failed: '$PackageToRemove' still appears installed ($postPath)."
    }
    Write-Host "[OK] Full uninstallation complete. '$PackageToRemove' is no longer installed on $Serial." -ForegroundColor Green
}
