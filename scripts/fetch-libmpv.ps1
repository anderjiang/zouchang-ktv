$ErrorActionPreference = "Stop"

$RepoRoot = Split-Path -Parent $PSScriptRoot
$OutDir = Join-Path $RepoRoot "native\win64"
$DllPath = Join-Path $OutDir "libmpv-2.dll"
$VulkanPath = Join-Path $OutDir "vulkan-1.dll"

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

if (-not (Test-Path $VulkanPath)) {
    Write-Host "Fetching official Khronos Vulkan Loader (vulkan-1.dll) from NuGet Silk.NET.Vulkan.Loader.Native..."
    $NupkgZip = Join-Path $OutDir "_vulkan_loader.zip"
    $VulkanExtract = Join-Path $OutDir "_vulkan_tmp"
    if (Test-Path $VulkanExtract) { Remove-Item -Recurse -Force $VulkanExtract }
    $NugetMeta = Invoke-RestMethod -Uri "https://azuresearch-usnc.nuget.org/query?q=PackageId:Silk.NET.Vulkan.Loader.Native&take=1"
    $Ver = ($NugetMeta.data | Select-Object -First 1).version
    if (-not $Ver) { $Ver = "2025.9.12" }
    Invoke-WebRequest -Uri "https://www.nuget.org/api/v2/package/Silk.NET.Vulkan.Loader.Native/$Ver" -OutFile $NupkgZip
    Expand-Archive -Path $NupkgZip -DestinationPath $VulkanExtract -Force
    $FoundVk = Get-ChildItem -Path $VulkanExtract -Recurse -Filter "vulkan-1.dll" | Where-Object { $_.FullName -match "win-x64" } | Select-Object -First 1
    if (-not $FoundVk) {
        $FoundVk = Get-ChildItem -Path $VulkanExtract -Recurse -Filter "vulkan-1.dll" | Select-Object -First 1
    }
    if ($FoundVk) {
        Copy-Item $FoundVk.FullName $VulkanPath -Force
        Write-Host "Installed vulkan-1.dll ($((Get-Item $VulkanPath).Length) bytes) -> $VulkanPath"
    }
    Remove-Item -Recurse -Force $VulkanExtract
    Remove-Item -Force $NupkgZip
}

if (Test-Path $DllPath) {
    $info = Get-Item $DllPath
    Write-Host "libmpv-2.dll already exists ($($info.Length) bytes): $DllPath"
    exit 0
}

$ExistingArchive = Get-ChildItem -Path $OutDir -Filter "mpv-dev-x86_64-*.7z" | Select-Object -First 1
if ($ExistingArchive) {
    $ArchivePath = $ExistingArchive.FullName
    Write-Host "Using cached archive: $ArchivePath"
} else {
    Write-Host "Querying GitHub API for shinchiro/mpv-winbuild-cmake latest release..."
    $Headers = @{ "User-Agent" = "zouchang-ktv-builder" }
    $Release = Invoke-RestMethod -Uri "https://api.github.com/repos/shinchiro/mpv-winbuild-cmake/releases/latest" -Headers $Headers

    # Select baseline x86_64 (non-v3) mpv-dev archive so it works on all Win10/11 64-bit CPUs
    $Asset = $Release.assets | Where-Object {
        $_.name -match "^mpv-dev-x86_64-\d+.*\.7z$" -and $_.name -notmatch "x86_64-v3"
    } | Select-Object -First 1

    if (-not $Asset) {
        $Asset = $Release.assets | Where-Object {
            $_.name -match "^mpv-dev-x86_64.*\.7z$"
        } | Select-Object -First 1
    }

    if (-not $Asset) {
        throw "Could not find mpv-dev-x86_64*.7z asset in latest release ($($Release.tag_name))."
    }

    $ArchivePath = Join-Path $OutDir $Asset.name
    Write-Host "Downloading $($Asset.name) ($([math]::Round($Asset.size / 1MB, 1)) MB)..."
    Invoke-WebRequest -Uri $Asset.browser_download_url -OutFile $ArchivePath -Headers $Headers
}

$TempExtract = Join-Path $OutDir "_extract_tmp"
if (Test-Path $TempExtract) { Remove-Item -Recurse -Force $TempExtract }
New-Item -ItemType Directory -Force -Path $TempExtract | Out-Null

$SevenZipCandidates = @(
    (Get-Command "7z" -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source -ErrorAction SilentlyContinue),
    (Get-Command "7za" -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source -ErrorAction SilentlyContinue),
    "C:\Program Files\7-Zip\7z.exe",
    "C:\Program Files (x86)\7-Zip\7z.exe"
) | Where-Object { $_ -and (Test-Path $_) }

$WinRarCandidates = @(
    "C:\Program Files\WinRAR\WinRAR.exe",
    "C:\Program Files (x86)\WinRAR\WinRAR.exe"
) | Where-Object { Test-Path $_ }

if ($SevenZipCandidates) {
    $SevenZip = $SevenZipCandidates | Select-Object -First 1
    Write-Host "Extracting using $SevenZip..."
    & $SevenZip x $ArchivePath "-o$TempExtract" -y | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "7-Zip extraction failed with exit code $LASTEXITCODE" }
} elseif ($WinRarCandidates) {
    $WinRar = $WinRarCandidates | Select-Object -First 1
    Write-Host "Extracting using $WinRar..."
    & $WinRar x -y -ibck $ArchivePath "$TempExtract\" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "WinRAR extraction failed with exit code $LASTEXITCODE" }
} else {
    $Standalone7z = Join-Path $TempExtract "7zr.exe"
    Write-Host "Downloading standalone 7zr.exe to extract .7z archive..."
    Invoke-WebRequest -Uri "https://www.7-zip.org/a/7zr.exe" -OutFile $Standalone7z
    & $Standalone7z x $ArchivePath "-o$TempExtract" -y | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "7zr.exe extraction failed with exit code $LASTEXITCODE" }
}

$FoundDll = Get-ChildItem -Path $TempExtract -Recurse -Filter "libmpv-2.dll" | Select-Object -First 1
if (-not $FoundDll) {
    $FoundDll = Get-ChildItem -Path $TempExtract -Recurse -Filter "mpv-2.dll" | Select-Object -First 1
}
if (-not $FoundDll) {
    throw "libmpv-2.dll not found inside archive $ArchivePath"
}

Copy-Item $FoundDll.FullName $DllPath -Force

$FoundInclude = Get-ChildItem -Path $TempExtract -Recurse -Directory -Filter "include" | Select-Object -First 1
if ($FoundInclude) {
    $TargetInclude = Join-Path $OutDir "include"
    if (Test-Path $TargetInclude) { Remove-Item -Recurse -Force $TargetInclude }
    Copy-Item $FoundInclude.FullName $TargetInclude -Recurse -Force
}

Remove-Item -Recurse -Force $TempExtract
Remove-Item -Force $ArchivePath

$Final = Get-Item $DllPath
Write-Host "Successfully installed libmpv-2.dll ($($Final.Length) bytes) -> $DllPath"
