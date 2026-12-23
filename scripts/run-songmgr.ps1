$ErrorActionPreference = "Stop"

$RepoRoot = Split-Path -Parent $PSScriptRoot
$DllPath = Join-Path $RepoRoot "native\win64\libmpv-2.dll"

if (-not (Test-Path $DllPath)) {
    Write-Host "libmpv-2.dll missing, fetching..."
    & (Join-Path $PSScriptRoot "fetch-libmpv.ps1")
}

Push-Location $RepoRoot
try {
    & .\gradlew.bat run "--args=--songmgr"
} finally {
    Pop-Location
}
