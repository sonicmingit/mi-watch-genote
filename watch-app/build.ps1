#Requires -Version 7.2
param(
    [string]$AndroidJar = $env:WATCH_PLATFORM_JAR,
    [string]$BuildTools = $env:WATCH_BUILD_TOOLS,
    [string]$Jdk = ($env:WATCH_JDK ?? $env:JAVA_HOME),
    [switch]$Unsigned
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$sourceRoot = Join-Path $PSScriptRoot 'src'
$workRoot = Join-Path ([IO.Path]::GetTempPath()) 'watchnote-build'
$distribution = Join-Path $projectRoot 'dist'
$privateRoot = Join-Path $projectRoot '.private'

if (-not $AndroidJar -or -not $BuildTools) {
    $sdkRoots = @($env:WATCH_ANDROID_SDK, $env:ANDROID_SDK_ROOT, $env:ANDROID_HOME, (Join-Path $env:LOCALAPPDATA 'Android/Sdk'))
    foreach ($sdkRoot in $sdkRoots) {
        if (-not $sdkRoot -or -not (Test-Path -LiteralPath $sdkRoot -PathType Container)) { continue }
        if (-not $AndroidJar) {
            $platform = Get-ChildItem -LiteralPath (Join-Path $sdkRoot 'platforms') -Directory -ErrorAction SilentlyContinue |
                Where-Object { $_.Name -match '^android-(\d+)$' -and [int]$Matches[1] -ge 34 -and
                    (Test-Path -LiteralPath (Join-Path $_.FullName 'android.jar')) } |
                Sort-Object { [int]($_.Name -replace '^android-', '') } -Descending | Select-Object -First 1
            if ($platform) { $AndroidJar = Join-Path $platform.FullName 'android.jar' }
        }
        if (-not $BuildTools) {
            $tools = Get-ChildItem -LiteralPath (Join-Path $sdkRoot 'build-tools') -Directory -ErrorAction SilentlyContinue |
                Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' -and
                    (Test-Path -LiteralPath (Join-Path $_.FullName 'lib/d8.jar')) } |
                Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
            if ($tools) { $BuildTools = $tools.FullName }
        }
    }
}
if (-not $AndroidJar -or -not (Test-Path -LiteralPath $AndroidJar -PathType Leaf) -or -not $BuildTools) {
    throw 'Set ANDROID_HOME, or pass -AndroidJar and -BuildTools pointing to an installed Android SDK.'
}
$AndroidJar = (Resolve-Path -LiteralPath $AndroidJar).Path
$BuildTools = (Resolve-Path -LiteralPath $BuildTools).Path

function Find-JdkTool([string]$Name) {
    if ($Jdk) {
        return (Resolve-Path -LiteralPath (Join-Path $Jdk "bin/$Name.exe")).Path
    }
    return (Get-Command "$Name.exe" -CommandType Application).Source
}

function Invoke-BuildTool([string]$Tool, [string[]]$Arguments) {
    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Build tool failed: $Tool ($LASTEXITCODE)" }
}

$java = Find-JdkTool 'java'
$javac = Find-JdkTool 'javac'
$jar = Find-JdkTool 'jar'

$aapt2 = Join-Path $BuildTools 'aapt2.exe'
$zipalign = Join-Path $BuildTools 'zipalign.exe'
$d8 = Join-Path $BuildTools 'lib/d8.jar'
$signer = Join-Path $BuildTools 'lib/apksigner.jar'
$required = @($aapt2, $zipalign, $d8)
if (!$Unsigned) {
    $required += $signer
    . (Join-Path $PSScriptRoot 'signing.ps1')
    # 指纹来自已发布的 0.2.7 APK。旧工程若保留私有副本，先确认与备份一致。
    $existing = Join-Path $privateRoot 'watchnote-debug.jks'
    if (!(Test-Path -LiteralPath $existing -PathType Leaf)) { $existing = $null }
    $signing = Resolve-WatchSigning -ApplicationId 'cn.sonic.watchnote' -Keytool (Find-JdkTool 'keytool') `
        -StoreEnv 'WATCH_STORE_PASSWORD' -KeyEnv 'WATCH_KEY_PASSWORD' -RequestedKey $existing `
        -PinnedCertificate '52e9f507ab6e8eb3295353d50af48437a94ce502c4ceca310b24fa08b6f2ecfa'
}
foreach ($file in $required) {
    if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing Android build tool: $file" }
}

