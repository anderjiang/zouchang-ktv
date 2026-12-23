param(
    [switch]$IncludeFfmpeg,
    [switch]$CleanData
)

$ErrorActionPreference = "Stop"

$RepoRoot = Split-Path -Parent $PSScriptRoot
$DistRoot = Join-Path $RepoRoot "dist"
$AppImageDir = Join-Path $DistRoot "zouchang-ktv"
$PackagingDir = Join-Path $RepoRoot "build\packaging"
$InputDir = Join-Path $PackagingDir "input"
$RuntimeDir = Join-Path $PackagingDir "runtime"
$DllSource = Join-Path $RepoRoot "native\win64\libmpv-2.dll"
$FfmpegSource = Join-Path $RepoRoot "native\win64\ffmpeg.exe"
$FfprobeSource = Join-Path $RepoRoot "native\win64\ffprobe.exe"

if (-not (Test-Path $DllSource)) {
    Write-Host "libmpv-2.dll not found; running fetch-libmpv.ps1..."
    & (Join-Path $PSScriptRoot "fetch-libmpv.ps1")
}

if ($IncludeFfmpeg -and (-not (Test-Path $FfmpegSource) -or -not (Test-Path $FfprobeSource))) {
    Write-Host "IncludeFfmpeg set and ffmpeg/ffprobe missing; running fetch-ffmpeg.ps1..."
    & (Join-Path $PSScriptRoot "fetch-ffmpeg.ps1")
}

Push-Location $RepoRoot
try {
    Write-Host "Running tests and preparing application libraries..."
    & .\gradlew.bat test prepareAppLibs --no-daemon
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle test/prepareAppLibs failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

$DataBackupDir = Join-Path $PackagingDir "_data_backup"
$ExistingDataDir = Join-Path $AppImageDir "data"
if (Test-Path $DataBackupDir) { Remove-Item -Recurse -Force $DataBackupDir }
if (-not $CleanData -and (Test-Path $ExistingDataDir)) {
    Write-Host "Preserving existing dist\zouchang-ktv\data..."
    Move-Item -Path $ExistingDataDir -Destination $DataBackupDir -Force
}

if (Test-Path $RuntimeDir) { Remove-Item -Recurse -Force $RuntimeDir }
if (Test-Path $AppImageDir) { Remove-Item -Recurse -Force $AppImageDir }
New-Item -ItemType Directory -Force -Path $DistRoot | Out-Null

$JlinkCmd = (Get-Command "jlink" -ErrorAction Stop).Source
$JpackageCmd = (Get-Command "jpackage" -ErrorAction Stop).Source

Write-Host "Building slim Java 17 runtime with jlink..."
& $JlinkCmd `
    --add-modules "java.base,java.desktop,java.sql,java.logging,java.naming,java.net.http,java.xml,jdk.crypto.ec,jdk.charsets,jdk.unsupported" `
    --strip-debug `
    --no-man-pages `
    --no-header-files `
    --compress=2 `
    --output $RuntimeDir
if ($LASTEXITCODE -ne 0) { throw "jlink failed with exit code $LASTEXITCODE" }

Write-Host "Packaging portable Windows app-image with jpackage..."
$SongMgrLauncherProps = Join-Path $PackagingDir "songmgr-launcher.properties"
[System.IO.File]::WriteAllText($SongMgrLauncherProps, "arguments=--songmgr`n", (New-Object System.Text.UTF8Encoding($false)))

& $JpackageCmd `
    --type app-image `
    --name "zouchang-ktv" `
    --app-version "1.2.0" `
    --input $InputDir `
    --main-jar "zouchang-ktv-1.2.0.jar" `
    --main-class "com.winktv.MainKt" `
    --runtime-image $RuntimeDir `
    --dest $DistRoot `
    --java-options "-Dfile.encoding=UTF-8" `
    --java-options "-Djna.encoding=UTF-8" `
    --java-options "-Dsun.awt.noerasebackground=true" `
    --add-launcher "SongMgr=$SongMgrLauncherProps"
if ($LASTEXITCODE -ne 0) { throw "jpackage failed with exit code $LASTEXITCODE" }

$TargetNativeDir = Join-Path $AppImageDir "native\win64"
New-Item -ItemType Directory -Force -Path $TargetNativeDir | Out-Null
Copy-Item (Join-Path $RepoRoot "native\win64\*.dll") $TargetNativeDir -Force
if (Test-Path $FfmpegSource) { Copy-Item $FfmpegSource $TargetNativeDir -Force }
if (Test-Path $FfprobeSource) { Copy-Item $FfprobeSource $TargetNativeDir -Force }

$TargetLicensesDir = Join-Path $AppImageDir "licenses"
New-Item -ItemType Directory -Force -Path $TargetLicensesDir | Out-Null
$RootLicense = Join-Path $RepoRoot "LICENSE"
$ThirdPartyNotices = Join-Path $RepoRoot "THIRD_PARTY_LICENSES.txt"
$NotoOfl = Join-Path $RepoRoot "src\main\resources\fonts\OFL.txt"
if (Test-Path $RootLicense) { Copy-Item $RootLicense (Join-Path $AppImageDir "LICENSE.txt") -Force }
if (Test-Path $ThirdPartyNotices) { Copy-Item $ThirdPartyNotices (Join-Path $AppImageDir "THIRD_PARTY_LICENSES.txt") -Force }
if (Test-Path $NotoOfl) { Copy-Item $NotoOfl (Join-Path $TargetLicensesDir "NotoSansTC-OFL.txt") -Force }

if (-not $CleanData -and (Test-Path $DataBackupDir)) {
    Move-Item -Path $DataBackupDir -Destination (Join-Path $AppImageDir "data") -Force
}
New-Item -ItemType Directory -Force -Path (Join-Path $AppImageDir "data\Songs") | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $AppImageDir "data\Imported") | Out-Null

Write-Host ""
Write-Host "Portable build complete -> $AppImageDir"
Write-Host "Run $AppImageDir\zouchang-ktv.exe to launch zouchang-ktv player."
Write-Host "Run $AppImageDir\SongMgr.exe to launch Modern SongMgr."
