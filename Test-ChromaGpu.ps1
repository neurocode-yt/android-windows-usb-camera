param(
    [Parameter(Mandatory)] [string] $KeyStore,
    [string] $KeyAlias = 'reno-usb',
    [string] $BuildToolsVersion = '36.0.0'
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if (-not $env:ANDROID_HOME -or -not $env:JAVA_HOME -or -not $env:RENO_KEYSTORE_PASSWORD) {
    throw 'Set ANDROID_HOME, JAVA_HOME, and RENO_KEYSTORE_PASSWORD before building.'
}

$tools = Join-Path $env:ANDROID_HOME "build-tools\$BuildToolsVersion"
$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
$android = Join-Path $env:ANDROID_HOME 'platforms\android-36\android.jar'
$check = Join-Path $PSScriptRoot 'android-tests'
$build = Join-Path $PSScriptRoot 'build\chroma-test'
New-Item -ItemType Directory -Path "$build\classes", "$build\dex" -Force | Out-Null

& "$env:JAVA_HOME\bin\javac.exe" --release 17 -cp $android -d "$build\classes" `
    "$check\ChromaGpuSmoke.java" "$PSScriptRoot\android\ChromaRenderer.java" "$PSScriptRoot\android\ChromaSettings.java" `
    "$PSScriptRoot\android\Framing.java" "$PSScriptRoot\android\CaptureProfile.java" "$PSScriptRoot\android\VideoEffects.java" `
    "$PSScriptRoot\android\BackgroundMedia.java" "$PSScriptRoot\android\BackgroundLoop.java"
& "$env:JAVA_HOME\bin\jar.exe" cf "$build\classes.jar" -C "$build\classes" .
& "$tools\d8.bat" --lib $android --min-api 33 --output "$build\dex" "$build\classes.jar"
& "$tools\aapt2.exe" link -o "$build\unsigned.apk" -I $android --manifest "$check\AndroidManifest.xml" -A "$check\assets"
& "$env:JAVA_HOME\bin\jar.exe" uf "$build\unsigned.apk" -C "$build\dex" classes.dex
& "$tools\zipalign.exe" -f 4 "$build\unsigned.apk" "$build\aligned.apk"
$apk = Join-Path $build 'RenoChromaTest.apk'
& "$tools\apksigner.bat" sign --ks $KeyStore --ks-key-alias $KeyAlias --ks-pass 'env:RENO_KEYSTORE_PASSWORD' --out $apk "$build\aligned.apk"

& $adb -d install -r $apk
try {
    $result = & $adb -d shell am instrument -w 'org.usbcamera.renochromacheck/org.usbcamera.renolink.ChromaGpuSmoke'
    $result | Write-Output
    if (-not ($result -match 'Reno chroma GPU checks passed')) { throw 'Android shader check failed.' }
} finally {
    & $adb -d uninstall org.usbcamera.renochromacheck
}
