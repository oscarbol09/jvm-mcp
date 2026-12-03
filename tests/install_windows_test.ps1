$ErrorActionPreference = "Stop"

$InstallScript = Join-Path $PSScriptRoot "..\install.ps1"
$UninstallScript = Join-Path $PSScriptRoot "..\uninstall.ps1"

function Invoke-PowerShellScript {
    param(
        [Parameter(Mandatory)] [string]$ScriptPath,
        [Parameter(Mandatory)] [string[]]$ScriptArguments,
        [hashtable]$EnvironmentOverrides = @{}
    )

    $startInfo = [System.Diagnostics.ProcessStartInfo]::new((Join-Path $PSHOME "pwsh.exe"))
    $startInfo.UseShellExecute = $false
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    $startInfo.ArgumentList.Add("-NoLogo")
    $startInfo.ArgumentList.Add("-NoProfile")
    $startInfo.ArgumentList.Add("-File")
    $startInfo.ArgumentList.Add($ScriptPath)
    foreach ($argument in $ScriptArguments) {
        $startInfo.ArgumentList.Add($argument)
    }
    foreach ($name in $EnvironmentOverrides.Keys) {
        $startInfo.Environment[$name] = [string]$EnvironmentOverrides[$name]
    }

    $process = [System.Diagnostics.Process]::Start($startInfo)
    $stdout = $process.StandardOutput.ReadToEnd()
    $stderr = $process.StandardError.ReadToEnd()
    $process.WaitForExit()
    return [pscustomobject]@{
        ExitCode = $process.ExitCode
        Output = $stdout + $stderr
    }
}

function Assert-Condition {
    param([bool]$Condition, [string]$Message)
    if (-not $Condition) {
        throw $Message
    }
}

$tempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("jvm-mcp-installer-test-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $tempRoot | Out-Null

try {
    $helpResult = Invoke-PowerShellScript -ScriptPath $InstallScript -ScriptArguments @("-Help")
    Assert-Condition ($helpResult.ExitCode -eq 0) "install.ps1 -Help failed: $($helpResult.Output)"
    Assert-Condition ($helpResult.Output -match "Official Windows Installer") "install.ps1 -Help did not show installer help."

    $unsupportedResult = Invoke-PowerShellScript `
        -ScriptPath $InstallScript `
        -ScriptArguments @("-InstallDir", (Join-Path $tempRoot "unsupported")) `
        -EnvironmentOverrides @{ PROCESSOR_ARCHITECTURE = "ARM64" }
    Assert-Condition ($unsupportedResult.ExitCode -ne 0) "install.ps1 accepted an unsupported architecture."
    Assert-Condition ($unsupportedResult.Output -match "Unsupported processor architecture") "Architecture failure did not explain the unsupported platform."

    $installDir = Join-Path $tempRoot "installed application"
    New-Item -ItemType Directory -Path $installDir | Out-Null
    Set-Content -LiteralPath (Join-Path $installDir "sentinel.txt") -Value "test fixture"

    $previousUserPath = [Environment]::GetEnvironmentVariable("Path", "User")
    $preservedPath = Join-Path $tempRoot "preserve-this-path"
    [Environment]::SetEnvironmentVariable("Path", "$preservedPath;$installDir", "User")
    try {
        $uninstallResult = Invoke-PowerShellScript `
            -ScriptPath $UninstallScript `
            -ScriptArguments @("-InstallDir", $installDir)
        Assert-Condition ($uninstallResult.ExitCode -eq 0) "uninstall.ps1 failed: $($uninstallResult.Output)"
        Assert-Condition (-not (Test-Path -LiteralPath $installDir)) "uninstall.ps1 left the installation directory behind."
        $actualUserPath = [Environment]::GetEnvironmentVariable("Path", "User")
        Assert-Condition ($actualUserPath -eq $preservedPath) "uninstall.ps1 did not preserve unrelated User PATH entries."
    } finally {
        [Environment]::SetEnvironmentVariable("Path", $previousUserPath, "User")
    }

    Write-Host "Windows installer and uninstaller checks passed."
} finally {
    $resolvedTempRoot = (Resolve-Path -LiteralPath $tempRoot).Path
    $expectedParent = [System.IO.Path]::GetTempPath().TrimEnd('\') + '\'
    if (-not $resolvedTempRoot.StartsWith($expectedParent, [System.StringComparison]::OrdinalIgnoreCase)) {
        throw "Refusing to remove test data outside the temporary directory: $resolvedTempRoot"
    }
    Remove-Item -LiteralPath $resolvedTempRoot -Recurse -Force
}
