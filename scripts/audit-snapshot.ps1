#Requires -Version 7.1
# Read-only review of the pre-maintenance render.76 -> render.77 recovery boundary.
param([Parameter(Mandatory)][string]$SnapshotDir)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$name = 'render-46-upload-fix'
$manifest = Get-Content -LiteralPath (Join-Path $SnapshotDir "$name.json") -Raw | ConvertFrom-Json
$archive = (Resolve-Path -LiteralPath (Join-Path $SnapshotDir "$name.zip")).ProviderPath
$expectedPair = '5e4f643064a4124394c0dbabd67ec73fbd7f2970 2366a321794ecaa119e645125a7d242331518760'

# File counts alone do not identify a reviewed recovery batch.
$desktop = @(
    'desktop/config.mjs','desktop/live-sync.mjs','desktop/runtime.mjs',
    'desktop/web/app.js','desktop/web/index.html','docs/CONFIGURATION.md',
    'plugins/codex-lan-desktop/.codex-plugin/plugin.json','server/gateway.mjs',
    'tests/desktop-web-status.test.mjs','tests/gateway.test.mjs',
    'desktop/listeners.mjs','desktop/wired-lan.mjs','desktop/wired-lan.ps1','tests/wired-lan.test.mjs'
)
$android = @(
    'android/app/src/main/java/dev/codexlan/remote/LanDiscovery.java',
    'android/app/src/main/java/dev/codexlan/remote/LanRecovery.java',
    'android/app/src/test/java/dev/codexlan/remote/LanRecoveryTest.java'
)
$reviewed = $desktop + $android

function Get-SourceTree([string]$Commit) {
    $map = [Collections.Generic.Dictionary[string,string]]::new([StringComparer]::Ordinal)
    $rows = & git --no-optional-locks --no-lazy-fetch --no-replace-objects -C $root -c core.quotePath=false ls-tree -r $Commit
    if ($LASTEXITCODE -or -not $rows) { throw 'Missing local Git tree. No fetch performed.' }
    foreach ($row in $rows) {
        if ($row -cnotmatch '^100644 blob ([a-f0-9]{40})\t([^\t"]+)$') { throw 'Unexpected Git mode or path.' }
        $map.Add($Matches[2], $Matches[1])
    }
    return $map
}

$pair = & git --no-optional-locks --no-lazy-fetch --no-replace-objects -C $root rev-list --parents -1 refs/tags/v0.5.0-render.77
if ($LASTEXITCODE -or $pair -cne $expectedPair -or $manifest.worktree -cne $name -or
    $pair -cne "$($manifest.baseline77) $($manifest.head)") {
    throw 'Snapshot must match the local render.77 tag and its single parent.'
}
$restored = Get-SourceTree $manifest.head
$baseline = Get-SourceTree $manifest.baseline77
$tagChanges = @($baseline.Keys | Where-Object { $restored[$_] -cne $baseline[$_] })
$after = [Collections.Generic.List[string]]::new()
$seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
if ((Get-FileHash -LiteralPath $archive).Hash -ne $manifest.zipSha256) { throw 'Snapshot ZIP digest mismatch.' }
$zip = [IO.Compression.ZipFile]::OpenRead($archive)
try {
    if ($zip.Entries.Count -ne $manifest.files.Count -or $zip.Entries.Count -ne 81) { throw 'Incomplete recovery set.' }
    foreach ($file in $manifest.files) {
        $path = $file.path
        if ($path -isnot [string] -or ($path -cnotin $tagChanges -and $path -cnotin $reviewed) -or
            -not $seen.Add($path)) { throw 'Unexpected or duplicate source path.' }
        $entry = $zip.GetEntry($path)
        if (-not $entry -or $entry.Length -gt 4MB) { throw "Missing or oversized snapshot entry: $path" }
        $stream = $entry.Open()
        $buffer = [IO.MemoryStream]::new()
        try { $stream.CopyTo($buffer); $bytes = $buffer.ToArray() }
        finally { $stream.Dispose(); $buffer.Dispose() }
        if ([Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes)) -ne $file.sha256) {
            throw "Snapshot content mismatch: $path"
        }
        # The captured text blobs use Git's CRLF-to-LF conversion. Latin1 preserves every other byte.
        $lf = [Text.Encoding]::Latin1.GetString($bytes).Replace("`r`n","`n")
        $blob = [Text.Encoding]::Latin1.GetBytes("blob $($lf.Length)`0$lf")
        $id = [Convert]::ToHexString([Security.Cryptography.SHA1]::HashData($blob)).ToLowerInvariant()
        $status = if ($restored.ContainsKey($path)) { 'M' } else { '??' }
        $delta = if (-not $baseline.ContainsKey($path)) { 'new' } elseif ($baseline[$path] -ceq $id) { 'same' } else { 'changed' }
        if ($id -cne $file.gitBlob -or $status -cne $file.status -or $delta -cne $file.vs77) {
            throw "Snapshot metadata mismatch: $path"
        }
        $restored[$path] = $id
        $current = $root
        foreach ($part in $path.Split('/')) {
            $current = Join-Path $current $part
            $item = Get-Item -LiteralPath $current -Force -ErrorAction SilentlyContinue
            if (-not $item -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
                throw "Missing or linked working source: $path"
            }
        }
        if ((Get-FileHash -LiteralPath $current).Hash -ne $file.sha256) { $after.Add($path) }
    }
} finally { $zip.Dispose() }

# Check the whole tree before reporting in desktop-first recovery order.
foreach ($path in @($baseline.Keys) + @($restored.Keys) | Sort-Object -CaseSensitive -Unique) {
    if (($restored[$path] -cne $baseline[$path]) -ne ($path -cin $reviewed)) {
        throw "Unexpected recovery batch difference: $path"
    }
}
$changes = foreach ($path in $reviewed) {
    if (-not $seen.Contains($path)) { throw "Missing reviewed change: $path" }
    [pscustomobject]@{
        batch = if ($path -cin $android) { 'Android' } else { 'Desktop' }
        change = if ($baseline.ContainsKey($path)) { 'changed' } else { 'new' }
        path = $path
        tagBlob = $baseline[$path]
        snapshotBlob = $restored[$path]
        changedIn77 = $path -cin $tagChanges
        editedSince = $after.Contains($path)
    }
}
[pscustomobject]@{
    head = $manifest.head
    baseline = $manifest.baseline77
    verified = $seen.Count
    sameAsTag = $seen.Count - $changes.Count
    changes = $changes
    editedSince = $after.ToArray()
}
