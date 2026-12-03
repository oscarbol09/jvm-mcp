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
