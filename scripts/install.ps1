[CmdletBinding()]
param(
    [switch]$AddToPath
)

$ErrorActionPreference = "Stop"

# Works from a clone (uses dist\*.exe) and from the web one-liner:
#   irm https://raw.githubusercontent.com/geethudinoyt/heylink/main/scripts/install.ps1 | iex
$root = if ($PSScriptRoot) { Split-Path -Parent $PSScriptRoot } else { $null }
$targetDir = Join-Path $env:LOCALAPPDATA "HeyLink"
New-Item -ItemType Directory -Force $targetDir | Out-Null

$baseUrl = "https://github.com/geethudinoyt/heylink/releases/latest/download"
foreach ($name in @("heylink.exe", "heylink-gui.exe")) {
    $source = if ($root) { Join-Path $root "dist\$name" } else { $null }
    if (-not $source -or -not (Test-Path $source)) {
        $url = "$baseUrl/$name"
        $source = Join-Path $env:TEMP "heylink-download-$name"
        Write-Host "Downloading $url"
        $curl = Get-Command curl.exe -ErrorAction SilentlyContinue
        if ($curl) {
            & $curl.Source -fsSL $url -o $source
            if ($LASTEXITCODE -ne 0) { throw "download failed: $url" }
        } else {
            Invoke-WebRequest -Uri $url -OutFile $source
        }
    }
    Copy-Item $source (Join-Path $targetDir $name) -Force
}

# Start menu entry for the desktop app.
$startMenu = Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs\HeyLink.lnk"
$shell = New-Object -ComObject WScript.Shell
$shortcut = $shell.CreateShortcut($startMenu)
$shortcut.TargetPath = Join-Path $targetDir "heylink-gui.exe"
$shortcut.WorkingDirectory = $targetDir
$shortcut.Description = "HeyLink - clipboard and files with your phone"
$shortcut.Save()

if ($AddToPath) {
    $old = [Environment]::GetEnvironmentVariable("Path", "User")
    if (($old -split ';') -notcontains $targetDir) {
        [Environment]::SetEnvironmentVariable("Path", "$old;$targetDir", "User")
        Write-Host "Added $targetDir to the user PATH (open a new terminal)."
    }
}

Write-Host "Installed: $targetDir"
Write-Host "Desktop app: $targetDir\heylink-gui.exe (also in the Start menu)"
Write-Host "CLI: $targetDir\heylink.exe --help"
