#Requires -Version 7.1
# Local-only: the private snapshot and the render.77 Git objects are not CI inputs.
param([Parameter(Mandatory)][string]$SnapshotDir)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$audit = Join-Path $root 'scripts/audit-snapshot.ps1'
$report = & $audit -SnapshotDir $SnapshotDir
if ($report.verified -ne 81 -or $report.sameAsTag -ne 64 -or $report.changes.Count -ne 17 -or
    @($report.changes[0..13] | Where-Object batch -eq 'Desktop').Count -ne 14 -or
    @($report.changes[14..16] | Where-Object batch -eq 'Android').Count -ne 3 -or
    @($report.changes | Where-Object change -eq 'new').Count -ne 4 -or
    @($report.changes | Where-Object changedIn77).Count -ne 6) { throw 'Unexpected recovery plan.' }

$base = 'render-46-upload-fix'
$json = Get-Content -LiteralPath (Join-Path $SnapshotDir "$base.json") -Raw
$overlap = @(
    'plugins/codex-lan-desktop/.codex-plugin/plugin.json','server/gateway.mjs','tests/gateway.test.mjs',
    'android/app/src/main/java/dev/codexlan/remote/LanDiscovery.java',
    'android/app/src/main/java/dev/codexlan/remote/LanRecovery.java',
    'android/app/src/test/java/dev/codexlan/remote/LanRecoveryTest.java'
)
$files = ($json | ConvertFrom-Json).files
$modified = @($report.changes | Where-Object change -eq 'changed')
$refs = @($modified | ForEach-Object { 'refs/tags/v0.5.0-render.77:' + $_.path })
$tagIds = @(& git --no-optional-locks --no-lazy-fetch --no-replace-objects -C $root rev-parse @refs)
if ($LASTEXITCODE -or $tagIds.Count -ne 13 -or ($tagIds -join ',') -cne ($modified.tagBlob -join ',')) {
    throw 'Unexpected render.77 source objects.'
}
foreach ($row in $report.changes) {
    $source = $files | Where-Object path -ceq $row.path
    if ($row.changedIn77 -ne ($row.path -cin $overlap) -or
        $row.editedSince -ne ($row.path -cin $report.editedSince) -or
        $row.snapshotBlob -cne $source.gitBlob -or $row.change -cne $source.vs77 -or
        $row.snapshotBlob -ceq $row.tagBlob -or
        ($row.change -eq 'new' -and $null -ne $row.tagBlob)) {
        throw "Unexpected recovery evidence: $($row.path)"
    }
}
$tmp = Join-Path $root ('.local/verification/audit-' + [guid]::NewGuid().ToString('N'))
$manifest = Join-Path $tmp "$base.json"
$archive = Join-Path $tmp "$base.zip"
$checks = 1
function Expect-Rejection([string]$Reason, [scriptblock]$Change) {
    $copy = $json | ConvertFrom-Json
    & $Change $copy
    $copy | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $manifest -Encoding utf8NoBOM
    try { $null = & $audit -SnapshotDir $tmp }
    catch {
        if (-not $_.Exception.Message.StartsWith($Reason)) { throw }
        $script:checks++
        return
    }
    throw "Unexpected success: $Reason"
}

$null = New-Item -ItemType Directory -Path $tmp
try {
    [IO.File]::Copy((Resolve-Path -LiteralPath (Join-Path $SnapshotDir "$base.zip")).ProviderPath, $archive, $false)
    Expect-Rejection 'Snapshot must match' { param($m) $m.head = $m.baseline77 }
    Expect-Rejection 'Snapshot ZIP digest mismatch' { param($m) $m.zipSha256 = '0' * 64 }
    Expect-Rejection 'Incomplete recovery set' { param($m) $m.files = $m.files[0..79] }
    Expect-Rejection 'Unexpected or duplicate source path' { param($m) $m.files[1].path = $m.files[0].path }
    Expect-Rejection 'Snapshot content mismatch' { param($m) $m.files[0].sha256 = '0' * 64 }
    Expect-Rejection 'Snapshot metadata mismatch' { param($m) $m.files[0].gitBlob = '0' * 40 }
    Expect-Rejection 'Snapshot metadata mismatch' { param($m) $m.files[0].vs77 = 'new' }

    # Swap a new file for another valid source path without changing its bytes or the counts.
    $original = 'desktop/listeners.mjs'
    $replacement = 'scripts/audit-snapshot.ps1'
    $zip = [IO.Compression.ZipFile]::Open($archive, [IO.Compression.ZipArchiveMode]::Update)
    try {
        $entry = $zip.GetEntry($original)
        $source = $entry.Open()
        $target = $zip.CreateEntry($replacement).Open()
        try { $source.CopyTo($target) }
        finally { $target.Dispose(); $source.Dispose() }
        $entry.Delete()
    } finally { $zip.Dispose() }
    Expect-Rejection 'Unexpected or duplicate source path' {
        param($m)
        ($m.files | Where-Object path -ceq $original).path = $replacement
        $m.zipSha256 = (Get-FileHash -LiteralPath $archive).Hash
    }
    Write-Output "$checks local recovery checks passed."
} finally {
    [IO.File]::Delete($manifest)
    [IO.File]::Delete($archive)
    [IO.Directory]::Delete($tmp, $false)
}
