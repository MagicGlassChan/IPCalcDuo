# ============================================================
# IPCalcDuo 一键构建脚本（Windows PowerShell 5.1）
# 作者：MagicGlassChan
# 默认先下载并验证最新 GeoLite 数据，再构建 APK。
# 用法：powershell -ExecutionPolicy Bypass -File .\build.ps1
# 离线复用已验证数据：.\build.ps1 -SkipGeoUpdate
# 签名：IPCALCDUO_KEYSTORE / IPCALCDUO_KSPASS / IPCALCDUO_CERT_SHA256 必填
# 可选：IPCALCDUO_KEYPASS / IPCALCDUO_ALIAS；-VersionName / -VersionCode 用于滚动发布
# ============================================================
param(
    [switch]$SkipGeoUpdate,
    [string]$VersionName = '1.10.0',
    [int]$VersionCode = 10
)
$ErrorActionPreference = 'Stop'

$root = $PSScriptRoot
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $root '..\.temp\tools\android-sdk' }
$jdk = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { Join-Path $root '..\.temp\tools\jdk17' }
$version = $VersionName
$versionCode = $VersionCode
if ($version -notmatch '^[0-9A-Za-z][0-9A-Za-z._+-]{0,63}$' -or $versionCode -le 0) {
    throw '版本名只能包含字母、数字、点、下划线、加号和连字符；versionCode 必须为正整数'
}
$outApk = Join-Path $root ('IPCalcDuo_v' + $version + '.apk')
$ALIAS = if ($env:IPCALCDUO_ALIAS) { $env:IPCALCDUO_ALIAS } else { 'ipcalc' }
$KSPASS = $env:IPCALCDUO_KSPASS
$KEYPASS = if ($env:IPCALCDUO_KEYPASS) { $env:IPCALCDUO_KEYPASS } else { $KSPASS }
$KS = $env:IPCALCDUO_KEYSTORE

