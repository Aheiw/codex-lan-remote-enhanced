$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$profilePath=Join-Path $HOME '.codex\machine-profile\custom-tools.json'
if(Test-Path -LiteralPath $profilePath){
    $tools=(Get-Content -LiteralPath $profilePath -Raw | ConvertFrom-Json).tools
    $sdk=($tools | Where-Object name -eq 'Android SDK (custom)' | Select-Object -First 1).path
    if($sdk){
        $setup=Join-Path (Split-Path (Split-Path $sdk -Parent) -Parent) 'Enter-Dev.ps1'
        if(Test-Path -LiteralPath $setup){. $setup}
    }
}
foreach($file in @("$env:JAVA_HOME\bin\javac.exe","$env:ANDROID_HOME\platforms\android-36\android.jar","$env:ANDROID_HOME\build-tools\36.0.0\aapt2.exe")){
    if(!(Test-Path -LiteralPath $file -PathType Leaf)){throw "Missing prerequisite $file"}
}
$gradle=Get-Item "$env:GRADLE_USER_HOME\wrapper\dists\gradle-9.5.0-*\*\gradle-9.5.0\bin\gradle.bat" -ErrorAction SilentlyContinue | Select-Object -First 1
if(!$gradle){throw 'Gradle 9.5.0 distribution unavailable'}
$nodeVersion=& node.exe -p "process.versions.node.split('.')[0]"
if($LASTEXITCODE -or [int]$nodeVersion -lt 24){throw 'Node 24+ required'}
$id=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($root))).Substring(0,16)
$cache=Split-Path $env:GRADLE_USER_HOME -Parent
$build=Join-Path $cache "Build\Worktrees\$id"
[void][IO.Directory]::CreateDirectory($build)
$dir=Join-Path $root '.local'
[void][IO.Directory]::CreateDirectory($dir)
$props=Join-Path $root 'android\local.properties'
if(!(Test-Path -LiteralPath $props)){
    [IO.File]::WriteAllText($props,('sdk.dir='+$env:ANDROID_HOME.Replace('\','/')+"`n"))
}
Push-Location -LiteralPath $root
try {
    if(!(Test-Path -LiteralPath 'node_modules')){
        & npm.cmd ci --ignore-scripts --prefer-offline --no-audit --no-fund
        if($LASTEXITCODE){throw 'Unable to prepare locked Node dependencies'}
    }
    & node.exe -e "require.resolve('qrcode-generator')"
    if($LASTEXITCODE){throw 'Check the existing node_modules directory'}
    $common=& git rev-parse --path-format=absolute --git-common-dir
    if($LASTEXITCODE){throw 'No Git worktree'}
    $source=Join-Path (Split-Path $common -Parent) '.local\native\easytier\arm64-v8a'
    $target=Join-Path $dir 'native\easytier\arm64-v8a'
    if(!(Test-Path -LiteralPath $target) -and (Test-Path -LiteralPath $source)){
        [void][IO.Directory]::CreateDirectory($target)
        Get-ChildItem -LiteralPath $source -File -Filter '*.so' | Copy-Item -Destination $target
    }
    & (Join-Path $PSScriptRoot 'prepare-easytier.ps1')
    @{GradlePath=$gradle.FullName;GradleUserHome=$env:GRADLE_USER_HOME;BuildRoot=$build;JavaPath=$env:JAVA_HOME;SdkPath=$env:ANDROID_HOME} |
        ConvertTo-Json | Set-Content -LiteralPath (Join-Path $dir 'build.local.json') -Encoding utf8
    Write-Output "Ready $build"
} finally {Pop-Location}
