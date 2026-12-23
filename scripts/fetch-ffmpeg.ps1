$ErrorActionPreference = "Stop"

$RepoRoot = Split-Path -Parent $PSScriptRoot
$OutDir = Join-Path $RepoRoot "native\win64"
$FfmpegPath = Join-Path $OutDir "ffmpeg.exe"
$FfprobePath = Join-Path $OutDir "ffprobe.exe"

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

if ((Test-Path $FfmpegPath) -and (Test-Path $FfprobePath)) {
    Write-Host "ffmpeg.exe ($((Get-Item $FfmpegPath).Length) bytes) & ffprobe.exe ($((Get-Item $FfprobePath).Length) bytes) already exist in $OutDir"
    exit 0
}

$Headers = @{ "User-Agent" = "zouchang-ktv-builder" }
$ZipPath = Join-Path $OutDir "_ffmpeg_tmp.zip"
$TempExtract = Join-Path $OutDir "_ffmpeg_extract"
if (Test-Path $ZipPath) { Remove-Item -Force $ZipPath }
if (Test-Path $TempExtract) { Remove-Item -Recurse -Force $TempExtract }

try {
    $DownloadUrl = $null
    $DownloadName = "ffmpeg-release-essentials.zip"

    try {
        Write-Host "Querying GitHub API for BtbN/FFmpeg-Builds latest release..."
        $Release = Invoke-RestMethod -Uri "https://api.github.com/repos/BtbN/FFmpeg-Builds/releases/latest" -Headers $Headers
        $Asset = $Release.assets | Where-Object {
            $_.name -match "win64-gpl.*\.zip$" -and $_.name -notmatch "shared"
        } | Select-Object -First 1
        if ($Asset) {
            $DownloadUrl = $Asset.browser_download_url
            $DownloadName = $Asset.name
        }
    } catch {
        Write-Warning "GitHub API lookup failed ($($_.Exception.Message)); falling back to gyan.dev essentials build."
    }

    if (-not $DownloadUrl) {
        $DownloadUrl = "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip"
    }

    Write-Host "Downloading $DownloadName..."
    Invoke-WebRequest -Uri $DownloadUrl -OutFile $ZipPath -Headers $Headers

    New-Item -ItemType Directory -Force -Path $TempExtract | Out-Null
    Write-Host "Extracting FFmpeg archive..."
    Expand-Archive -Path $ZipPath -DestinationPath $TempExtract -Force

    $FoundFfmpeg = Get-ChildItem -Path $TempExtract -Recurse -Filter "ffmpeg.exe" | Select-Object -First 1
    $FoundFfprobe = Get-ChildItem -Path $TempExtract -Recurse -Filter "ffprobe.exe" | Select-Object -First 1
    if (-not $FoundFfmpeg -or -not $FoundFfprobe) {
        throw "ffmpeg.exe or ffprobe.exe not found inside $DownloadName"
    }

    Copy-Item $FoundFfmpeg.FullName $FfmpegPath -Force
    Copy-Item $FoundFfprobe.FullName $FfprobePath -Force
    Write-Host "Installed ffmpeg.exe -> $FfmpegPath"
    Write-Host "Installed ffprobe.exe -> $FfprobePath"

    $VerLine = (& $FfprobePath -version 2>&1 | Select-Object -First 1)
    if ($VerLine) { Write-Host "Verified: $VerLine" }
} finally {
    if (Test-Path $TempExtract) { Remove-Item -Recurse -Force $TempExtract }
    if (Test-Path $ZipPath) { Remove-Item -Force $ZipPath }
}
