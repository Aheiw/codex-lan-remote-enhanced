param(
    [Parameter(Mandatory)][string]$BeforeRoot,
    [Parameter(Mandatory)][string]$BuildRoot,
    [Parameter(Mandatory)][string]$ReleaseRoot,
    [string]$JavaPath = $env:JAVA_HOME,
    [string]$SdkPath = $env:ANDROID_HOME,
    [string]$GradleUserHome = $env:GRADLE_USER_HOME,
    [switch]$Micro,
    [switch]$Tail,
    [ValidateSet(4096,8192)][int]$PrefixMin = 4096
)
$ErrorActionPreference = 'Stop'
if ($Micro -and $Tail) { throw 'Choose one benchmark mode' }
$root = Split-Path -Parent $PSScriptRoot
$node = Join-Path $ReleaseRoot 'runtime\node.exe'
$java = Join-Path $JavaPath 'bin'
$classes = 'app\intermediates\javac\debug\compileDebugJavaWithJavac\classes'
$json = @(Get-ChildItem (Join-Path $GradleUserHome 'caches\modules-2\files-2.1\com.vaadin.external.google\android-json') -Recurse -Filter '*.jar' |
    Where-Object { $_.Name -notmatch '-(sources|javadoc)\.jar$' })
if ($json.Count -ne 1) { throw 'Expected one cached android-json JAR' }
$bench = Join-Path (Resolve-Path $BuildRoot).Path 'bench'
if ($bench -eq (Join-Path (Resolve-Path $BeforeRoot).Path 'bench')) { throw 'Use separate build roots' }
$roots = @{ R=$ReleaseRoot; B=(Join-Path $BeforeRoot 'before'); A=$root }
$cp = @{}
foreach ($group in 'R','B','A') {
    $app = if ($group -eq 'A') { $BuildRoot } else { $BeforeRoot }
    $cp[$group] = $bench, (Join-Path $app $classes), $json[0].FullName, (Join-Path $SdkPath 'platforms\android-36\android.jar') -join ';'
}
& (Join-Path $java 'javac.exe') -encoding UTF-8 -cp $cp.A -d $bench (Join-Path $root 'tests\android\SyncBenchmark.java')
if ($LASTEXITCODE) { throw 'Benchmark compilation failed' }
if ($Micro) {
    foreach ($group in 'B','A') {
        foreach ($mode in '--costs','--rows') {
            & (Join-Path $java 'java.exe') -Xmx256m -cp $cp[$group] dev.codexlan.remote.SyncBenchmark $mode |
                ForEach-Object { "$group $_" }
            if ($LASTEXITCODE) { throw "Failed $group $mode" }
        }
    }
    return
}
$savedPath = $env:PATH
try {
    $env:PATH = "$java;$savedPath"
    $options = @($PrefixMin)
    $scenarios = 'single','history','rich','plans','long','mixed','multi'
    $fields = 'total','p95','server','decode','merge','rows','bytes'
    if ($Tail) {
        $options += '--tail'
        $scenarios = 'early','warm'
        $fields = 'total','p95','server','decode','merge','rows','residual'
    }
    $samples = foreach ($group in 'R','B','A','B','A','R','A','R','B') {
        $lines = & $node (Join-Path $PSScriptRoot 'benchmark-pipeline.mjs') $cp[$group] $roots[$group] @options
        if ($LASTEXITCODE) { throw "Failed pipeline run: $group" }
        $run = $lines | ConvertFrom-Json
        if (($run.name -join ',') -ne ($scenarios -join ',')) { throw "Incomplete pipeline run: $group" }
        foreach ($sample in $run) {
            Write-Host "$group $($sample | ConvertTo-Json -Compress)"
            $sample | Add-Member -NotePropertyName group -NotePropertyValue $group -PassThru
        }
    }
    foreach ($set in ($samples | Group-Object name,group)) {
        if ($set.Count -ne 3) { throw "Missing samples: $($set.Name)" }
        $row = [ordered]@{ scenario=$set.Group[0].name; group=$set.Group[0].group }
        foreach ($field in $fields) {
            $row[$field] = ($set.Group.$field | Sort-Object)[1]
        }
        [pscustomobject]$row
    }
} finally { $env:PATH = $savedPath }
