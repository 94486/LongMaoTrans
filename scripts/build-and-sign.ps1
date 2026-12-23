# Build LongMaoTrans debug APK, align to 16 KB page size and re-sign with the dev keystore (Windows PowerShell).
# Requirements: JDK 17+ (JAVA_HOME), Android SDK (ANDROID_HOME or ANDROID_SDK_ROOT).
$ErrorActionPreference = "Stop"

$Root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
Set-Location $Root

if (-not $env:JAVA_HOME) { Write-Error "JAVA_HOME is not set (need JDK 17+)"; exit 1 }
$Sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { $null }
if (-not $Sdk) { Write-Error "ANDROID_HOME / ANDROID_SDK_ROOT is not set"; exit 1 }

$Bt = Get-ChildItem (Join-Path $Sdk "build-tools") -Directory | Sort-Object Name | Select-Object -Last 1
$Zipalign = Join-Path $Bt.FullName "zipalign.exe"
$Apksigner = Join-Path $Bt.FullName "apksigner.bat"
if (-not (Test-Path $Zipalign) -or -not (Test-Path $Apksigner)) { Write-Error "zipalign/apksigner not found in $($Bt.FullName)"; exit 1 }

if (-not (Test-Path "local.properties")) {
    "sdk.dir=$($Sdk -replace '\\', '/')" | Set-Content -Encoding ASCII "local.properties"
}

if (Test-Path "gradlew.bat") { & .\gradlew.bat --no-daemon --console=plain assembleDebug } else { gradle --no-daemon --console=plain assembleDebug }
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$Ver = (Get-Content "version.properties" | Where-Object { $_ -match '^versionName=' } | Select-Object -First 1) -replace '^versionName=', ''
$OutDir = Join-Path $Root "dist"
New-Item -ItemType Directory -Force $OutDir | Out-Null
$Src = "app\build\outputs\apk\debug\app-debug.apk"
$Tmp = Join-Path $OutDir ".longmao-align.tmp.apk"
$Out = Join-Path $OutDir "LongMaoTrans-$Ver-debug.apk"

& $Zipalign -f -P 16 4 $Src $Tmp
& $Apksigner sign --ks keystore/debug.keystore --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey --out $Out $Tmp
Remove-Item $Tmp -ErrorAction SilentlyContinue
& $Zipalign -c -P 16 4 $Out
if ($LASTEXITCODE -ne 0) { Write-Error "zipalign check failed"; exit 1 }
Write-Host "OK: $Out"
