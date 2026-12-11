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

function Test-PathNormalizationHelpers {
    param([string]$ScriptPath, [string]$InstallDir)

    $tokens = $null
    $parseErrors = $null
    $ast = [System.Management.Automation.Language.Parser]::ParseFile(
        $ScriptPath,
        [ref]$tokens,
        [ref]$parseErrors
    )
    Assert-Condition ($parseErrors.Count -eq 0) "$ScriptPath has PowerShell parse errors: $parseErrors"

    foreach ($functionName in @("Get-NormalizedPathEntry", "Test-PathEntryMatch")) {
        $functionAst = $ast.Find({
            param($node)
            $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and
                $node.Name -eq $functionName
        }, $true)
        Assert-Condition ($null -ne $functionAst) "$ScriptPath is missing $functionName."
        . ([scriptblock]::Create($functionAst.Extent.Text))
    }

    $trailingSeparatorPath = $InstallDir + "\"
    $caseVariantPath = $InstallDir.ToUpperInvariant()
    Assert-Condition (Test-PathEntryMatch $trailingSeparatorPath $InstallDir) "$ScriptPath did not normalize a trailing separator."
    Assert-Condition (Test-PathEntryMatch $caseVariantPath $InstallDir) "$ScriptPath did not compare Windows paths case-insensitively."
    Assert-Condition (-not (Test-PathEntryMatch (Split-Path $InstallDir -Parent) $InstallDir)) "$ScriptPath matched a different directory."

    $rootPath = [System.IO.Path]::GetPathRoot($InstallDir)
    Assert-Condition ((Get-NormalizedPathEntry $rootPath) -eq $rootPath) "$ScriptPath changed a filesystem root while normalizing."
}

function Test-SafeInstallDirHelper {
    param([string]$ScriptPath, [string]$SafeInstallDir)

    $tokens = $null
    $parseErrors = $null
    $ast = [System.Management.Automation.Language.Parser]::ParseFile(
        $ScriptPath,
        [ref]$tokens,
        [ref]$parseErrors
    )
    Assert-Condition ($parseErrors.Count -eq 0) "$ScriptPath has PowerShell parse errors: $parseErrors"

    foreach ($functionName in @("Get-NormalizedPathEntry", "Assert-SafeInstallDir")) {
        $functionAst = $ast.Find({
            param($node)
            $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and
                $node.Name -eq $functionName
        }, $true)
        Assert-Condition ($null -ne $functionAst) "$ScriptPath is missing $functionName."
        . ([scriptblock]::Create($functionAst.Extent.Text))
    }

    Assert-SafeInstallDir -InstallDir $SafeInstallDir

    $unsafeDirs = @(
        "",
        "   ",
        ".",
        "..",
        "./",
        "../",
        "C:\",
        "C:/",
        "\\server\share",
        "\\server\share\",
        $env:USERPROFILE,
        $env:LOCALAPPDATA,
        $env:APPDATA,
        $env:TEMP,
        $env:TMP,
        [System.IO.Path]::GetTempPath(),
        $env:ProgramFiles,
        ${env:ProgramFiles(x86)},
        $env:SystemRoot,
        (Split-Path $env:USERPROFILE -Parent),
        (Split-Path $env:LOCALAPPDATA -Parent),
        "$env:USERPROFILE\jvm-mcp\.."
    ) | Where-Object { $null -ne $_ }

    foreach ($unsafeDir in $unsafeDirs) {
        $rejected = $false
        try {
            Assert-SafeInstallDir -InstallDir $unsafeDir
        } catch {
            $rejected = $true
        }
        Assert-Condition $rejected "$ScriptPath Assert-SafeInstallDir accepted unsafe path '$unsafeDir'."
    }
}

