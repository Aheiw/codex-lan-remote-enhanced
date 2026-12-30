#Requires -Version 7.0
[CmdletBinding()]
param(
    [ValidateSet('Quick','Standard','Compatibility','Package','ReleaseCheck','Performance')]
    [string]$Mode = 'Quick',
    [string]$NodePath,
    [string]$JavaPath = $env:JAVA_HOME,
    [string]$SdkPath = $env:ANDROID_HOME,
    [string]$GradlePath,
    [string]$GradleUserHome = $env:GRADLE_USER_HOME,
    [string]$WorkRoot = $env:CODEX_LAN_VERIFY_ROOT,
    [string]$ReuseInstalledPlugin,
    [switch]$Offline,
    [switch]$AllowDownloads,
    [string]$ReleaseDir,
    [string]$ExpectedSignerSha256,
    [string]$ExpectedBuildInfoSha256,
    [string]$Baseline,
    [string]$PackageRoot
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$root = Split-Path -Parent $PSScriptRoot
$androidModes = @('Standard','Compatibility')
$scoped = @{
    JavaPath = $androidModes + 'ReleaseCheck'; SdkPath = $androidModes + 'ReleaseCheck'
    GradlePath = $androidModes; GradleUserHome = $androidModes
    AllowDownloads = 'Package'; ReuseInstalledPlugin = 'Package'; PackageRoot = 'Package'
    ReleaseDir = 'ReleaseCheck'; ExpectedSignerSha256 = 'ReleaseCheck'; ExpectedBuildInfoSha256 = 'ReleaseCheck'
    Baseline = 'Performance'
}
foreach ($key in $PSBoundParameters.Keys) {
    if ($scoped.ContainsKey($key) -and $Mode -notin $scoped[$key]) { throw "-$key is not supported in $Mode mode." }
    if ($PSBoundParameters[$key] -is [string] -and [string]::IsNullOrWhiteSpace($PSBoundParameters[$key])) {
        throw "-$key must not be blank."
    }
}
if ($AllowDownloads -and ($Offline -or $ReuseInstalledPlugin)) { throw '-AllowDownloads conflicts with -Offline or -ReuseInstalledPlugin.' }
if ($Mode -eq 'ReleaseCheck' -and (-not $ReleaseDir -or -not $NodePath -or
    $ExpectedSignerSha256 -notmatch '\A[0-9a-fA-F]{64}\z' -or $ExpectedBuildInfoSha256 -notmatch '\A[0-9a-fA-F]{64}\z')) {
    throw 'ReleaseCheck requires -ReleaseDir, trusted -NodePath, independent -ExpectedSignerSha256 and -ExpectedBuildInfoSha256.'
}
if ($Mode -eq 'Performance' -and ($Baseline -cnotmatch '\A[a-zA-Z0-9][a-zA-Z0-9._/-]*\z' -or $Baseline.Contains('..') -or
    $Baseline -match '(^|/)(?:\w*_)?HEAD$' -or $Baseline -cmatch '^refs/(?!tags/)')) {
    throw 'Performance requires -Baseline (trusted local Git commit or tag).'
}
if (-not $SdkPath) { $SdkPath = $env:ANDROID_SDK_ROOT }
$packageOptions = @{}
if ($PackageRoot) {
    # Resolve against the caller before changing to the project directory.
    $packageOptions.PackageRoot = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($PackageRoot)
    if (Test-Path -LiteralPath $packageOptions.PackageRoot -PathType Leaf) { throw '-PackageRoot must be a directory.' }
    if (-not $WorkRoot) { $WorkRoot = $packageOptions.PackageRoot }
}
if (-not $WorkRoot) {
    # Keep Android checks and their Node fixtures on the configured build volume.
    $WorkRoot = if ($Mode -in $androidModes -and $GradleUserHome) {
        Join-Path $GradleUserHome 'codex-lan-builds'
    } else {
        Join-Path $root '.local/verification'
    }
}
$WorkRoot = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($WorkRoot)
if (Test-Path -LiteralPath $WorkRoot -PathType Leaf) { throw '-WorkRoot must be a directory.' }
foreach ($dir in @($ReuseInstalledPlugin, $ReleaseDir)) {
    if ($dir -and -not (Test-Path -LiteralPath $dir -PathType Container)) { throw "Missing $Mode input directory." }
}
if ($ReuseInstalledPlugin) { $ReuseInstalledPlugin = (Resolve-Path -LiteralPath $ReuseInstalledPlugin).ProviderPath }
if ($ReleaseDir) { $ReleaseDir = (Resolve-Path -LiteralPath $ReleaseDir).ProviderPath }
if (-not $NodePath -and $Mode -eq 'Package' -and $ReuseInstalledPlugin) {
    $NodePath = Join-Path $ReuseInstalledPlugin 'runtime/node.exe'
}
if (-not $NodePath) { $NodePath = (Get-Command node.exe -CommandType Application -ErrorAction Stop).Source }
if (-not (Test-Path -LiteralPath $NodePath -PathType Leaf) -or (Split-Path -Leaf $NodePath) -ine 'node.exe') {
    throw 'Supply an existing trusted node.exe with -NodePath.'
}
$NodePath = (Resolve-Path -LiteralPath $NodePath).ProviderPath
$tools = $null
if ($Mode -in $androidModes -or $Mode -eq 'ReleaseCheck') {
    $tools = & "$PSScriptRoot/android-toolchain.ps1" -JavaPath $JavaPath -SdkPath $SdkPath `
        -GradlePath $GradlePath -GradleUserHome $GradleUserHome -Offline -ReleaseCheck:($Mode -eq 'ReleaseCheck')
    $JavaPath = $tools.JavaPath
    $SdkPath = $tools.SdkPath
    if ($Mode -in $androidModes) { & "$PSScriptRoot/prepare-easytier.ps1" -Offline }
}
if ($Mode -ne 'Package') { $null = Get-Command git -CommandType Application -ErrorAction Stop }
if ($Mode -in 'Quick','Standard','Compatibility','Package') {
    $null = Get-Command powershell.exe -CommandType Application -ErrorAction Stop
}

function Invoke-NodeChecks([string[]]$Files) {
    & $NodePath --test --test-concurrency=1 @Files
    if ($LASTEXITCODE) { throw "$Mode Node tests failed (exit $LASTEXITCODE)." }
}

function Invoke-AndroidChecks {
    $build = Join-Path $WorkRoot ('android-' + [guid]::NewGuid().ToString('N').Substring(0,16))
    $params = @('-TestOnly','-Offline','-BuildRoot',$build,'-JavaPath',$JavaPath,'-SdkPath',$SdkPath,
                '-GradlePath',$tools.GradlePath,'-GradleUserHome',$tools.GradleUserHome)
    if ($Mode -eq 'Compatibility') { $params += '-Compatibility' }
    # Keep Gradle's temp, SDK and PATH overrides out of the caller.
    & "$PSHOME/pwsh.exe" -NoProfile -NonInteractive -File "$PSScriptRoot/build-android.ps1" @params
    if ($LASTEXITCODE) { throw "$Mode offline Android checks failed (exit $LASTEXITCODE). Inspect the failing Gradle stage above." }
    $reports = Get-ChildItem -LiteralPath "$build/app/test-results/testDebugUnitTest" -Filter 'TEST-*.xml' -File
    $count = $skipped = 0
    foreach ($report in $reports) {
        $suite = ([xml](Get-Content -Raw -LiteralPath $report.FullName)).testsuite
        if (-not $suite -or $suite.tests -notmatch '^\d+$' -or $suite.skipped -notmatch '^\d+$' -or
            $suite.failures -notmatch '^\d+$' -or $suite.errors -notmatch '^\d+$') { throw "Invalid Android report: $($report.Name)" }
        $count += [int]$suite.tests
        $skipped += [int]$suite.skipped
        if ([int]$suite.failures -or [int]$suite.errors) { throw "Failed Android suite: $($report.Name)" }
    }
    if ($count -le $skipped) { throw 'No Android tests executed.' }
    Write-Output "Android: $count tests, $skipped skipped. Reports: $build/app/test-results/testDebugUnitTest"
}

$saved = @{}
Push-Location -LiteralPath $root
try {
    $tmp = Join-Path $WorkRoot ('verify-' + [guid]::NewGuid().ToString('N').Substring(0,16))
    $null = New-Item -ItemType Directory -Path $tmp
    $vars = @{TEMP=$tmp; TMP=$tmp; CODEX_HOME="$tmp/codex"; CODEX_LAN_DATA_DIR="$tmp/lan"
              CODEX_PLUS_STATE_DIR="$tmp/plus"; CODEXX_DB_PATH="$tmp/codexx.db"
              NODE_OPTIONS=$null; NODE_PATH=$null; GIT_NO_LAZY_FETCH='1'; GIT_TERMINAL_PROMPT='0'}
    if ($tools) {
        $vars.JAVA_HOME = $JavaPath
        $vars.CODEX_LAN_TEST_KEYTOOL = Join-Path $JavaPath 'bin/keytool.exe'
    }
    foreach ($name in $vars.Keys) {
        $saved[$name] = [Environment]::GetEnvironmentVariable($name)
        if ($null -eq $vars[$name]) { Remove-Item -LiteralPath "Env:$name" -ErrorAction SilentlyContinue }
        else { [Environment]::SetEnvironmentVariable($name, $vars[$name]) }
    }
    if ($Mode -eq 'Package' -and $ReuseInstalledPlugin) {
        $hashes = & "$PSScriptRoot/desktop-dependency-hashes.ps1" -Json ([IO.File]::ReadAllText("$ReuseInstalledPlugin/dependency-hashes.json"))
        if ((Get-FileHash -LiteralPath $NodePath).Hash -ne $hashes['node.exe']) { throw 'Reused Node hash mismatch.' }
    }
    $version = & $NodePath -p "process.arch === 'x64' ? process.version : 'unsupported'"
    if ($LASTEXITCODE -or $version -isnot [string] -or $version -cnotmatch '\Av(\d+)\.\d+\.\d+\z' -or
        [int]$Matches[1] -lt 24 -or ($Mode -ne 'Quick' -and [int]$Matches[1] -ne 24)) {
        throw 'Node 24 x64 required (Quick also accepts newer x64 versions).'
    }
    Write-Output "$Mode / Node $version"
    & $NodePath scripts/verify-source.mjs
    if ($LASTEXITCODE) { throw 'Source, metadata or link check failed.' }
    if ($Mode -in 'Quick','Standard','Compatibility') {
        & git diff --check
        if ($LASTEXITCODE) { throw 'Working tree diff check failed.' }
        & git diff --cached --check
        if ($LASTEXITCODE) { throw 'Staged diff check failed.' }
        & "$PSScriptRoot/check-powershell.ps1" -ExpectedMajor 7
        & powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "$PSScriptRoot/check-powershell.ps1" -ExpectedMajor 5
        if ($LASTEXITCODE) { throw 'Windows PowerShell source parsing failed.' }
    }
    switch ($Mode) {
        Quick {
            Invoke-NodeChecks @('tests/benchmark-record.test.mjs','tests/benchmark-compare.test.mjs',
                'tests/desktop-web-status.test.mjs','tests/wired-lan.test.mjs')
        }
        Standard {
            Invoke-NodeChecks @('tests/*.test.mjs')
            Invoke-AndroidChecks
            & "$root/tests/verify-project.ps1" -NodePath $NodePath -WorkRoot $WorkRoot
            & "$root/tests/verify-public-release.ps1" -SdkPath $SdkPath -WorkRoot $WorkRoot
        }
        Compatibility {
            Invoke-NodeChecks @('tests/gateway.test.mjs','tests/uploads.test.mjs','tests/thread-state.test.mjs',
                'tests/desktop-bridge.test.mjs','tests/live-recovery.test.mjs','tests/wired-lan.test.mjs')
            Invoke-AndroidChecks
        }
        Package {
            $outputs = @(& "$PSScriptRoot/build-desktop-plugin.ps1" @packageOptions -NodePath $NodePath `
                -ReuseInstalledPlugin $ReuseInstalledPlugin -AllowDownloads:$AllowDownloads)
            $outputs
            $zips = @($outputs | Where-Object { $_ -is [string] -and $_.EndsWith('.zip') })
            if ($zips.Count -ne 1) { throw 'Expected one verified desktop ZIP from this build.' }
            & "$root/tests/verify-desktop-package.ps1" -ZipPath $zips[0] -NodePath $NodePath -WorkRoot $tmp
        }
        ReleaseCheck {
            & "$PSScriptRoot/verify-public-release.ps1" -ReleaseDir $ReleaseDir -SdkPath $SdkPath `
                -ExpectedSignerSha256 $ExpectedSignerSha256 -ExpectedBuildInfoSha256 $ExpectedBuildInfoSha256 -NodePath $NodePath
        }
        Performance {
            & $NodePath scripts/benchmark-record.mjs $Baseline
            if ($LASTEXITCODE) { throw 'Performance recording failed.' }
        }
    }
} finally {
    foreach ($name in $saved.Keys) {
        if ($null -eq $saved[$name]) { Remove-Item -LiteralPath "Env:$name" -ErrorAction SilentlyContinue }
        else { [Environment]::SetEnvironmentVariable($name, $saved[$name]) }
    }
    Pop-Location
}