$run = Join-Path $workRoot ([Guid]::NewGuid().ToString('N'))
$classes = Join-Path $run 'classes'
$generated = Join-Path $run 'generated'
$dexDirectory = Join-Path $run 'dex'
New-Item -ItemType Directory -Force -Path $classes, $generated, $dexDirectory, $distribution | Out-Null
$resources = Join-Path $run 'resources.zip'
$resourceApk = Join-Path $run 'resources.apk'
$alignedApk = Join-Path $run 'aligned.apk'
$signedApk = Join-Path $run 'watchnote-config.apk'
$classJar = Join-Path $run 'classes.jar'
$manifest = Join-Path $run 'AndroidManifest.xml'
$stagedResources = Join-Path $run 'res'
$stagedSources = Join-Path $run 'src'

try {
    # Some Windows Android SDK executables cannot open paths containing Chinese characters.
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'AndroidManifest.xml') -Destination $manifest
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'res') -Destination $stagedResources -Recurse
    Copy-Item -LiteralPath $sourceRoot -Destination $stagedSources -Recurse
    $workspaceRoot = Split-Path -Parent (Split-Path -Parent $projectRoot)
    $sharedSdkSrc = Join-Path $workspaceRoot '02-tools\watch-config-hub\sdk\android-java\src'
    if (Test-Path -LiteralPath $sharedSdkSrc -PathType Container) {
        Copy-Item -Path (Join-Path $sharedSdkSrc '*') -Destination $stagedSources -Recurse -Force
    }
    Invoke-BuildTool $aapt2 @('compile', '--dir', $stagedResources, '-o', $resources)
    Invoke-BuildTool $aapt2 @('link', '-I', $AndroidJar, '--manifest', $manifest, '--java', $generated, '-o', $resourceApk, $resources)
    $sources = @(Get-ChildItem -LiteralPath $stagedSources, $generated -Recurse -Filter '*.java' -File | ForEach-Object FullName)
    Invoke-BuildTool $javac (@('--release', '8', '-encoding', 'UTF-8', '-classpath', $AndroidJar, '-d', $classes) + $sources)
    Invoke-BuildTool $jar @('cf', $classJar, '-C', $classes, '.')
    Invoke-BuildTool $java @('-cp', $d8, 'com.android.tools.r8.D8', '--lib', $AndroidJar, '--min-api', '29', '--output', $dexDirectory, $classJar)
    Invoke-BuildTool $jar @('uf', $resourceApk, '-C', $dexDirectory, 'classes.dex')
    Invoke-BuildTool $zipalign @('-f', '4', $resourceApk, $alignedApk)

    $version = ([xml](Get-Content -LiteralPath $manifest -Raw)).manifest.GetAttribute('versionName', 'http://schemas.android.com/apk/res/android')
    if ($Unsigned) {
        Invoke-BuildTool $zipalign @('-c', '4', $alignedApk)
        $unsignedApk = Join-Path $distribution "watchnote-$version-unsigned.apk"
        Copy-Item -LiteralPath $alignedApk -Destination $unsignedApk -Force
        Write-Output "Unsigned APK: $unsignedApk"
        return
    }
    Invoke-BuildTool $java @('-jar', $signer, 'sign', '--ks', $signing.Key, '--ks-pass', 'env:WATCH_STORE_PASSWORD',
        '--ks-key-alias', $signing.Alias, '--key-pass', 'env:WATCH_KEY_PASSWORD', '--v4-signing-enabled', 'false',
        '--out', $signedApk, $alignedApk)
    Confirm-WatchSignature $java $signer $signedApk $signing.Certificate
    Invoke-BuildTool $zipalign @('-c', '4', $signedApk)
    $apk = Join-Path $distribution "watchnote-$version.apk"
    Copy-Item -LiteralPath $signedApk -Destination $apk -Force
    Write-Output "Verified APK: $apk"
} finally {
    $absolute = (Resolve-Path -LiteralPath $run).Path
    $expected = (Resolve-Path -LiteralPath $workRoot).Path.TrimEnd('\') + '\'
    if ($absolute.StartsWith($expected, [StringComparison]::OrdinalIgnoreCase)) {
        Remove-Item -LiteralPath $absolute -Recurse -Force
    }
}
