$ErrorActionPreference = "Stop"

$RepoRoot = Split-Path -Parent $PSScriptRoot
$DllPath = Join-Path $RepoRoot "native\win64\libmpv-2.dll"

if (-not (Test-Path $DllPath)) {
    Write-Host "libmpv-2.dll missing, fetching..."
    & (Join-Path $PSScriptRoot "fetch-libmpv.ps1")
}

Push-Location $RepoRoot
try {
    $DistDataDir = Join-Path $RepoRoot "dist\zouchang-ktv\data"
    if (Test-Path (Join-Path $DistDataDir "ktv.db")) {
        Write-Host "Using existing library data dir: $DistDataDir"
        & .\gradlew.bat run "-Dwinktv.dataDir=$DistDataDir"
    } else {
        & .\gradlew.bat run
    }
} finally {
    Pop-Location
}
