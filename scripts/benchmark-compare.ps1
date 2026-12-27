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
    [ValidateSet('all','cut','recovery','concurrent')][string]$TransferMode = 'all',
    [ValidateSet(4096,8192)][int]$PrefixMin = 4096
)
$ErrorActionPreference = 'Stop'
if (($Micro -and $Tail) -or ($TransferAndroidJar -and ($Micro -or $Tail))) { throw 'Choose one benchmark mode' }
if ($LiveSource -and ($Micro -or $Tail -or ($TransferAndroidJar -and $TransferMode -ne 'concurrent'))) { throw 'LiveSource requires the live or concurrent benchmark' }
if ($TransferMode -eq 'concurrent' -and !$LiveSource) { throw 'Concurrent benchmarks require a pre-optimization source snapshot' }
if (!$TransferAndroidJar -and $TransferMode -ne 'all') { throw 'TransferMode requires TransferAndroidJar' }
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
if ($LiveSource) { $roots.B = (Resolve-Path -LiteralPath $LiveSource).Path }
$androidJar = if ($TransferAndroidJar) { (Resolve-Path -LiteralPath $TransferAndroidJar).Path } else { Join-Path $SdkPath 'platforms\android-36\android.jar' }
$cp = @{}
foreach ($group in 'R','B','A') {
    $app = if ($group -eq 'A') { $BuildRoot } else { $BeforeRoot }
    $cp[$group] = $bench, (Join-Path $app $classes), $json[0].FullName, $androidJar -join ';'
}
$entry = if ($TransferAndroidJar) { 'TransferBenchmark' } else { 'SyncBenchmark' }
& (Join-Path $java 'javac.exe') -encoding UTF-8 -cp $cp.A -d $bench (Join-Path $root "tests\android\$entry.java")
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
    if ($TransferAndroidJar) {
        $groups = 'R','A','A','R','R','A'
        $delays = 0,80
        $size = 32
        $fields = 'confirmed','requests','uploadMs','warmUploadMs','lostReceiptMs','interruptedMs','downloadMs','warmDownloadMs'
        if ($TransferMode -eq 'concurrent') {
            $groups = 'B','A','A','B','B','A'
            $delays = @(0)
            $fields = 'overlap','startMs','interruptMs','approveMs','uploadMs'
        } elseif ($TransferMode -ne 'all') {
            $delays = @(0)
            $size = 1
            $fields = 'deltas','reconnectMs','initial','reconnect'
            if ($TransferMode -eq 'recovery') {
                # LAN racing is only available in the current Android build.
                $groups = 'A','A','A'
                $fields = 'threadsMs','sessionMs','fullMs','deltaMs','discoveryMs','threads','session','full','delta'
            }
        }
        $samples = foreach ($delay in $delays) {
            foreach ($group in $groups) {
                $line = & $node (Join-Path $PSScriptRoot 'benchmark-transfer.mjs') $cp[$group] $roots[$group] $delay $size $TransferMode
                if ($LASTEXITCODE) { throw "Failed transfer run: $group $delay" }
                Write-Host "$group $line"
                $sample = $line | ConvertFrom-Json
                if ($sample.sizes) {
                    foreach ($sizeField in $sample.sizes.psobject.Properties) {
                        $sample | Add-Member -NotePropertyName $sizeField.Name -NotePropertyValue $sizeField.Value
                    }
                }
                $sample | Add-Member -NotePropertyName group -NotePropertyValue $group -PassThru
            }
        }
        foreach ($set in ($samples | Group-Object ackMs,group)) {
            if ($set.Count -ne 3) { throw "Missing samples: $($set.Name)" }
            $row = [ordered]@{ ackMs=$set.Group[0].ackMs; group=$set.Group[0].group }
            foreach ($field in $fields) {
                if ($set.Group.$field.Count -ne 3) { throw "Incomplete transfer metric: $field" }
                $row[$field] = ($set.Group.$field | Sort-Object)[1]
            }
            [pscustomobject]$row
        }
        return
    }
    $options = @($PrefixMin)
    $groups = 'R','B','A','B','A','R','A','R','B'
    $scenarios = 'single','history','rich','plans','long','mixed','multi'
    $fields = 'total','p95','server','decode','merge','rows','bytes'
    if ($LiveSource) {
        $groups = 'B','A','A','B','B','A'
        $scenarios = 'short','long'
        $fields = 'first','p50','p95','frames','wire','cpuMs','javaMs','allocated'
    } elseif ($Tail) {
        $options += '--tail'
        $scenarios = 'early','warm'
        $fields = 'total','p95','server','decode','merge','rows','residual'
    }
    $samples = foreach ($group in $groups) {
        if ($LiveSource) {
            $lines = & $node (Join-Path $PSScriptRoot 'benchmark-live.mjs') $roots[$group] $cp[$group]
        } else {
            $lines = & $node (Join-Path $PSScriptRoot 'benchmark-pipeline.mjs') $cp[$group] $roots[$group] @options
        }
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
