<#
.SYNOPSIS
  Portable guarded installation / in-place update script for Nova Android (com.skyagent).

.DESCRIPTION
  Verifies ADB, device authorization, optional expected device model, APK
  existence, optional/manifest APK SHA-256 checksum, APK signature (and
  optional expected signing certificate SHA-256 fingerprint), and application
  ID before installing strictly via `adb install -r`.

  Never uninstalls Nova, never clears app data, and never changes Android
  accessibility settings. Fails safely on any mismatch.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$Serial,
    [string]$ExpectedModel = "",
    [string]$ApkPath = "",
    [string]$ChecksumManifest = "",
    [string]$ExpectedCertSha256 = "",
    [string]$AdbPath = "",
    [string]$BuildToolsDir = "",
    [switch]$CheckOnly
)

$ErrorActionPreference = 'Stop'
$ExpectedPackage = 'com.skyagent'

function Resolve-ToolPath {
    param([string]$Explicit, [string]$CommandName, [string[]]$Fallbacks)
    if ($Explicit) {
        if (-not (Test-Path $Explicit)) { throw "Specified tool not found: $Explicit" }
        return (Resolve-Path $Explicit).Path
    }
    $cmd = Get-Command $CommandName -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    foreach ($candidate in $Fallbacks) {
        if ($candidate -and (Test-Path $candidate)) { return $candidate }
    }
    throw "Required tool '$CommandName' not found. Install Android SDK Platform/Build Tools or pass an explicit path."
}

# 1. Resolve APK and checksum manifest using paths relative to $PSScriptRoot.
$repoRoot = Split-Path -Parent $PSScriptRoot
if (-not $ApkPath) {
    $candidates = @(
        (Join-Path $PSScriptRoot 'nova-h5.1-debug.apk'),
        (Join-Path $repoRoot 'deployment\nova-h5.1-debug.apk'),
        (Join-Path $repoRoot 'app\build\outputs\apk\debug\app-debug.apk')
    )
    $ApkPath = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
    if (-not $ApkPath) {
        throw "No APK found. Build the debug APK first or pass -ApkPath explicitly."
    }
}
if (-not $ChecksumManifest) {
    $sameDir = Join-Path (Split-Path -Parent $ApkPath) 'SHA256SUMS.txt'
    if (Test-Path $sameDir) { $ChecksumManifest = $sameDir }
}

Write-Host "=== Nova Guarded Installer ($ExpectedPackage) ===" -ForegroundColor Cyan

# 2. Verify ADB & build-tools availability.
$sdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$adb = Resolve-ToolPath -Explicit $AdbPath -CommandName 'adb' -Fallbacks @(
    (Join-Path $sdkRoot 'platform-tools\adb.exe')
)
if (-not $BuildToolsDir) {
    $btRoot = Join-Path $sdkRoot 'build-tools'
    if (Test-Path $btRoot) {
        $latest = Get-ChildItem $btRoot -Directory | Sort-Object Name -Descending | Select-Object -First 1
        if ($latest) { $BuildToolsDir = $latest.FullName }
    }
}
if (-not $BuildToolsDir -or -not (Test-Path $BuildToolsDir)) {
    throw "Android SDK build-tools directory not found under '$sdkRoot\build-tools'. Pass -BuildToolsDir."
}
$apksigner = Join-Path $BuildToolsDir 'apksigner.bat'
$aapt2 = Join-Path $BuildToolsDir 'aapt2.exe'
if (-not (Test-Path $apksigner)) { throw "apksigner.bat not found: $apksigner" }
if (-not (Test-Path $aapt2)) { throw "aapt2.exe not found: $aapt2" }
Write-Host "[OK] ADB: $adb"
Write-Host "[OK] Build Tools: $BuildToolsDir"

# 3. Verify target device is connected, authorized, and matches expected model (when provided).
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

# 4. Verify APK exists.
if (-not (Test-Path $ApkPath)) {
    throw "Expected APK not found: $ApkPath"
}
$ApkPath = (Resolve-Path $ApkPath).Path
$apkSize = (Get-Item $ApkPath).Length
Write-Host "[OK] APK: $ApkPath ($apkSize bytes)"