function Test-AdvisoryDoctorHelper {
    param([string]$ScriptPath, [string]$TempDirectory)

    $tokens = $null
    $parseErrors = $null
    $ast = [System.Management.Automation.Language.Parser]::ParseFile(
        $ScriptPath,
        [ref]$tokens,
        [ref]$parseErrors
    )
    Assert-Condition ($parseErrors.Count -eq 0) "$ScriptPath has PowerShell parse errors: $parseErrors"

    $functionAst = $ast.Find({
        param($node)
        $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and
            $node.Name -eq "Invoke-AdvisoryDoctor"
    }, $true)
    Assert-Condition ($null -ne $functionAst) "$ScriptPath is missing Invoke-AdvisoryDoctor."
    . ([scriptblock]::Create($functionAst.Extent.Text))

    $doctorScript = Join-Path $TempDirectory "doctor-fails.cmd"
    Set-Content -LiteralPath $doctorScript -Value "@exit /b 1" -Encoding ASCII
    $previousNativePreference = $PSNativeCommandUseErrorActionPreference
    $previousExitCode = $global:LASTEXITCODE
    try {
        $PSNativeCommandUseErrorActionPreference = $true
        $doctorOutput = Invoke-AdvisoryDoctor -ExecutablePath $doctorScript 6>&1
        Assert-Condition ($global:LASTEXITCODE -eq 0) "Invoke-AdvisoryDoctor did not clear the caller's exit code."
        Assert-Condition (($doctorOutput | Out-String) -match "Doctor check failed; continuing installation.") "Invoke-AdvisoryDoctor did not report the failed doctor check."
    } finally {
        $PSNativeCommandUseErrorActionPreference = $previousNativePreference
        $global:LASTEXITCODE = $previousExitCode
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

    $preservedPath = Join-Path $tempRoot "preserve-this-path"
    $normalizationTarget = Join-Path $tempRoot "path-normalization-target"
    foreach ($scriptPath in @($InstallScript, $UninstallScript)) {
        Test-PathNormalizationHelpers -ScriptPath $scriptPath -InstallDir $normalizationTarget
        Test-SafeInstallDirHelper -ScriptPath $scriptPath -SafeInstallDir (Join-Path $tempRoot ("safe-" + [System.IO.Path]::GetFileName($scriptPath)))
    }

    foreach ($unsafeArg in @($env:USERPROFILE, "C:\")) {
        $installUnsafe = Invoke-PowerShellScript -ScriptPath $InstallScript -ScriptArguments @("-InstallDir", $unsafeArg)
        Assert-Condition ($installUnsafe.ExitCode -ne 0) "install.ps1 accepted unsafe InstallDir '$unsafeArg'."
        $installUninstallUnsafe = Invoke-PowerShellScript -ScriptPath $InstallScript -ScriptArguments @("-Uninstall", "-InstallDir", $unsafeArg)
        Assert-Condition ($installUninstallUnsafe.ExitCode -ne 0) "install.ps1 -Uninstall accepted unsafe InstallDir '$unsafeArg'."
        $uninstallUnsafe = Invoke-PowerShellScript -ScriptPath $UninstallScript -ScriptArguments @("-InstallDir", $unsafeArg)
        Assert-Condition ($uninstallUnsafe.ExitCode -ne 0) "uninstall.ps1 accepted unsafe InstallDir '$unsafeArg'."
    }

    Test-AdvisoryDoctorHelper -ScriptPath $InstallScript -TempDirectory $tempRoot

    foreach ($scriptPath in @($InstallScript, $UninstallScript)) {
        $scriptName = [System.IO.Path]::GetFileName($scriptPath)
        $installDir = Join-Path $tempRoot ("installed-" + $scriptName)
        New-Item -ItemType Directory -Path $installDir | Out-Null
        Set-Content -LiteralPath (Join-Path $installDir "sentinel.txt") -Value "test fixture"

        $previousUserPath = [Environment]::GetEnvironmentVariable("Path", "User")
        $trailingSeparatorPath = $installDir + "\"
        $caseVariantPath = $installDir.ToUpperInvariant()
        [Environment]::SetEnvironmentVariable(
            "Path",
            "$preservedPath;$trailingSeparatorPath;$caseVariantPath",
            "User"
        )
        try {
            if ($scriptPath -eq $InstallScript) {
                $arguments = @("-Uninstall", "-InstallDir", $installDir)
            } else {
                $arguments = @("-InstallDir", $installDir)
            }
            $uninstallResult = Invoke-PowerShellScript -ScriptPath $scriptPath -ScriptArguments $arguments
            Assert-Condition ($uninstallResult.ExitCode -eq 0) "$scriptName failed: $($uninstallResult.Output)"
            Assert-Condition (-not (Test-Path -LiteralPath $installDir)) "$scriptName left the installation directory behind."
            $actualUserPath = [Environment]::GetEnvironmentVariable("Path", "User")
            Assert-Condition ($actualUserPath -eq $preservedPath) "$scriptName did not preserve unrelated User PATH entries."
        } finally {
            [Environment]::SetEnvironmentVariable("Path", $previousUserPath, "User")
        }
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
