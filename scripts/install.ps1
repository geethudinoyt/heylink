[CmdletBinding()]
param(
    [switch]$AddToPath
)

$ErrorActionPreference = "Stop"

# Works from a clone (uses dist\heylink.exe) and from the web one-liner:
#   irm https://raw.githubusercontent.com/geethudinoyt/heylink/main/scripts/install.ps1 | iex
$root = if ($PSScriptRoot) { Split-Path -Parent $PSScriptRoot } else { $null }
$source = if ($root) { Join-Path $root "dist\heylink.exe" } else { $null }

if (-not $source -or -not (Test-Path $source)) {
    $url = "https://github.com/geethudinoyt/heylink/releases/latest/download/heylink.exe"
    $source = Join-Path $env:TEMP "heylink-download.exe"
    Write-Host "Downloading $url"
    $curl = Get-Command curl.exe -ErrorAction SilentlyContinue
    if ($curl) {
        & $curl.Source -fsSL $url -o $source
        if ($LASTEXITCODE -ne 0) { throw "download failed" }
    } else {
        Invoke-WebRequest -Uri $url -OutFile $source
    }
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
