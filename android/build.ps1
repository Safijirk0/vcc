# Сборка VCC.apk без Gradle и Android Studio.
# Нужны: JDK 17, Android build-tools 35 и android.jar (platform 35).
#
# Пример:
#   powershell -ExecutionPolicy Bypass -File build.ps1 `
#     -Jdk "C:\jdk-17" `
#     -BuildTools "C:\Android\build-tools\35.0.0" `
#     -Platform "C:\Android\platforms\android-35\android.jar"
#
# Готовый файл: android\VCC.apk

param(
    [string]$Jdk = $env:JAVA_HOME,
    [string]$BuildTools = "",
    [string]$Platform = ""
)

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$out = Join-Path $root "build"
$gen = Join-Path $out "gen"
$classes = Join-Path $out "classes"
$dexDir = Join-Path $out "dex"
$resZip = Join-Path $out "resources.zip"
$baseApk = Join-Path $out "base.apk"
$alignedApk = Join-Path $out "aligned.apk"
$finalApk = Join-Path $root "VCC.apk"
$keystore = Join-Path $root "vcc.keystore"
$storePass = $env:VCC_KEYSTORE_PASS
if (-not $storePass) { $storePass = "vccpass" }

if (-not $Jdk -or -not (Test-Path (Join-Path $Jdk "bin\javac.exe"))) {
    throw "Укажите -Jdk (корень JDK 17), например C:\jdk-17"
}
if (-not $BuildTools) {
    if ($env:ANDROID_SDK_ROOT) {
        $BuildTools = Join-Path $env:ANDROID_SDK_ROOT "build-tools\35.0.0"
    } elseif ($env:ANDROID_HOME) {
        $BuildTools = Join-Path $env:ANDROID_HOME "build-tools\35.0.0"
    }
}
if (-not $BuildTools -or -not (Test-Path (Join-Path $BuildTools "aapt2.exe"))) {
    throw "Укажите -BuildTools (папку build-tools 35.0.0 с aapt2.exe)"
}
if (-not $Platform -and $env:ANDROID_SDK_ROOT) {
    $Platform = Join-Path $env:ANDROID_SDK_ROOT "platforms\android-35\android.jar"
}
if (-not $Platform -or -not (Test-Path $Platform)) {
    throw "Укажите -Platform (путь к android.jar от platform 35)"
}

$env:JAVA_HOME = $Jdk
$env:PATH = (Join-Path $Jdk "bin") + ";" + $env:PATH

$javac = Join-Path $Jdk "bin\javac.exe"
$keytool = Join-Path $Jdk "bin\keytool.exe"
$aapt2 = Join-Path $BuildTools "aapt2.exe"
$zipalign = Join-Path $BuildTools "zipalign.exe"
$d8Jar = Join-Path $BuildTools "lib\d8.jar"
$apksigner = Join-Path $BuildTools "apksigner.bat"

foreach ($tool in @($javac, $keytool, $aapt2, $zipalign, $d8Jar, $apksigner)) {
    if (-not (Test-Path $tool)) { throw "Не найден инструмент: $tool" }
}

if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force $out, $gen, $classes, $dexDir | Out-Null

Write-Host "1/7 aapt2 compile..."
& $aapt2 compile --dir (Join-Path $root "res") -o $resZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "2/7 aapt2 link..."
& $aapt2 link -o $baseApk -I $Platform --manifest (Join-Path $root "AndroidManifest.xml") `
    --java $gen --auto-add-overlay $resZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "3/7 javac..."
$sources = @()
Get-ChildItem -Path (Join-Path $root "java") -Recurse -Filter *.java | ForEach-Object {
    $sources += '"' + $_.FullName.Replace('\', '/') + '"'
}
$rJava = Join-Path $gen "ru\vcc\remote\R.java"
if (-not (Test-Path $rJava)) { throw "R.java не сгенерирован: $rJava" }
$sources += '"' + $rJava.Replace('\', '/') + '"'
$sourcesFile = Join-Path $out "sources.txt"
Set-Content -Path $sourcesFile -Value $sources -Encoding ASCII
& $javac -encoding UTF-8 -source 8 -target 8 -nowarn -classpath $Platform -d $classes "@$sourcesFile"
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "4/7 d8..."
$classFiles = @()
Get-ChildItem -Path $classes -Recurse -Filter *.class | ForEach-Object {
    $classFiles += $_.FullName.Replace('\', '/')
}
$classFile = Join-Path $out "classes.txt"
Set-Content -Path $classFile -Value $classFiles -Encoding ASCII
& (Join-Path $Jdk "bin\java.exe") -cp $d8Jar com.android.tools.r8.D8 `
    --release --lib $Platform --min-api 23 --output $dexDir "@$classFile"
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

$dex = Join-Path $dexDir "classes.dex"
if (-not (Test-Path $dex)) { throw "classes.dex не создан" }

Write-Host "5/7 упаковка classes.dex..."
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($baseApk, [System.IO.Compression.ZipArchiveMode]::Update)
$entry = $zip.CreateEntry("classes.dex", [System.IO.Compression.CompressionLevel]::Optimal)
$entryStream = $entry.Open()
$dexBytes = [System.IO.File]::ReadAllBytes($dex)
$entryStream.Write($dexBytes, 0, $dexBytes.Length)
$entryStream.Close()
$zip.Dispose()

Write-Host "6/7 zipalign..."
& $zipalign -f -p 4 $baseApk $alignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "7/7 подпись..."
if (-not (Test-Path $keystore)) {
    & $keytool -genkeypair -v -keystore $keystore -alias vcc -keyalg RSA -keysize 2048 `
        -validity 10000 -storepass $storePass -keypass $storePass `
        -dname "CN=VCC, OU=VCC, O=VCC, L=Home, C=RU"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}
& $apksigner sign --ks $keystore --ks-key-alias vcc `
    --ks-pass "pass:$storePass" --key-pass "pass:$storePass" `
    --v4-signing-enabled false `
    --out $finalApk $alignedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

& $apksigner verify --print-certs $finalApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

$size = [math]::Round((Get-Item $finalApk).Length / 1KB, 1)
Write-Host ""
Write-Host "Готово: $finalApk ($size КБ)"
