param([Parameter(Mandatory=$true)][string]$OutputDirectory)
$ErrorActionPreference = 'Stop'
if (Test-Path -LiteralPath $OutputDirectory) { throw 'Use a new task-owned output directory' }
$sourceDirectory = $PSScriptRoot
$output = [IO.Path]::GetFullPath($OutputDirectory)
$sdk = 'D:\AndroidSDK'
$buildTools = Join-Path $sdk 'build-tools\37.0.0'
$androidJar = Join-Path $sdk 'platforms\android-18\android.jar'
$javaDirectory = 'D:\java\jdk-17.0.15'
$env:JAVA_HOME = $javaDirectory
$key = Join-Path $env:USERPROFILE '.android\debug.keystore'
if (-not (Test-Path -LiteralPath $key)) { throw 'Existing local Android debug signing key required' }
New-Item -ItemType Directory -Path $output | Out-Null
$classes = New-Item -ItemType Directory -Path (Join-Path $output 'classes')
$dex = New-Item -ItemType Directory -Path (Join-Path $output 'dex')
$sources = @(Get-ChildItem -LiteralPath (Join-Path $sourceDirectory 'src') -Filter '*.java' -File | ForEach-Object FullName)
& "$javaDirectory\bin\javac.exe" -encoding UTF-8 -source 8 -target 8 -bootclasspath $androidJar -d $classes.FullName $sources
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }
& "$javaDirectory\bin\jar.exe" cf (Join-Path $output 'classes.jar') -C $classes.FullName .
if ($LASTEXITCODE -ne 0) { throw 'jar failed' }
& "$buildTools\d8.bat" --release --min-api 18 --lib $androidJar --output $dex.FullName (Join-Path $output 'classes.jar')
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }
$unsigned = Join-Path $output 'unsigned.apk'
& "$buildTools\aapt.exe" package -f -M (Join-Path $sourceDirectory 'AndroidManifest.xml') -S (Join-Path $sourceDirectory 'res') -I $androidJar -F $unsigned
if ($LASTEXITCODE -ne 0) { throw 'aapt package failed' }
Push-Location $dex.FullName
try {
    & "$buildTools\aapt.exe" add $unsigned classes.dex
    if ($LASTEXITCODE -ne 0) { throw 'aapt add failed' }
} finally { Pop-Location }
$aligned = Join-Path $output 'aligned.apk'
& "$buildTools\zipalign.exe" -f 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }
$apk = Join-Path $output 'H53-Hotspot-Recovery.apk'
& "$buildTools\apksigner.bat" sign --ks $key --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android --v1-signing-enabled true --v2-signing-enabled false --v3-signing-enabled false --v4-signing-enabled false --min-sdk-version 18 --out $apk $aligned
if ($LASTEXITCODE -ne 0) { throw 'apksigner failed' }
& "$buildTools\apksigner.bat" verify --verbose --min-sdk-version 18 $apk
if ($LASTEXITCODE -ne 0) { throw 'signature verify failed' }
& "$buildTools\aapt.exe" dump badging $apk
if ($LASTEXITCODE -ne 0) { throw 'aapt badging failed' }
Get-FileHash -Algorithm SHA256 $apk
