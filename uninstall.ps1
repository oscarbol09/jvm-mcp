<#
.SYNOPSIS
    Official Windows Uninstaller for JVM-MCP.
#>
[CmdletBinding()]
param(
    [string]$InstallDir = "$env:LOCALAPPDATA\jvm-mcp",
    [switch]$Help
)

$ErrorActionPreference = "Stop"

if ($Help) {
    Get-Help $MyInvocation.MyCommand.Path
    exit 0
}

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

function Assert-SafeInstallDir {
    param(
        [AllowEmptyString()]
        [AllowNull()]
        [string]$InstallDir
    )

    if ([string]::IsNullOrWhiteSpace($InstallDir)) {
        throw "Unsafe installation directory: path cannot be empty."
    }

    $trimmed = $InstallDir.Trim()
    $trimmedNoEnd = $trimmed.TrimEnd([char[]]@('\', '/'))
    if ($trimmedNoEnd -eq '.' -or $trimmedNoEnd -eq '..' -or $trimmed -match '^[A-Za-z]:$') {
        throw "Unsafe installation directory '$InstallDir'."
    }

    [void][System.IO.Path]::GetFullPath($trimmed)
    $normalized = Get-NormalizedPathEntry $trimmed
    if ([string]::IsNullOrWhiteSpace($normalized)) {
        throw "Unsafe installation directory '$InstallDir'."
    }

    $root = [System.IO.Path]::GetPathRoot($normalized)
    if ($root -and [System.StringComparer]::OrdinalIgnoreCase.Equals(
            $normalized.TrimEnd([char[]]@('\', '/')),
            $root.TrimEnd([char[]]@('\', '/')))) {
        throw "Unsafe installation directory '$InstallDir': filesystem root is prohibited."
    }

    $protectedExact = @(
        $env:USERPROFILE,
        $env:HOME,
        $env:LOCALAPPDATA,
        $env:APPDATA,
        $env:TEMP,
        $env:TMP,
        [System.IO.Path]::GetTempPath(),
        $env:ProgramFiles,
        ${env:ProgramFiles(x86)},
        $env:SystemRoot,
        $env:WINDIR,
        '/home',
        '/Users',
        '/usr',
        '/usr/local',
        '/bin',
        '/sbin',
        '/etc',
        '/var',
        '/opt',
        '/tmp',
        '/root',
        '/Applications',
        '/System',
        '/Library'
    )

    foreach ($candidate in $protectedExact) {
        $normalizedProtected = Get-NormalizedPathEntry $candidate
        if (-not $normalizedProtected) {
            continue
        }
        if ([System.StringComparer]::OrdinalIgnoreCase.Equals($normalized, $normalizedProtected)) {
            throw "Unsafe installation directory '$InstallDir': protected directory '$normalizedProtected' is prohibited."
        }
    }

    $ancestorProtected = @(
        $env:USERPROFILE,
        $env:HOME,
        $env:LOCALAPPDATA
    )
    foreach ($protected in $ancestorProtected) {
        $normalizedProtected = Get-NormalizedPathEntry $protected
        if (-not $normalizedProtected) {
            continue
        }
        $prefix = $normalized.TrimEnd([char[]]@('\', '/')) + [System.IO.Path]::DirectorySeparatorChar
        if ([System.StringComparer]::OrdinalIgnoreCase.Equals($normalized, $normalizedProtected) -or
            $normalizedProtected.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase)) {
            throw "Unsafe installation directory '$InstallDir': cannot target user profile or its ancestor directories."
        }
    }
}

Assert-SafeInstallDir -InstallDir $InstallDir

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

Write-Host "JVM-MCP has been completely uninstalled from Windows." -ForegroundColor Green