if (-not $SkipGeoUpdate) {
    Write-Host '==> [0/8] 拉取并验证最新 GeoLite 数据...'
    & python (Join-Path $root 'scripts\update_geodata.py') --dest (Join-Path $root 'assets')
    if ($LASTEXITCODE -ne 0) { throw 'GeoLite 数据更新失败；默认不会使用旧数据继续构建' }
}
& python (Join-Path $root 'scripts\update_geodata.py') --dest (Join-Path $root 'assets') --verify-only
if ($LASTEXITCODE -ne 0) { throw '本地 GeoLite 数据完整性校验失败' }
foreach ($name in @('country.bin','cn.bin','asn.bin','asnorg.bin','dict-country.txt','dict-cnregion.txt','dict-cncity.txt','dict-org.txt','manifest.json')) {
    if (-not (Test-Path -LiteralPath (Join-Path $root ('assets\geo\' + $name)))) { throw '缺少 GeoLite 数据：' + $name }
}

function Get-ShortPath([string]$p) {
    if (-not (Test-Path -LiteralPath $p)) { return $null }
    $r = cmd /c ('for %I in ("' + $p + '") do @echo %~sI') 2>&1
    $sp = "$r".Trim()
    if ($sp -and (Test-Path -LiteralPath $sp)) { return $sp }
    return $null
}
function Assert-AsciiPath([string]$name, [string]$p) {
    if (-not $p -or $p -match '[^\x20-\x7E]') {
        throw "$name 不是可用的 ASCII 路径。请将工作区临时映射为 ASCII 盘符后构建。"
    }
}

$rootS = Get-ShortPath $root
$sdkS = Get-ShortPath $sdk
$jdkS = Get-ShortPath $jdk
Assert-AsciiPath '项目路径' $rootS
Assert-AsciiPath 'Android SDK 路径' $sdkS
Assert-AsciiPath 'JDK 路径' $jdkS

$bt = Join-Path $sdkS 'build-tools\34.0.0'
$platform = Join-Path $sdkS 'platforms\android-34\android.jar'
$obj = Join-Path $env:TEMP 'ipcalcduo-build'
if (-not (Test-Path (Join-Path $bt 'aapt2.exe'))) { throw "找不到 build-tools：$bt" }
if (-not (Test-Path $platform)) { throw "找不到 android.jar：$platform" }
if (-not (Test-Path -LiteralPath $KS)) { throw '找不到签名密钥。请设置 IPCALCDUO_KEYSTORE；不会自动生成或替换密钥。' }
if ([string]::IsNullOrEmpty($KSPASS)) { throw '未设置 IPCALCDUO_KSPASS；不会从源码读取或保存明文口令。' }
if ([string]::IsNullOrEmpty($env:IPCALCDUO_CERT_SHA256)) { throw '未设置 IPCALCDUO_CERT_SHA256；发布构建必须锁定证书指纹。' }

$env:JAVA_HOME = (Resolve-Path $jdk).Path
$env:IPCALCDUO_KEYPASS = $KEYPASS
if (Test-Path $obj) { Remove-Item $obj -Recurse -Force }
New-Item -ItemType Directory -Path "$obj\gen", "$obj\classes", "$obj\dex" -Force | Out-Null

Write-Host '==> [1/8] aapt2 编译资源...'
& (Join-Path $bt 'aapt2.exe') compile --dir (Join-Path $rootS 'res') -o (Join-Path $obj 'res.zip')
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile 失败' }

Write-Host '==> [2/8] aapt2 链接生成基础 APK 与 R.java...'
$baseApk = Join-Path $obj 'base.apk'
& (Join-Path $bt 'aapt2.exe') link -o $baseApk `
    -I $platform `
    --manifest (Join-Path $rootS 'AndroidManifest.xml') `
    --java (Join-Path $obj 'gen') `
    -A (Join-Path $rootS 'assets') `
    --min-sdk-version 31 --target-sdk-version 34 `
    --version-code $versionCode --version-name $version `
    --auto-add-overlay `
    (Join-Path $obj 'res.zip')
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link 失败' }

Write-Host '==> [3/8] javac 编译 Java 源码...'
$javaSources = @(Get-ChildItem (Join-Path $rootS 'java') -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$javaSources += Join-Path $obj 'gen\io\github\magicglasschan\ipcalcduo\R.java'
$ErrorActionPreference = 'Continue'
& (Join-Path $jdkS 'bin\javac.exe') -encoding UTF-8 `
    -source 1.8 -target 1.8 -bootclasspath $platform `
    -d (Join-Path $obj 'classes') $javaSources
$javacExit = $LASTEXITCODE
$ErrorActionPreference = 'Stop'
if ($javacExit -ne 0) { throw 'javac 编译失败' }

Write-Host '==> [4/8] d8 生成 classes.dex（min-api 31）...'
$classFiles = Get-ChildItem (Join-Path $obj 'classes') -Recurse -Filter *.class | ForEach-Object { $_.FullName }
cmd /c ('"{0}" --release --lib "{1}" --min-api 31 --output "{2}" {3}' -f `
    (Join-Path $bt 'd8.bat'), $platform, (Join-Path $obj 'dex'), ($classFiles -join ' '))
if ($LASTEXITCODE -ne 0 -or -not (Test-Path (Join-Path $obj 'dex\classes.dex'))) { throw 'd8 生成 dex 失败' }

Write-Host '==> [5/8] 注入 classes.dex 并修正 assets 路径分隔符...'
Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open((Resolve-Path $baseApk).Path, 'Update')
try {
    $old = $zip.GetEntry('classes.dex'); if ($old) { $old.Delete() }
    $entry = $zip.CreateEntry('classes.dex', [System.IO.Compression.CompressionLevel]::Optimal)
    $bytes = [System.IO.File]::ReadAllBytes((Join-Path $obj 'dex\classes.dex'))
    $fs = $entry.Open(); $fs.Write($bytes, 0, $bytes.Length); $fs.Close()
} finally { $zip.Dispose() }
$zip = [System.IO.Compression.ZipFile]::Open((Resolve-Path $baseApk).Path, 'Update')
try {
    $bad = @($zip.Entries | Where-Object { $_.FullName.Contains('\') })
    foreach ($e in $bad) {
        $len = [int]$e.Length
        $bytes = New-Object byte[] $len
        $s = $e.Open(); $read = 0; while ($read -lt $len) { $n = $s.Read($bytes, $read, $len - $read); if ($n -le 0) { throw 'ZIP 条目读取失败' }; $read += $n }; $s.Close()
        $name = $e.FullName.Replace('\','/')
        $e.Delete()
        $ne = $zip.CreateEntry($name, [System.IO.Compression.CompressionLevel]::Optimal)
        $ds = $ne.Open(); $ds.Write($bytes, 0, $len); $ds.Close()
    }
    Write-Host ('    已修正反斜杠条目：' + $bad.Count + ' 个')
} finally { $zip.Dispose() }

Write-Host '==> [6/8] zipalign 对齐...'
$aligned = Join-Path $obj 'aligned.apk'
& (Join-Path $bt 'zipalign.exe') -f 4 $baseApk $aligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign 失败' }

Write-Host '==> [7/8] 使用既有密钥签名（v2+v3，minSdk 31 无需 v1）...'
$final = Join-Path $obj 'final.apk'
& (Join-Path $bt 'apksigner.bat') sign --ks $KS --ks-key-alias $ALIAS `
    --ks-pass env:IPCALCDUO_KSPASS --key-pass env:IPCALCDUO_KEYPASS `
    --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true `
    --out $final $aligned
if ($LASTEXITCODE -ne 0 -or -not (Test-Path $final)) { throw 'apksigner 签名失败' }

Write-Host '==> [8/8] 校验 v2/v3 签名、证书与 APK 结构...'
$verifyOutput = @(& (Join-Path $bt 'apksigner.bat') verify --verbose --print-certs --min-sdk-version 24 $final 2>&1)
$verifyExit = $LASTEXITCODE
$verifyOutput | ForEach-Object { Write-Host $_ }
if ($verifyExit -ne 0) { throw 'apksigner 验证失败' }
if (-not ($verifyOutput -match 'Verified using v2 scheme.*true' -and $verifyOutput -match 'Verified using v3 scheme.*true')) {
    throw 'APK 未同时通过 v2/v3 签名验证'
}
if ($env:IPCALCDUO_CERT_SHA256) {
    $expected = ($env:IPCALCDUO_CERT_SHA256 -replace '[^0-9A-Fa-f]', '').ToLowerInvariant()
    $actualLine = ($verifyOutput | Select-String 'certificate SHA-256 digest:' | Select-Object -First 1).ToString()
    $actual = (($actualLine -split ':')[-1] -replace '[^0-9A-Fa-f]', '').ToLowerInvariant()
    if (-not $actual -or $actual -ne $expected) { throw '签名证书指纹与 IPCALCDUO_CERT_SHA256 不一致' }
}
& (Join-Path $bt 'aapt2.exe') dump badging $final | Select-String -Pattern 'package:|sdkVersion|targetSdkVersion|application-label|native-code'
if ($LASTEXITCODE -ne 0) { throw 'APK 元数据验证失败' }

function Read-ZipEntryMethod([string]$apkPath, [string]$wantName) {
    $fs = [System.IO.File]::OpenRead($apkPath)
    try {
        $buf = New-Object byte[] 4
        $fs.Seek(-22, 'End') | Out-Null
        $null = $fs.Read($buf, 0, 4)
        if ([BitConverter]::ToUInt32($buf,0) -ne 0x06054b50) { return -1 }
        $fs.Seek(-6, 'End') | Out-Null
        $null = $fs.Read($buf, 0, 4)
        $cdOff = [BitConverter]::ToUInt32($buf, 0)
        $fs.Seek([long]$cdOff, 'Begin') | Out-Null
        while ($true) {
            $head = New-Object byte[] 46
            if ($fs.Read($head, 0, 46) -lt 46) { break }
            if ([BitConverter]::ToUInt32($head, 0) -ne 0x02014b50) { break }
            $method = [BitConverter]::ToUInt16($head, 10)
            $nLen = [BitConverter]::ToUInt16($head, 28)
            $eLen = [BitConverter]::ToUInt16($head, 30)
            $cLen = [BitConverter]::ToUInt16($head, 32)
            $nb = New-Object byte[] $nLen
            $null = $fs.Read($nb, 0, $nLen)
            if ([System.Text.Encoding]::UTF8.GetString($nb) -eq $wantName) { return [int]$method }
            $fs.Seek([long]($eLen + $cLen), 'Current') | Out-Null
        }
        return -1
    } finally { $fs.Dispose() }
}
$arscMethod = Read-ZipEntryMethod $final 'resources.arsc'
if ($arscMethod -ne 0) { throw 'resources.arsc 必须为 STORED(0)' }
$readZip = [System.IO.Compression.ZipFile]::OpenRead($final)
try { $backslash = @($readZip.Entries | Where-Object { $_.FullName.Contains('\') }).Count } finally { $readZip.Dispose() }
if ($backslash -gt 0) { throw 'APK 仍含反斜杠资源路径' }
& (Join-Path $bt 'zipalign.exe') -c 4 $final
if ($LASTEXITCODE -ne 0) { throw '最终 APK zipalign 校验失败' }

Copy-Item $final $outApk -Force
Write-Host ''
Write-Host ('构建完成 -> ' + (Resolve-Path $outApk).Path)
Write-Host ('大小：{0:N2} MB' -f ((Get-Item $outApk).Length / 1MB))
