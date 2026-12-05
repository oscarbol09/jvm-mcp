<#
.SYNOPSIS
    Official Windows Installer for JVM-MCP.
.DESCRIPTION
    Downloads the pre-compiled standalone distribution from GitHub Releases,
    verifies SHA-256 cryptographic integrity, unpacks into local app data,
    configures user PATH, and verifies installation.
.PARAMETER Version
    Specific release version to install (e.g. "1.2.0" or "v1.2.0"). Defaults to "latest".
.PARAMETER InstallDir
    Target directory for installation. Defaults to "$env:LOCALAPPDATA\jvm-mcp".
.PARAMETER Uninstall
    Completely remove JVM-MCP from the system and clean User PATH.
#>
[CmdletBinding()]
param(
    [string]$Version = "latest",
    [string]$InstallDir = "$env:LOCALAPPDATA\jvm-mcp",
    [switch]$Uninstall,
    [switch]$Help
)

$ErrorActionPreference = "Stop"

if ($Help) {
    Get-Help $MyInvocation.MyCommand.Path
    exit 0
}

$Repo = "oscarbol09/jvm-mcp"
$ExeName = "jvm-mcp.exe"

function Get-NormalizedPathEntry {
    param([string]$PathEntry)

    if ([string]::IsNullOrWhiteSpace($PathEntry)) {
        return $null
    }

    $trimmedPath = $PathEntry.Trim()
    try {
        $normalizedPath = [System.IO.Path]::GetFullPath($trimmedPath)
    } catch {
        $normalizedPath = $trimmedPath
    }

    $root = [System.IO.Path]::GetPathRoot($normalizedPath)
    if ($root -and $normalizedPath.Length -gt $root.Length) {
        return $normalizedPath.TrimEnd([char[]]@('\', '/'))
    }
    return $normalizedPath
}

function Test-PathEntryMatch {
    param([string]$PathEntry, [string]$ExpectedPath)

    $normalizedEntry = Get-NormalizedPathEntry $PathEntry
    $normalizedExpected = Get-NormalizedPathEntry $ExpectedPath
    if (-not $normalizedEntry -or -not $normalizedExpected) {
        return $false
    }
    return [System.StringComparer]::OrdinalIgnoreCase.Equals($normalizedEntry, $normalizedExpected)
}

function Invoke-AdvisoryDoctor {
    param([Parameter(Mandatory)] [string]$ExecutablePath)

    try {
        & $ExecutablePath doctor
    } catch {
        Write-Host "Doctor check failed; continuing installation." -ForegroundColor Yellow
    } finally {
        $global:LASTEXITCODE = 0
    }
}

if ($Uninstall) {
    Write-Host "Uninstalling JVM-MCP..." -ForegroundColor Yellow
    if (Test-Path $InstallDir) {
        Remove-Item -Recurse -Force $InstallDir
        Write-Host "Removed $InstallDir" -ForegroundColor Green
    }
    $userPath = [Environment]::GetEnvironmentVariable("Path", "User")
    if ($userPath) {
        $paths = @($userPath -split ';' | Where-Object {
            -not [string]::IsNullOrWhiteSpace($_) -and -not (Test-PathEntryMatch $_ $InstallDir)
        })
        $newPath = $paths -join ';'
        [Environment]::SetEnvironmentVariable("Path", $newPath, "User")
        Write-Host "Cleaned User PATH environment variable." -ForegroundColor Green
    }
    $sessionPaths = @($env:Path -split ';' | Where-Object {
        -not [string]::IsNullOrWhiteSpace($_) -and -not (Test-PathEntryMatch $_ $InstallDir)
    })
    $env:Path = $sessionPaths -join ';'
    Write-Host "JVM-MCP uninstalled successfully." -ForegroundColor Green
    exit 0
}

# 1. Architecture check (x86_64/AMD64 only)
$arch = $env:PROCESSOR_ARCHITECTURE
if ($arch -ne "AMD64") {
    Write-Error "Unsupported processor architecture: '$arch'. Windows distribution currently supports x86_64/AMD64 only."
    exit 1
}

# 2. Build URLs
$Asset = "jvm-mcp-windows-amd64.zip"
if ($Version -eq "latest") {
    $DownloadUrl = "https://github.com/$Repo/releases/latest/download/$Asset"
    $ShaUrl = "https://github.com/$Repo/releases/latest/download/$Asset.sha256"
    $ChecksumsUrl = "https://github.com/$Repo/releases/latest/download/checksums.txt"
} else {
    $Tag = if ($Version.StartsWith("v")) { $Version } else { "v$Version" }
    $DownloadUrl = "https://github.com/$Repo/releases/download/$Tag/$Asset"
    $ShaUrl = "https://github.com/$Repo/releases/download/$Tag/$Asset.sha256"
    $ChecksumsUrl = "https://github.com/$Repo/releases/download/$Tag/checksums.txt"
}

$TmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("jvm-mcp-install-" + [System.Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $TmpDir | Out-Null

try {
    Write-Host "Downloading JVM-MCP Windows standalone distribution..." -ForegroundColor Cyan
    $ZipPath = Join-Path $TmpDir $Asset
    $ShaPath = Join-Path $TmpDir "$Asset.sha256"

    Invoke-WebRequest -Uri $DownloadUrl -OutFile $ZipPath -UseBasicParsing

    Write-Host "Verifying SHA-256 cryptographic checksum..." -ForegroundColor Cyan

    try {
        Invoke-WebRequest -Uri $ShaUrl -OutFile $ShaPath -UseBasicParsing
        $expectedHash = (Get-Content -Path $ShaPath -Raw).Trim().Split()[0]
    } catch {
        Write-Host "Individual checksum unavailable; trying checksums.txt..." -ForegroundColor Yellow

        $ChecksumsPath = Join-Path $TmpDir "checksums.txt"
        Invoke-WebRequest -Uri $ChecksumsUrl -OutFile $ChecksumsPath -UseBasicParsing

        $checksumPattern = '^\s*([0-9a-fA-F]{64})\s+\*?' +
            [regex]::Escape($Asset) + '\s*$'

        $checksumLine = Get-Content -Path $ChecksumsPath |
            Where-Object { $_ -match $checksumPattern } |
            Select-Object -First 1

        if (-not $checksumLine) {
            throw "Checksum entry for '$Asset' not found in checksums.txt."
        }

        $checksumMatch = [regex]::Match($checksumLine, $checksumPattern)

        if (-not $checksumMatch.Success) {
            throw "Could not extract a valid SHA-256 checksum for '$Asset'."
        }

        $expectedHash = $checksumMatch.Groups[1].Value
    }

    if ([string]::IsNullOrWhiteSpace($expectedHash)) {
        throw "Checksum file is empty or does not contain a hash."
    }

    $expectedHash = $expectedHash.Trim().ToLowerInvariant()

    if ($expectedHash -notmatch '^[0-9a-f]{64}$') {
        throw "Checksum file does not contain a valid 64-character SHA-256 hash."
    }

    $actualHash = (Get-FileHash -Algorithm SHA256 $ZipPath).Hash.ToLower()

    if ($expectedHash -ne $actualHash) {
        throw "SHA-256 verification failed! Expected: $expectedHash, Actual: $actualHash"
    }
    Write-Host "Cryptographic integrity verified." -ForegroundColor Green

    # 3. Extract to staging directory and verify executable exists before touching existing installation
    Write-Host "Extracting package to temporary stage..." -ForegroundColor Cyan
    $ExtractTmp = Join-Path $TmpDir "extracted"
    Expand-Archive -Path $ZipPath -DestinationPath $ExtractTmp

    $stagedRoot = Join-Path $ExtractTmp "jvm-mcp"
    $candidateExe = if (Test-Path $stagedRoot) { Join-Path $stagedRoot $ExeName } else { Join-Path $ExtractTmp $ExeName }
    if (-not (Test-Path $candidateExe)) {
        throw "Executable $ExeName not found in unpacked package."
    }

    # 4. Atomic replacement of existing installation with rollback capability
    Write-Host "Deploying to $InstallDir..." -ForegroundColor Cyan
    $backupDir = $null
    if (Test-Path $InstallDir) {
        $backupDir = Join-Path ([System.IO.Path]::GetTempPath()) ("jvm-mcp-backup-" + [System.Guid]::NewGuid().ToString("N"))
        Move-Item -Path $InstallDir -Destination $backupDir -Force
    }

    try {
        New-Item -ItemType Directory -Path $InstallDir -Force | Out-Null
        if (Test-Path $stagedRoot) {
            Copy-Item -Path "$stagedRoot\*" -Destination $InstallDir -Recurse -Force
        } else {
            Copy-Item -Path "$ExtractTmp\*" -Destination $InstallDir -Recurse -Force
        }
        if ($backupDir -and (Test-Path $backupDir)) {
            Remove-Item -Recurse -Force $backupDir -ErrorAction SilentlyContinue
        }
    } catch {
        if ($backupDir -and (Test-Path $backupDir)) {
            Write-Host "Installation failed. Restoring previous installation..." -ForegroundColor Yellow
            if (Test-Path $InstallDir) { Remove-Item -Recurse -Force $InstallDir }
            Move-Item -Path $backupDir -Destination $InstallDir -Force
        }
        throw
    }

    $InstalledExe = Join-Path $InstallDir $ExeName

    # 5. Update User PATH
    $userPath = [Environment]::GetEnvironmentVariable("Path", "User")
    $pathParts = if ($userPath) {
        @($userPath -split ';' | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | ForEach-Object { $_.Trim() })
    } else {
        @()
    }
    $alreadyInUserPath = @($pathParts | Where-Object { Test-PathEntryMatch $_ $InstallDir }).Count -gt 0
    if (-not $alreadyInUserPath) {
        $pathParts += $InstallDir
        $newUserPath = $pathParts -join ';'
        [Environment]::SetEnvironmentVariable("Path", $newUserPath, "User")
        Write-Host "Added $InstallDir to User PATH." -ForegroundColor Green
    }
    $sessionPaths = @($env:Path -split ';' | Where-Object {
        -not [string]::IsNullOrWhiteSpace($_)
    } | ForEach-Object { $_.Trim() })
    $alreadyInSessionPath = @($sessionPaths | Where-Object { Test-PathEntryMatch $_ $InstallDir }).Count -gt 0
    if (-not $alreadyInSessionPath) {
        $sessionPaths += $InstallDir
        $env:Path = $sessionPaths -join ';'
    }

    Write-Host "`nJVM-MCP installed successfully!" -ForegroundColor Green
    Write-Host "Running initial system diagnostic (jvm-mcp doctor)..." -ForegroundColor Cyan
    Invoke-AdvisoryDoctor -ExecutablePath $InstalledExe

    Write-Host "`nTo get started, restart your terminal or run: jvm-mcp --help" -ForegroundColor Cyan
}
finally {
    Remove-Item -Recurse -Force $TmpDir -ErrorAction SilentlyContinue
}
