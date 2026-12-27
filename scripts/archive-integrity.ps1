# Check the directory before opening any entries. No archive path is used as a filesystem destination.
function Assert-ArchiveEntry($Entry, [Collections.Generic.HashSet[string]]$Seen) {
    $name = $Entry.FullName
    if (-not $name -or $name -match '[\\:*?"<>|\x00-\x1f\x7f]|^/|//|/$|(?:^|/)\.{1,2}(?:/|$)|[. ](?:/|$)' -or
        $name -match '(?:^|/)(?:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\.|/|$)') {
        throw 'Unsafe archive path.'
    }
    if (-not $Seen.Add($name)) { throw 'Duplicate archive path.' }
    $type = ($Entry.ExternalAttributes -shr 16) -band 0xf000
    if (($Entry.ExternalAttributes -band 0x410) -or $type -notin 0,0x8000) { throw 'Archive contains a link or non-file entry.' }
}

function Get-ArchiveEntryHash($Entry, [long]$Limit) {
    if ($Entry.Length -le 0 -or $Entry.Length -gt $Limit) { throw 'Invalid binary entry size.' }
    $stream = $Entry.Open()
    $hash = [Security.Cryptography.IncrementalHash]::CreateHash([Security.Cryptography.HashAlgorithmName]::SHA256)
    try {
        $buffer = [byte[]]::new(65536)
        $total = 0L
        while (($size = $stream.Read($buffer, 0, $buffer.Length)) -gt 0) {
            $total += $size
            if ($total -gt $Entry.Length) { throw 'Oversized binary entry.' }
            $hash.AppendData($buffer, 0, $size)
        }
        if ($total -ne $Entry.Length) { throw 'Truncated binary entry.' }
        return [BitConverter]::ToString($hash.GetHashAndReset()).Replace('-', '').ToLowerInvariant()
    } finally { $hash.Dispose(); $stream.Dispose() }
}

function Read-ArchiveTextBytes($Entry) {
    if ($Entry.Length -le 0 -or $Entry.Length -gt 4MB) { throw 'Invalid text entry size.' }
    $bytes = [byte[]]::new($Entry.Length)
    $stream = $Entry.Open()
    try {
        $offset = 0
        while ($offset -lt $bytes.Length) {
            $n = $stream.Read($bytes, $offset, $bytes.Length - $offset)
            if (-not $n) { throw 'Truncated text entry.' }
            $offset += $n
        }
        if ($stream.ReadByte() -ne -1) { throw 'Oversized text entry.' }
        return ,$bytes
    } finally { $stream.Dispose() }
}
