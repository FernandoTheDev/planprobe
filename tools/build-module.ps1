# Build only the Billing module APK used by the Frida bridge.
$ErrorActionPreference = "Stop"
Set-Location -Path (Join-Path $PSScriptRoot "..")

function Find-Sdk {
    if ($env:ANDROID_HOME) { return $env:ANDROID_HOME }
    if ($env:ANDROID_SDK_ROOT) { return $env:ANDROID_SDK_ROOT }
    $candidate = Join-Path $env:LOCALAPPDATA "Android\Sdk"
    if (Test-Path $candidate) { return $candidate }
    throw "Android SDK não encontrado. Defina ANDROID_HOME."
}

$Sdk = Find-Sdk
$BtVersion = $env:BT_VERSION
if (-not $BtVersion) {
    $BtVersion = Get-ChildItem (Join-Path $Sdk "build-tools") -Directory |
        Sort-Object { try { [version]$_.Name } catch { [version]"0.0.0" } } -Descending |
        Select-Object -First 1 -ExpandProperty Name
}
$Platform = $env:PLATFORM
if (-not $Platform) {
    foreach ($candidate in @("android-36", "android-35", "android-34")) {
        if (Test-Path (Join-Path $Sdk "platforms\$candidate")) { $Platform = $candidate; break }
    }
}
$BT = Join-Path $Sdk "build-tools\$BtVersion"
$AJ = Join-Path $Sdk "platforms\$Platform\android.jar"

if (-not (Test-Path "libs\classes.jar")) { throw "libs\classes.jar não encontrado" }
if (-not (Test-Path (Join-Path $BT "d8.bat"))) { throw "d8 não encontrado em $BT" }
if (-not (Test-Path $AJ)) { throw "android.jar não encontrado em $AJ" }

if (Test-Path "build\module-dex") { Remove-Item "build\module-dex" -Recurse -Force }
New-Item -ItemType Directory -Force -Path "build\module-dex" | Out-Null
& (Join-Path $BT "d8.bat") --release --min-api 26 --lib $AJ --output "build\module-dex" "libs\classes.jar"
if ($LASTEXITCODE -ne 0) { throw "d8 falhou" }

$moduleApk = Join-Path (Resolve-Path "build").Path "module.apk"
if (Test-Path $moduleApk) { Remove-Item $moduleApk -Force }
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($moduleApk, [System.IO.Compression.ZipArchiveMode]::Create)
try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
        $zip, (Resolve-Path "build\module-dex\classes.dex").Path, "classes.dex",
        [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
} finally {
    $zip.Dispose()
}
Get-Item $moduleApk | Select-Object FullName, Length
