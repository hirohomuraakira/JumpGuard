<#
  跳转卫士 一键构建脚本（不需要 Gradle / Android Studio）

  依赖：
    JDK 17
    Android SDK，需装 platforms;android-36 与 build-tools;36.0.0

  用法：
    $env:ANDROID_SDK = "C:\Android\sdk"
    $env:JAVA_HOME   = "C:\Program Files\Microsoft\jdk-17"
    $env:JUMPGUARD_KS_PASS = "你的签名口令"
    .\build.ps1

  说明：
    - 签名文件默认取项目根目录的 jumpguard.jks，可用 -Ks 指定别的路径
    - 口令只从环境变量 JUMPGUARD_KS_PASS 读取，不写在脚本里（避免口令进仓库）
    - 首次运行如果没有 keystore，会用该口令自动生成一份，请自行备份
#>

param(
    [string]$Sdk = $env:ANDROID_SDK,
    [string]$Jdk = $env:JAVA_HOME,
    [string]$Ks = ""
)

$ErrorActionPreference = "Stop"
$proj = $PSScriptRoot

if (-not $Sdk) { throw "请先设置 ANDROID_SDK 环境变量，或用 -Sdk 指定 Android SDK 路径" }
if (-not $Jdk) { throw "请先设置 JAVA_HOME 环境变量，或用 -Jdk 指定 JDK 17 路径" }
if (-not $Ks) { $Ks = Join-Path $proj "jumpguard.jks" }

$pass = $env:JUMPGUARD_KS_PASS
if (-not $pass) { throw "请先设置 JUMPGUARD_KS_PASS 环境变量（签名口令）" }

$bt = (Get-ChildItem (Join-Path $Sdk "build-tools") -Directory |
        Sort-Object Name -Descending | Select-Object -First 1).FullName
$jar = Join-Path $Sdk "platforms\android-36\android.jar"
$out = Join-Path $proj "build"

if (-not (Test-Path $jar)) { throw "找不到 $jar，请确认已安装 platforms;android-36" }

$env:JAVA_HOME = $Jdk
$env:Path = (Join-Path $Jdk "bin") + ";" + $env:Path

# 版本号从 AndroidManifest.xml 读，避免两处不一致
$manifestText = Get-Content (Join-Path $proj "AndroidManifest.xml") -Raw
$ver = if ($manifestText -match 'android:versionName="([^"]+)"') { $Matches[1] } else { "dev" }
$apk = Join-Path $proj "JumpGuard-$ver.apk"

Write-Host "build-tools: $bt"
Write-Host "version: $ver"

if (Test-Path $out) { Remove-Item $out -Recurse -Force }
New-Item -ItemType Directory -Force -Path "$out\flat", "$out\gen", "$out\classes", "$out\dex" | Out-Null

Write-Host "=== 1/6 compile resources ==="
$resFiles = Get-ChildItem (Join-Path $proj "res") -Recurse -File
foreach ($f in $resFiles) {
    & "$bt\aapt2.exe" compile -o "$out\flat" $f.FullName
    if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed: $($f.FullName)" }
}
Write-Host "compiled $((Get-ChildItem "$out\flat" -File).Count) flat files"

Write-Host "=== 2/6 link resources ==="
$flatArgs = (Get-ChildItem "$out\flat" -File | ForEach-Object { $_.FullName })
& "$bt\aapt2.exe" link -o "$out\base.apk" -I $jar --manifest (Join-Path $proj "AndroidManifest.xml") --java "$out\gen" $flatArgs
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "=== 3/6 javac ==="
$javaFiles = @()
$javaFiles += (Get-ChildItem (Join-Path $proj "src") -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$javaFiles += (Get-ChildItem "$out\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
& "$Jdk\bin\javac.exe" -encoding UTF-8 --release 11 -classpath $jar -d "$out\classes" $javaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
Write-Host "classes: $((Get-ChildItem "$out\classes" -Recurse -Filter *.class).Count)"

Write-Host "=== 4/6 d8 ==="
& "$Jdk\bin\jar.exe" --create --file "$out\classes.jar" -C "$out\classes" .
& "$bt\d8.bat" --lib $jar --min-api 30 --output "$out\dex" "$out\classes.jar"
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "=== 5/6 package ==="
Copy-Item "$out\base.apk" "$out\unsigned.apk" -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$out\unsigned.apk", [System.IO.Compression.ZipArchiveMode]::Update)
$dexEntry = $zip.CreateEntry('classes.dex', [System.IO.Compression.CompressionLevel]::Optimal)
$dexStream = $dexEntry.Open()
$dexBytes = [System.IO.File]::ReadAllBytes("$out\dex\classes.dex")
$dexStream.Write($dexBytes, 0, $dexBytes.Length)
$dexStream.Close()
$zip.Dispose()

& "$bt\zipalign.exe" -f -p 4 "$out\unsigned.apk" "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "=== 6/6 sign ==="
if (-not (Test-Path $Ks)) {
    Write-Host "未找到 keystore，正在生成：$Ks"
    & "$Jdk\bin\keytool.exe" -genkeypair -keystore $Ks -alias jumpguard -keyalg RSA -keysize 2048 -validity 10950 `
        -storepass $pass -keypass $pass -dname "CN=JumpGuard, OU=Personal, O=Personal, C=CN"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
    Write-Host "已生成，请务必备份这个文件；以后升级包必须用同一份签名。"
}

& "$bt\apksigner.bat" sign --ks $Ks --ks-pass "pass:$pass" --key-pass "pass:$pass" `
    --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true `
    --out $apk "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

& "$bt\apksigner.bat" verify --print-certs $apk
Write-Host "=== DONE ==="
Get-Item $apk | Select-Object FullName, @{n = 'MB'; e = { [math]::Round($_.Length / 1MB, 2) } }