# 5. Verify APK SHA-256 against checksum manifest (mandatory when manifest exists or is passed).
$actualApkSha256 = (Get-FileHash $ApkPath -Algorithm SHA256).Hash.ToLowerInvariant()
if ($ChecksumManifest) {
    if (-not (Test-Path $ChecksumManifest)) {
        throw "Checksum manifest not found: $ChecksumManifest. Refusing unverified APK installation."
    }
    $manifestLine = Get-Content $ChecksumManifest | Where-Object { $_ -match '^[0-9a-fA-F]{64}\s+' } | Select-Object -First 1
    if (-not $manifestLine) {
        throw "No valid SHA-256 entry found in checksum manifest: $ChecksumManifest"
    }
    $expectedApkSha256 = ($manifestLine -split '\s+')[0].Trim().ToLowerInvariant()
    if ($actualApkSha256 -ne $expectedApkSha256) {
        throw "APK SHA-256 mismatch!`n  Expected: $expectedApkSha256`n  Actual:   $actualApkSha256"
    }
    Write-Host "[OK] APK SHA-256 verified against manifest: $actualApkSha256"
} else {
    Write-Host "[INFO] APK SHA-256 (no SHA256SUMS.txt supplied): $actualApkSha256"
}

# 6. Verify APK signature via apksigner (and enforce exact fingerprint when -ExpectedCertSha256 is supplied).
$certOutput = & $apksigner verify --print-certs $ApkPath 2>&1
if ($LASTEXITCODE -ne 0) {
    throw "apksigner verification failed for '$ApkPath':`n$($certOutput -join "`n")"
}
$certMatch = $certOutput | Select-String 'Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]+)' | Select-Object -First 1
if (-not $certMatch) {
    throw "Could not extract Signer #1 certificate SHA-256 digest from apksigner output."
}
$actualCertSha256 = $certMatch.Matches[0].Groups[1].Value.ToLowerInvariant()
if ($ExpectedCertSha256) {
    $normalizedExpectedCert = $ExpectedCertSha256.Replace(':', '').Trim().ToLowerInvariant()
    if ($actualCertSha256 -ne $normalizedExpectedCert) {
        throw "Signing certificate mismatch!`n  Expected: $normalizedExpectedCert`n  Actual:   $actualCertSha256"
    }
    Write-Host "[OK] Signing certificate fingerprint verified."
} else {
    Write-Host "[OK] APK signature valid (Signer #1 SHA-256: $actualCertSha256)"
    Write-Host "[TIP] Pass -ExpectedCertSha256 <fingerprint> to pin updates to a specific signing key."
}

# 7. Verify application ID is com.skyagent.
$badging = & $aapt2 dump badging $ApkPath 2>&1
if ($LASTEXITCODE -ne 0) {
    throw "aapt2 dump badging failed for '$ApkPath':`n$($badging -join "`n")"
}
$pkgMatch = $badging | Select-String "^package:\s+name='([^']+)'\s+versionCode='([^']+)'\s+versionName='([^']+)'" | Select-Object -First 1
if (-not $pkgMatch) {
    throw "Could not read package metadata from APK."
}
$actualPkg = $pkgMatch.Matches[0].Groups[1].Value
$verCode = $pkgMatch.Matches[0].Groups[2].Value
$verName = $pkgMatch.Matches[0].Groups[3].Value
if ($actualPkg -ne $ExpectedPackage) {
    throw "Application ID mismatch! Expected '$ExpectedPackage', got '$actualPkg'. Aborting."
}
Write-Host "[OK] Package metadata: $actualPkg (versionCode=$verCode, versionName=$verName)"

if ($CheckOnly) {
    Write-Host "[CHECK-ONLY] All pre-install checks passed. No installation was performed." -ForegroundColor Green
    exit 0
}

# 8. Install in-place via `adb install -r` (never uninstall, never clear data).
Write-Host "Installing $ExpectedPackage onto $Serial ($actualModel) with 'adb install -r'..." -ForegroundColor Yellow
$installOutput = & $adb -s $Serial install -r $ApkPath 2>&1
$installExit = $LASTEXITCODE
Write-Host ($installOutput -join "`n")
if ($installExit -ne 0 -or ($installOutput -notmatch '\bSuccess\b')) {
    throw "Installation failed (exit=$installExit). Nova was not uninstalled and app data was not cleared."
}

# 9. Verify Android recognizes com.skyagent as installed.
$pmPath = (& $adb -s $Serial shell pm path $ExpectedPackage).Trim()
if (-not $pmPath -or $pmPath -notmatch '^package:') {
    throw "Post-install verification failed: '$ExpectedPackage' was not reported by 'pm path'."
}
Write-Host "[OK] Verified installed: $pmPath" -ForegroundColor Green
Write-Host "Reminder: If this was a fresh install after a full uninstall, re-enable Nova Accessibility Service and re-enter API keys / Qwen model." -ForegroundColor Cyan
