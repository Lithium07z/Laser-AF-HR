param([switch]$Watch)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$ks = Join-Path $here 'debug.keystore'
$name = 'lafhr'
if ($Watch) {
    $here = Join-Path $here 'watch'
    $name = 'lafwatch'
}
$sdkFile = Join-Path $PSScriptRoot 'sdk.local.txt'
$sdkPaths = @($env:ANDROID_SDK_ROOT, $env:ANDROID_HOME)
if (Test-Path -LiteralPath $sdkFile) {
    $sdkPaths += (Get-Content -Raw -LiteralPath $sdkFile).Trim()
}
$sdk = $sdkPaths | Where-Object {
    $_ -and (Test-Path -LiteralPath "$_\platforms\android-34\android.jar") -and
        (Test-Path -LiteralPath "$_\build-tools\34.0.0\aapt2.exe")
} | Select-Object -First 1
if (-not $sdk) {
    throw 'Set ANDROID_HOME or ANDROID_SDK_ROOT to an SDK with Platform 34 and Build Tools 34.0.0.'
}
$bt = Join-Path $sdk 'build-tools\34.0.0'
$jar = Join-Path $sdk 'platforms\android-34\android.jar'
if (-not $env:JAVA_HOME) { $env:JAVA_HOME = 'C:\Program Files\Java\jdk-20' }
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
$out = Join-Path $here 'out'

if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force "$out\classes", "$out\dex", "$out\gen" | Out-Null

& "$bt\aapt2.exe" compile --dir "$here\res" -o "$out\resources.zip"
if ($LASTEXITCODE) { throw 'aapt2 compile failed' }
& "$bt\aapt2.exe" link -o "$out\base.apk" -I $jar --manifest "$here\AndroidManifest.xml" --min-sdk-version 29 --target-sdk-version 34 --java "$out\gen" "$out\resources.zip"
if ($LASTEXITCODE) { throw 'aapt2 link failed' }

$srcs = Get-ChildItem -Recurse -LiteralPath "$here\src", "$out\gen" -Filter *.java | ForEach-Object FullName
& javac --release 11 -encoding UTF-8 -Xlint:-options -cp $jar -d "$out\classes" @srcs
if ($LASTEXITCODE) { throw 'javac failed' }

$classes = Get-ChildItem -Recurse "$out\classes" -Filter *.class | ForEach-Object FullName
& "$bt\d8.bat" --release --min-api 29 --lib $jar --output "$out\dex" @classes
if ($LASTEXITCODE) { throw 'd8 failed' }

Copy-Item "$out\base.apk" "$out\unsigned.apk"
python -c "import zipfile,sys; z=zipfile.ZipFile(sys.argv[1],'a'); z.write(sys.argv[2],'classes.dex'); z.close()" "$out\unsigned.apk" "$out\dex\classes.dex"
if ($LASTEXITCODE) { throw 'zip failed' }

& "$bt\zipalign.exe" -p -f 4 "$out\unsigned.apk" "$out\aligned.apk"
if ($LASTEXITCODE) { throw 'zipalign failed' }

if (-not (Test-Path $ks)) {
    $ErrorActionPreference = 'Continue'
    & keytool -genkeypair -keystore $ks -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=Android Debug,O=Android,C=US' 2>&1 | Out-Null
    $ErrorActionPreference = 'Stop'
    if ($LASTEXITCODE) { throw 'keytool failed' }
}
& "$bt\apksigner.bat" sign --ks $ks --ks-pass pass:android --out "$out\$name.apk" "$out\aligned.apk"
if ($LASTEXITCODE) { throw 'apksigner failed' }
Write-Output "APK: $out\$name.apk"
