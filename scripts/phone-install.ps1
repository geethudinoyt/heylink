[CmdletBinding()]
param(
    [string]$Apk
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
if (-not $Apk) { $Apk = Join-Path $root "dist\HeyLink-release.apk" }

$adb = Join-Path $root ".toolchain\android-sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) {
    $found = Get-Command adb -ErrorAction SilentlyContinue
    if (-not $found) { throw "adb not found. Install Android platform-tools or plug the phone into a PC with adb." }
    $adb = $found.Source
}
if (-not (Test-Path $Apk)) { throw "APK not found: $Apk" }

$devices = & $adb devices | Select-String "device$"
if (-not $devices) {
    throw "No phone connected. Enable USB debugging and allow this PC on the phone first."
}

# Stops the install-time verifier from blocking the sideloaded APK.
& $adb shell settings put global verifier_verify_adb_installs 0 | Out-Null
& $adb shell settings put global package_verifier_enable 0 | Out-Null

& $adb install -r $Apk
if ($LASTEXITCODE -ne 0) {
    throw "Install failed. If Play Protect showed a block, turn off 'Scan apps with Play Protect' (Play Store > profile > Play Protect > gear) and retry."
}

Write-Host ""
Write-Host "Installed. Two Android settings can still hide HeyLink features on a sideloaded app:"
Write-Host "  Notification access: Settings > Apps > HeyLink > menu > 'Allow restricted settings', then"
Write-Host "    HeyLink > Settings > Phone notifications > Open notification access."
Write-Host "  Play Protect: Play Store > profile > Play Protect > gear > turn off 'Scan apps with Play Protect'"
Write-Host "    (this is the only way to stop it from blocking or warning about sideloaded apps)."
