#Requires -Version 7.0
param([Parameter(Mandatory)][string]$Json)
$ErrorActionPreference = 'Stop'
# ConvertFrom-Json silently keeps the last occurrence of duplicate JSON keys.
$names = @('node.exe','easytier-core.exe','easytier-cli.exe','wintun.dll')
$result = @{}
try {
    $document = [Text.Json.JsonDocument]::Parse($Json, [Text.Json.JsonDocumentOptions]::new())
    try {
        foreach ($item in $document.RootElement.EnumerateObject()) {
            if ($item.Name -cnotin $names -or $result.ContainsKey($item.Name) -or
                $item.Value.ValueKind -ne 'String' -or $item.Value.GetString() -cnotmatch '\A[0-9a-f]{64}\z') {
                throw 'Invalid hash record.'
            }
            $result[$item.Name] = $item.Value.GetString()
        }
    } finally { $document.Dispose() }
    if ($result.Count -ne $names.Count) { throw 'Incomplete hash list.' }
} catch { throw 'Invalid dependency hash list: expected exactly four unique runtime SHA-256 records.' }
return $result
