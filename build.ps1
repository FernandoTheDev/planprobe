# Plan Probe build for Windows (PowerShell 5.1+).
# Usage: .\build.ps1 [-Install]
# Requires JDK 17+, Android SDK build-tools and platforms/android-36.
param([switch]$Install)

$ErrorActionPreference = "Stop"
Set-Location -Path $PSScriptRoot

function Find-Sdk {
    if ($env:ANDROID_HOME) { return $env:ANDROID_HOME }
    if ($env:ANDROID_SDK_ROOT) { return $env:ANDROID_SDK_ROOT }
    $candidate = Join-Path $env:LOCALAPPDATA "Android\Sdk"
    if (Test-Path $candidate) { return $candidate }
    throw "Android SDK não encontrado. Defina ANDROID_HOME."
}

$Sdk = Find-Sdk
$BuildToolsRoot = Join-Path $Sdk "build-tools"
if (-not (Test-Path $BuildToolsRoot)) { throw "build-tools não encontrado em $BuildToolsRoot" }

$BtVersion = $env:BT_VERSION
if (-not $BtVersion) {
    $BtVersion = Get-ChildItem $BuildToolsRoot -Directory |
        Sort-Object { try { [version]$_.Name } catch { [version]"0.0.0" } } -Descending |
        Select-Object -First 1 -ExpandProperty Name
}
$BT = Join-Path $BuildToolsRoot $BtVersion

$Platform = $env:PLATFORM
if (-not $Platform) {
    foreach ($candidate in @("android-36", "android-35", "android-34", "android-33")) {
        if (Test-Path (Join-Path $Sdk "platforms\$candidate")) { $Platform = $candidate; break }
    }
}
if (-not $Platform) {
    $Platform = Get-ChildItem (Join-Path $Sdk "platforms") -Directory |
        Sort-Object { try { [version]($_.Name -replace 'android-', '') } catch { [version]"0.0.0" } } -Descending |
        Select-Object -First 1 -ExpandProperty Name
}
$AJ = Join-Path $Sdk "platforms\$Platform\android.jar"

if (-not (Test-Path $AJ)) { throw "android.jar não encontrado em $AJ" }
foreach ($tool in @("d8.bat", "aapt2.exe", "zipalign.exe", "apksigner.bat")) {
    if (-not (Test-Path (Join-Path $BT $tool))) { throw "$tool não encontrado em $BT" }
}

$D8 = Join-Path $BT "d8.bat"
$Aapt2 = Join-Path $BT "aapt2.exe"
$ZipAlign = Join-Path $BT "zipalign.exe"
$ApkSigner = Join-Path $BT "apksigner.bat"

Write-Host "[0/6] limpando artefatos do app"
foreach ($path in @("build\classes", "build\dex", "build\module-dex", "build\res", "build\gen")) {
    if (Test-Path $path) { Remove-Item $path -Recurse -Force }
}
foreach ($file in @("build\base.apk", "build\aligned.apk", "build\plan-probe.apk",
                   "build\plan-probe.apk.idsig", "build\classes.jar", "build\res.zip")) {
    if (Test-Path $file) { Remove-Item $file -Force }
}
New-Item -ItemType Directory -Force -Path "build\classes", "build\dex", "build\res" | Out-Null

Write-Host "[1/6] javac ($Platform)"
$sources = Get-ChildItem -Path "src" -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
$boot = "$AJ;$BT\core-lambda-stubs.jar"
& javac -source 8 -target 8 -Xlint:-options -bootclasspath $boot -d "build\classes" @sources
if ($LASTEXITCODE -ne 0) { throw "javac falhou" }

Write-Host "[2/6] d8 (app)"
& jar cf "build\classes.jar" -C "build\classes" .
if ($LASTEXITCODE -ne 0) { throw "jar falhou" }
& $D8 --release --min-api 26 --lib $AJ --output "build\dex" "build\classes.jar"
if ($LASTEXITCODE -ne 0) { throw "d8 falhou" }

Write-Host "[3/6] aapt2 (recursos e manifesto)"
& $Aapt2 compile --dir "res" -o "build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile falhou" }
& $Aapt2 link -o "build\base.apk" -I $AJ --manifest "AndroidManifest.xml" `
    --min-sdk-version 26 --target-sdk-version 36 --auto-add-overlay -R "build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link falhou" }

Write-Host "[4/6] empacotando classes.dex"
Add-Type -AssemblyName System.IO.Compression.FileSystem
$apkPath = (Resolve-Path "build\base.apk").Path
$dexPath = (Resolve-Path "build\dex\classes.dex").Path
$zip = [System.IO.Compression.ZipFile]::Open($apkPath, [System.IO.Compression.ZipArchiveMode]::Update)
try {
    $existing = $zip.GetEntry("classes.dex")
    if ($existing) { $existing.Delete() }
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
        $zip, $dexPath, "classes.dex",
        [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
} finally {
    $zip.Dispose()
}

Write-Host "[5/6] alinhando e assinando"
& $ZipAlign -f 4 "build\base.apk" "build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign falhou" }

$ks = $env:DEBUG_KEYSTORE
if (-not $ks) { $ks = Join-Path $HOME ".android\debug.keystore" }
if (-not (Test-Path $ks)) {
    $parent = Split-Path $ks -Parent
    New-Item -ItemType Directory -Force -Path $parent | Out-Null
    & keytool -genkeypair -v -keystore $ks -storepass android -keypass android `
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=Android Debug,O=Android,C=US" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "keytool falhou" }
}
& $ApkSigner sign --ks $ks --ks-pass pass:android --key-pass pass:android `
    --out "build\plan-probe.apk" "build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner falhou" }
& $ApkSigner verify "build\plan-probe.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner verify falhou" }

Write-Host "[6/6] módulo Billing (para o bridge)"
if (Test-Path "libs\classes.jar") {
    New-Item -ItemType Directory -Force -Path "build\module-dex" | Out-Null
    & $D8 --release --min-api 26 --lib $AJ --output "build\module-dex" "libs\classes.jar"
    if ($LASTEXITCODE -ne 0) { throw "d8 (module) falhou" }
    $moduleApk = Join-Path (Resolve-Path "build").Path "module.apk"
    if (Test-Path $moduleApk) { Remove-Item $moduleApk -Force }
    $moduleZip = [System.IO.Compression.ZipFile]::Open($moduleApk, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $moduleZip, (Resolve-Path "build\module-dex\classes.dex").Path, "classes.dex",
            [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
    } finally {
        $moduleZip.Dispose()
    }
    Write-Host "  build\module.apk"
} else {
    Write-Host "  libs\classes.jar ausente; pulando módulo"
}

$apk = Get-Item "build\plan-probe.apk"
Write-Host ""
Write-Host ("{0}  {1:N1} KB" -f $apk.FullName, ($apk.Length / 1KB))
Write-Host ("SHA-256: " + (Get-FileHash $apk.FullName -Algorithm SHA256).Hash.ToLower())

if ($Install) {
    & adb install -r "build\plan-probe.apk"
    & adb shell am start -n com.kilocode.planprobe/.ScannerActivity
}
