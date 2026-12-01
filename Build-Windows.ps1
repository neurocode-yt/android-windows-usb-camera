param([string] $Apk = (Join-Path $PSScriptRoot 'Reno USB Camera.apk'))

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if (-not (Test-Path -LiteralPath $Apk -PathType Leaf)) {
    throw 'Build the Android APK first or provide it with -Apk.'
}

$distribution = Join-Path $PSScriptRoot 'dist\Reno USB Camera'
$source = Join-Path $distribution 'source'
$android = Join-Path $source 'android'
New-Item -ItemType Directory -Path $distribution, $source, $android -Force | Out-Null
foreach ($file in 'reno_camera.py','desktop_ui.py','desktop_preview.py','desktop_crop.py','desktop_chroma.py','settings.py','framing.py','cuda_copy.py','Launcher.cs','requirements.txt','Build-Android.ps1','Build-Windows.ps1','LICENSE') {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot $file) -Destination $source
}
$androidSources = Get-ChildItem -LiteralPath (Join-Path $PSScriptRoot 'android') -File
Copy-Item -LiteralPath $androidSources.FullName -Destination $android
$readme = Join-Path $PSScriptRoot 'README.md'
if (Test-Path -LiteralPath $readme) { Copy-Item -LiteralPath $readme -Destination $distribution }
Copy-Item -LiteralPath $Apk -Destination (Join-Path $distribution 'Reno USB Camera.apk')

$compiler = Join-Path $env:SystemRoot 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
$launcher = Join-Path $distribution 'Reno USB Camera.exe'
& $compiler /nologo /target:winexe /platform:x64 /r:System.Windows.Forms.dll "/out:$launcher" (Join-Path $source 'Launcher.cs')
Get-Item -LiteralPath $launcher
