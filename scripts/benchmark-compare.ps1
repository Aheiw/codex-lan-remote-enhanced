param(
    [Parameter(Mandatory)][string]$BeforeRoot,
    [Parameter(Mandatory)][string]$BuildRoot,
    [Parameter(Mandatory)][string]$ReleaseRoot,
    [string]$JavaPath = $env:JAVA_HOME,
    [string]$SdkPath = $env:ANDROID_HOME,
    [string]$GradleUserHome = $env:GRADLE_USER_HOME,
    [switch]$Micro,
    [switch]$Tail,
    [string]$LiveSource,
    [string]$TransferAndroidJar,
    [ValidateSet('all','cut','recovery','concurrent','download')][string]$TransferMode = 'all',
    [switch]$TraceDownloads,
    [ValidateSet(4096,8192)][int]$PrefixMin = 4096
)
$ErrorActionPreference = 'Stop'
if (($Micro -and $Tail) -or ($TransferAndroidJar -and ($Micro -or $Tail))) { throw 'Choose one benchmark mode' }
if ($LiveSource -and ($Micro -or $Tail -or ($TransferAndroidJar -and $TransferMode -ne 'concurrent'))) { throw 'LiveSource requires the live or concurrent benchmark' }
if ($TransferMode -eq 'concurrent' -and !$LiveSource) { throw 'Concurrent benchmarks require a pre-optimization source snapshot' }
if (!$TransferAndroidJar -and $TransferMode -ne 'all') { throw 'TransferMode requires TransferAndroidJar' }
if ($TraceDownloads -and (!$TransferAndroidJar -or $TransferMode -notin 'all','download')) {
    throw 'TraceDownloads requires TransferAndroidJar and TransferMode all or download'
}
$BeforeRoot = (Resolve-Path -LiteralPath $BeforeRoot).Path
$BuildRoot = (Resolve-Path -LiteralPath $BuildRoot).Path
$ReleaseRoot = (Resolve-Path -LiteralPath $ReleaseRoot).Path
if ($BeforeRoot -eq $BuildRoot) { throw 'Use separate build roots' }
$node = Join-Path $ReleaseRoot 'runtime\node.exe'
$java = (Resolve-Path -LiteralPath (Join-Path $JavaPath 'bin')).Path
$json = @(Get-ChildItem (Join-Path $GradleUserHome 'caches\modules-2\files-2.1\com.vaadin.external.google\android-json') -Recurse -Filter '*.jar' |
    Where-Object { $_.Name -notmatch '-(sources|javadoc)\.jar$' })
if ($json.Count -ne 1) { throw 'Expected one cached android-json JAR' }
$source = if ($LiveSource) { (Resolve-Path -LiteralPath $LiveSource).Path } else { Join-Path $BeforeRoot 'before' }
$jar = if ($TransferAndroidJar) { $TransferAndroidJar } else { Join-Path $SdkPath 'platforms\android-36\android.jar' }
$androidJar = (Resolve-Path -LiteralPath $jar).Path
$mode = if ($TransferAndroidJar) { $TransferMode.ToLowerInvariant() } elseif ($LiveSource) { 'live' } elseif ($Micro) { 'micro' } elseif ($Tail) { 'tail' } else { 'sync' }
# Keep all paths explicit. The recorder creates a fresh harness directory and never writes into either build.
$arguments = @($mode, $PrefixMin, $BeforeRoot, $BuildRoot, $ReleaseRoot, $source, $java,
    $json[0].FullName, $androidJar, $PSVersionTable.PSVersion.ToString())
if ($TraceDownloads) { $arguments += 'progress-v1' }
$savedPath = $env:PATH
try {
    $env:PATH = "$java;$savedPath"
    $output = & $node (Join-Path $PSScriptRoot 'benchmark-compare.mjs') @arguments
    if ($LASTEXITCODE) { throw "Benchmark comparison failed: $mode" }
    $result = $output | ConvertFrom-Json
    Write-Host "$($result.report): $($result.status); alerts=$($result.alerts), losses=$($result.losses)"
    $result.table
} finally { $env:PATH = $savedPath }
