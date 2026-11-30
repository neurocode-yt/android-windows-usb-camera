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
$android = Join-Path $env:ANDROID_HOME 'platforms\android-36\android.jar'
$source = Join-Path $PSScriptRoot 'android'
$build = Join-Path $PSScriptRoot 'build'
New-Item -ItemType Directory -Path "$build\classes", "$build\dex" -Force | Out-Null

$javaSources = (Get-ChildItem -LiteralPath $source -Filter '*.java' -File).FullName
& "$env:JAVA_HOME\bin\javac.exe" --release 17 -cp $android -d "$build\classes" $javaSources
& "$env:JAVA_HOME\bin\jar.exe" cf "$build\classes.jar" -C "$build\classes" .
& "$tools\d8.bat" --lib $android --min-api 33 --output "$build\dex" "$build\classes.jar"
& "$tools\aapt2.exe" link -o "$build\unsigned.apk" -I $android --manifest "$source\AndroidManifest.xml"
& "$env:JAVA_HOME\bin\jar.exe" uf "$build\unsigned.apk" -C "$build\dex" classes.dex
& "$tools\zipalign.exe" -f 4 "$build\unsigned.apk" "$build\aligned.apk"
$output = Join-Path $PSScriptRoot 'Reno USB Camera.apk'
& "$tools\apksigner.bat" sign --ks $KeyStore --ks-key-alias $KeyAlias --ks-pass 'env:RENO_KEYSTORE_PASSWORD' --out $output "$build\aligned.apk"
& "$tools\apksigner.bat" verify $output
Get-Item -LiteralPath $output | Select-Object Name,Length
