# Source is UTF-8, shipped launchers are also checked with the Windows host after packaging.
param([ValidateSet('5','7')][int]$ExpectedMajor)
$ErrorActionPreference = 'Stop'
if ($ExpectedMajor -and ($PSVersionTable.PSVersion.Major -ne $ExpectedMajor -or
    ($ExpectedMajor -eq 5 -and $PSVersionTable.PSVersion.Minor -ne 1))) {
    throw "Unexpected PowerShell host: $($PSVersionTable.PSVersion)"
}
$root = Split-Path -Parent $PSScriptRoot
$files = Get-ChildItem -LiteralPath $PSScriptRoot,(Join-Path $root 'desktop'),(Join-Path $root 'tests') -File -Recurse -Filter '*.ps1'
foreach ($file in $files) {
    $errors = $null
    $tokens = $null
    [Management.Automation.Language.Parser]::ParseInput(
        [IO.File]::ReadAllText($file.FullName), $file.FullName, [ref]$tokens, [ref]$errors
    ) | Out-Null
    if ($errors.Count) { throw "$($file.Name): $($errors -join '; ')" }
}
Write-Output "PowerShell $($PSVersionTable.PSVersion): parsed $($files.Count) source scripts."
