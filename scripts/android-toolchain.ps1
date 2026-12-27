# Resolve existing installations only. In particular, never start a Gradle wrapper to find its version.
param(
    [string]$JavaPath, [string]$SdkPath, [string]$GradlePath, [string]$GradleUserHome,
    [switch]$ReleaseCheck, [switch]$Offline, [string]$MavenRepository
)
$ErrorActionPreference = 'Stop'
function Require-File([string]$Base, [string]$File, [string]$Tool) {
    if (-not $Base -or -not (Test-Path -LiteralPath (Join-Path $Base $File) -PathType Leaf)) {
        throw "Missing $Tool prerequisite: $File. Supply an existing local installation."
    }
}
foreach ($file in 'release','bin/java.exe','bin/javac.exe','bin/keytool.exe') { Require-File $JavaPath $file 'JDK 17' }
if (-not (Select-String -LiteralPath (Join-Path $JavaPath 'release') -Pattern '^JAVA_VERSION="17(?:\.|")' -Quiet)) {
    throw 'Expected JDK 17 at -JavaPath.'
}
foreach ($file in 'platforms/android-36/android.jar','build-tools/36.0.0/aapt2.exe','build-tools/36.0.0/apksigner.bat') {
    Require-File $SdkPath $file 'Android SDK 36'
}
$tools = @{
    JavaPath = (Resolve-Path -LiteralPath $JavaPath).ProviderPath
    SdkPath = (Resolve-Path -LiteralPath $SdkPath).ProviderPath
}
if (-not $ReleaseCheck) {
    if (-not $GradleUserHome) { $GradleUserHome = Join-Path (Split-Path -Parent $PSScriptRoot) '.local/gradle-home' }
    $tools.GradleUserHome = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($GradleUserHome)
    if (-not $GradlePath) {
        $homePattern = [Management.Automation.WildcardPattern]::Escape($tools.GradleUserHome)
        $cached = @(Get-Item "$homePattern/wrapper/dists/gradle-9.5.0-*/*/gradle-9.5.0/bin/gradle.bat" -ErrorAction SilentlyContinue)
        if ($cached.Count -gt 1) { throw 'Multiple cached Gradle distributions. Specify -GradlePath.' }
        if ($cached.Count -eq 1) { $GradlePath = $cached[0].FullName }
        else { $GradlePath = (Get-Command gradle.bat -CommandType Application -ErrorAction SilentlyContinue).Source }
    }
    if (-not $GradlePath -or (Split-Path -Leaf $GradlePath) -ine 'gradle.bat' -or
        -not (Test-Path -LiteralPath $GradlePath -PathType Leaf)) {
        throw 'Supply an existing Gradle 9.5.0 bin/gradle.bat with -GradlePath. Wrappers are not supported.'
    }
    $tools.GradlePath = (Resolve-Path -LiteralPath $GradlePath).ProviderPath
    Require-File (Split-Path -Parent (Split-Path -Parent $tools.GradlePath)) 'lib/gradle-launcher-9.5.0.jar' 'Gradle 9.5.0'
    if ($MavenRepository) {
        if (-not (Test-Path -LiteralPath $MavenRepository -PathType Container)) { throw 'Missing local -MavenRepository.' }
    } elseif ($Offline -and -not (Test-Path -LiteralPath (Join-Path $tools.GradleUserHome 'caches/modules-2') -PathType Container)) {
        throw 'Offline: missing Gradle dependency cache (caches/modules-2). Supply a populated -GradleUserHome.'
    }
}
return $tools
