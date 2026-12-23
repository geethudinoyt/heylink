[CmdletBinding()]
param(
    [switch]$AddToPath
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$source = Join-Path $root "dist\heylink.exe"
if (-not (Test-Path $source)) {
    throw "dist\heylink.exe is missing. Build it first: cd agent; cargo build --release"
}

$targetDir = Join-Path $env:LOCALAPPDATA "HeyLink"
New-Item -ItemType Directory -Force $targetDir | Out-Null
$target = Join-Path $targetDir "heylink.exe"
Copy-Item $source $target -Force

if ($AddToPath) {
    $old = [Environment]::GetEnvironmentVariable("Path", "User")
    if (($old -split ';') -notcontains $targetDir) {
        [Environment]::SetEnvironmentVariable("Path", "$old;$targetDir", "User")
        Write-Host "Added $targetDir to the user PATH (open a new terminal)."
    }
}

Write-Host "Installed: $target"
if (-not $AddToPath) {
    Write-Host "Run it with: & '$target' --help"
}
