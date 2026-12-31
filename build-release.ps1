<#
  星曦向荣直播监听 · 正式版（release）一键构建
  ------------------------------------------------------------------
  用法（工程根目录）：
    .\build-release.ps1                        # 打 release APK，复制到 dist\；连着一台设备就装上
    .\build-release.ps1 -NoInstall             # 只打包，不装机
    .\build-release.ps1 -Serial UO9L8DV4YXZPJ7IV   # 多台设备时指定装哪台
    .\build-release.ps1 -Bump 121              # 顺便把 versionCode 改成 121 再打包
    或者直接双击 build-release.bat

  第一次运行会自动生成固定签名（keystore\livemonitor-release.jks + keystore.properties，都不入库），
  之后所有正式包都用同一把证书，能互相覆盖升级。
  兼容 Windows PowerShell 5.1 与 PowerShell 7。
  产物：app\build\outputs\apk\release\app-release.apk，另复制一份到 dist\
#>
[CmdletBinding()]
param(
    [switch]$NoInstall,
    [string]$Serial,
    [int]$Bump = 0,
    # 密码不写进脚本：默认从本地 keystore.properties 读，读不到才让人输
    [string]$StorePassword
)

$ErrorActionPreference = 'Continue'
$root      = $PSScriptRoot
$apkPath   = Join-Path $root 'app\build\outputs\apk\release\app-release.apk'
$distDir   = Join-Path $root 'dist'
$pkg       = 'cn.zhangheng.livemonitor'
$alias     = 'livemonitor'
$ksDir     = Join-Path $root 'keystore'
$ksFile    = Join-Path $ksDir 'livemonitor-release.jks'
$propsFile = Join-Path $root 'keystore.properties'
Set-Location -LiteralPath $root

function Step([string]$msg) { Write-Host "`n== $msg ==" -ForegroundColor Cyan }
function Die([string]$msg)  { Write-Host "`n[X] $msg" -ForegroundColor Red; exit 1 }

# 调本地程序统一走这里：stdout/stderr 都当普通文本收，不受 ErrorActionPreference 干扰
# （PowerShell 5.1 里 java -version 走 stderr，直接调会被当成终止错误）
function Invoke-Native {
    param([string]$Exe, [string[]]$Arguments = @())
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $lines = & $Exe @Arguments 2>&1 | ForEach-Object { "$_" }
        $code  = $LASTEXITCODE
    } catch {
        $lines = @("$_")
        $code  = 1
    } finally {
        $ErrorActionPreference = $prev
    }
    [pscustomobject]@{ ExitCode = $code; Out = @($lines) }
}

# ---------- 1. JDK ----------
function Get-JavaMajor([string]$javaHome) {
    if (-not $javaHome) { return 0 }
    $exe = Join-Path $javaHome 'bin\java.exe'
    if (-not (Test-Path -LiteralPath $exe)) { return 0 }
    $r = Invoke-Native $exe @('-version')
    $first = "$($r.Out | Select-Object -First 1)"
    if ($first -match '"(\d+)\.?') {
        $m = [int]$Matches[1]
        if ($m -eq 1 -and $first -match '"1\.(\d+)') { return [int]$Matches[1] }
        return $m
    }
    return 0
}

Step '检查构建环境'
$jbrCandidates = @(
    'E:\Program Files\Android\Android Studio\jbr',
    'C:\Program Files\Android\Android Studio\jbr'
)
if (-not $env:JAVA_HOME -or (Get-JavaMajor $env:JAVA_HOME) -lt 17) {
    $old = if ($env:JAVA_HOME) { "$env:JAVA_HOME (java $(Get-JavaMajor $env:JAVA_HOME))" } else { '未设置' }
    foreach ($j in $jbrCandidates) {
        if ((Get-JavaMajor $j) -ge 17) { $env:JAVA_HOME = $j; break }
    }
    if (-not $env:JAVA_HOME -or (Get-JavaMajor $env:JAVA_HOME) -lt 17) {
        Die "找不到 JDK 17+：当前 JAVA_HOME=$old；请设置 JAVA_HOME，或确认 Android Studio 的 jbr 目录"
    }
    Write-Host "JAVA_HOME 原为 $old，改用 $env:JAVA_HOME (java $(Get-JavaMajor $env:JAVA_HOME))" -ForegroundColor Yellow
}
Write-Host "JAVA_HOME = $env:JAVA_HOME (java $(Get-JavaMajor $env:JAVA_HOME))"

$sdkRoots = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT,
              'E:\Users\Administrator\AppData\Local\Android\Sdk',
              (Join-Path $env:LOCALAPPDATA 'Android\Sdk')) | Where-Object { $_ } | Select-Object -Unique
if (-not $env:ANDROID_HOME) {
    foreach ($s in $sdkRoots) {
        if (Test-Path -LiteralPath (Join-Path $s 'platform-tools')) { $env:ANDROID_HOME = $s; break }
    }
}
if ($env:ANDROID_HOME) { Write-Host "ANDROID_HOME = $env:ANDROID_HOME" }
if (-not $env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME = Join-Path $env:USERPROFILE '.gradle' }

function Find-SdkTool([string]$relative) {
    foreach ($sdk in $sdkRoots) {
        $full = Join-Path $sdk $relative
        if (Test-Path -LiteralPath $full) { return $full }
    }
    return $null
}
function Find-BuildTool([string]$exe) {
    foreach ($sdk in $sdkRoots) {
        $bt = Join-Path $sdk 'build-tools'
        if (-not (Test-Path -LiteralPath $bt)) { continue }
        $hit = Get-ChildItem -LiteralPath $bt -Directory | Sort-Object Name -Descending |
               ForEach-Object { Join-Path $_.FullName $exe } |
               Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
        if ($hit) { return $hit }
    }
    return $null
}

# ---------- 2. 版本号 ----------
$gradleFile  = Join-Path $root 'app\build.gradle.kts'
$gradleText  = Get-Content -LiteralPath $gradleFile -Raw -Encoding UTF8
if ($Bump -gt 0) {
    $gradleText = [regex]::Replace($gradleText, '(versionCode\s*=\s*)\d+', "`${1}$Bump")
    [System.IO.File]::WriteAllText($gradleFile, $gradleText, [System.Text.UTF8Encoding]::new($false))
    Write-Host "versionCode 已改为 $Bump" -ForegroundColor Yellow
}
$versionName = if ($gradleText -match 'versionName\s*=\s*"([^"]+)"') { $Matches[1] } else { '?' }
$versionCode = if ($gradleText -match 'versionCode\s*=\s*(\d+)')      { $Matches[1] } else { '?' }

# ---------- 3. 固定签名 ----------
Step '准备正式版签名'

# 密码只在本地 keystore.properties（已进 .gitignore），仓库里不留任何明文密码
function Read-KsProps([string]$path) {
    $h = @{}
    if (Test-Path -LiteralPath $path) {
        foreach ($line in Get-Content -LiteralPath $path -Encoding UTF8) {
            if ($line -match '^\s*([^#=\s]+)\s*=\s*(.*)$') { $h[$Matches[1]] = $Matches[2].Trim() }
        }
    }
    $h
}
$ksProps = Read-KsProps $propsFile
if (-not $StorePassword) { $StorePassword = $ksProps['storePassword'] }
if (-not $StorePassword) {
    $sec = Read-Host '输入正式版签名密码（第一次运行会用它生成固定证书）' -AsSecureString
    $StorePassword = [System.Net.NetworkCredential]::new('', $sec).Password
}
$keyPassword = $ksProps['keyPassword']
if (-not $keyPassword) { $keyPassword = $StorePassword }
if ($ksProps['storeFile'] -and -not (Test-Path -LiteralPath $ksFile)) {
    $alt = Join-Path $root $ksProps['storeFile']
    if (Test-Path -LiteralPath $alt) { $ksFile = $alt }
}

if (-not (Test-Path -LiteralPath $ksFile) -or -not (Test-Path -LiteralPath $propsFile)) {
    New-Item -ItemType Directory -Force -Path $ksDir | Out-Null
    $keytool = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
    if (-not (Test-Path -LiteralPath $keytool)) { Die "找不到 keytool：$keytool" }
    Write-Host '没找到签名，正在生成一把新的固定证书（只在第一次运行）…' -ForegroundColor Yellow
    $r = Invoke-Native $keytool @(
        '-genkeypair', '-v', '-keystore', $ksFile, '-alias', $alias,
        '-keyalg', 'RSA', '-keysize', '3072', '-validity', '10000',
        '-storepass', $StorePassword, '-keypass', $keyPassword,
        '-dname', 'CN=ZhangHeng, OU=LiveMonitor, O=XingXiXiangRong, L=Honghe, ST=Yunnan, C=CN'
    )
    if ($r.ExitCode -ne 0 -or -not (Test-Path -LiteralPath $ksFile)) {
        $r.Out | ForEach-Object { Write-Host $_ -ForegroundColor Red }
        Die "生成签名失败（keytool exit $($r.ExitCode)）"
    }
    $props = @(
        'storeFile=keystore/livemonitor-release.jks',
        "storePassword=$StorePassword",
        "keyAlias=$alias",
        "keyPassword=$keyPassword"
    ) -join "`r`n"
    [System.IO.File]::WriteAllText($propsFile, $props + "`r`n", [System.Text.UTF8Encoding]::new($false))
    Write-Host "已生成：$ksFile" -ForegroundColor Green
    Write-Host "已写入：$propsFile（内含密码，已加入 .gitignore，不要提交）" -ForegroundColor Green
    Write-Host '这把证书以后每次打正式包都用它，换掉会导致老用户装不上新版（签名冲突）' -ForegroundColor DarkGray
} else {
    Write-Host "签名：$ksFile（固定证书）"
}

$keytool = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
$ksSha1 = $null
$kl = Invoke-Native $keytool @('-list', '-v', '-keystore', $ksFile, '-storepass', $StorePassword, '-alias', $alias)
$m = $kl.Out | Select-String -Pattern 'SHA1:\s*([0-9A-Fa-f:]+)' | Select-Object -First 1
if ($m) { $ksSha1 = ($m.Matches[0].Groups[1].Value).ToUpper() }
if ($ksSha1) { Write-Host "证书 SHA1：$ksSha1" -ForegroundColor DarkGray }

# ---------- 4. 构建 ----------
Step "构建 release：v$versionName ($versionCode)"
$logFile = Join-Path $root 'build\release-build.log'
New-Item -ItemType Directory -Force -Path (Split-Path -LiteralPath $logFile) | Out-Null
# 合并 stderr 的活交给 cmd 做：Windows PowerShell 5.1 一旦把 native 的 stderr 接进自己的管道，
# 就会包成 RemoteException / NativeCommandError 红字，JDK 的 WARNING 看着像构建失败
$gradlew = Join-Path $root 'gradlew.bat'
$noise   = '^WARNING: (A restricted method|java\.lang\.System::load|Use --enable-native-access|Restricted methods will be blocked)'
& cmd.exe /c "`"$gradlew`" assembleRelease --console=plain 2>&1" |
    Tee-Object -FilePath $logFile | ForEach-Object {
        # JDK 25 的 native-access 提示只是噪音，跟构建结果无关
        if ("$_" -notmatch $noise) { Write-Host $_ }
    }
$buildCode = $LASTEXITCODE
if ($buildCode -ne 0) {
    Write-Host "`n构建失败，关键信息：" -ForegroundColor Red
    Select-String -Path $logFile -Pattern 'FAILURE|What went wrong|ERROR:|^e: ' -Context 0,3 |
        Select-Object -First 6 | ForEach-Object {
            Write-Host $_.Line -ForegroundColor Red
            $_.Context.PostContext | ForEach-Object { Write-Host $_ }
        }
    Write-Host "完整日志：$logFile" -ForegroundColor Yellow
    Die "构建失败（gradle exit $buildCode）"
}
if (-not (Test-Path -LiteralPath $apkPath)) { Die "构建结束但没找到产物：$apkPath" }

$apk = Get-Item -LiteralPath $apkPath
Step '构建成功'
Write-Host ('APK   : {0}' -f $apk.FullName) -ForegroundColor Green
Write-Host ('版本  : v{0} ({1})' -f $versionName, $versionCode)
Write-Host ('大小  : {0:N1} MB' -f ($apk.Length / 1MB))
Write-Host ('时间  : {0}' -f $apk.LastWriteTime)
Write-Host ('SHA256: {0}' -f (Get-FileHash -LiteralPath $apk.FullName -Algorithm SHA256).Hash)

# ---------- 5. 签名校验 ----------
$apkSha1 = $null
$apksigner = Find-BuildTool 'apksigner.bat'
if ($apksigner) {
    $r    = Invoke-Native $apksigner @('verify', '--print-certs', $apk.FullName)
    $line = $r.Out | Select-String -Pattern 'SHA-1.*digest' | Select-Object -First 1
    if ($line) {
        $hex = ("$line" -split ':', 2)[1].Trim().ToUpper()
        if ($hex -match '^[0-9A-F]{40}$') { $hex = $hex -replace '(..)(?!$)', '$1:' }
        $apkSha1 = $hex
        Write-Host "APK 签名SHA1: $hex"
    }
} else {
    Write-Host '（没找到 apksigner，跳过签名校验）' -ForegroundColor DarkGray
}
if ($ksSha1 -and $apkSha1 -and $ksSha1 -ne $apkSha1) {
    Write-Host '[警告] APK 的签名和 keystore 里的不一致：这次包很可能退回了 debug 签名，不能分发！' -ForegroundColor Yellow
}
if ($apkSha1 -and $ksSha1 -and $ksSha1 -eq $apkSha1) {
    Write-Host '签名与固定证书一致，可以分发' -ForegroundColor Green
}

# ---------- 6. 复制到 dist ----------
New-Item -ItemType Directory -Force -Path $distDir | Out-Null
$distName = "【星曦向荣】直播监听-v$versionName.apk"
$distPath = Join-Path $distDir $distName
Copy-Item -LiteralPath $apk.FullName -Destination $distPath -Force
Write-Host "`n已复制一份到：$distPath" -ForegroundColor Green

# ---------- 7. 装机 ----------
if ($NoInstall) { Step '已跳过装机（-NoInstall）'; exit 0 }

Step '检查设备'
$adb = Find-SdkTool 'platform-tools\adb.exe'
if (-not $adb) {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { $adb = $cmd.Source }
}
if (-not $adb) {
    Write-Host '没找到 adb，跳过装机（也可以手动 adb install -r 上面那个 APK）' -ForegroundColor Yellow
    exit 0
}
Write-Host "adb = $adb"

$r = Invoke-Native $adb @('devices')
$devices = @($r.Out | Select-String -Pattern '^(\S+)\s+device$' | ForEach-Object { $_.Matches[0].Groups[1].Value })
if ($devices.Count -eq 0) {
    Write-Host '没有检测到已连接的设备，跳过装机（手机插 USB、开 USB 调试后重跑即可）' -ForegroundColor Yellow
    exit 0
}

if ($Serial) {
    if ($devices -notcontains $Serial) { Die "设备 $Serial 不在已连接列表：$($devices -join ', ')" }
    $target = $Serial
} elseif ($devices.Count -eq 1) {
    $target = $devices[0]
} else {
    Write-Host "检测到多台设备：$($devices -join ', ')" -ForegroundColor Yellow
    Die '请用 -Serial 指定要装到哪一台'
}

Write-Host "目标设备：$target"
Step '安装 APK'
$r = Invoke-Native $adb @('-s', $target, 'install', '-r', $apk.FullName)
if ($r.ExitCode -ne 0 -and (($r.Out -join ' ') -match 'VERSION_DOWNGRADE')) {
    Write-Host '手机上已有更高 versionCode 的版本，改用覆盖降级安装' -ForegroundColor Yellow
    $r = Invoke-Native $adb @('-s', $target, 'install', '-r', '-d', $apk.FullName)
}
$r.Out | ForEach-Object { Write-Host $_ }
if ($r.ExitCode -ne 0) {
    if (($r.Out -join ' ') -match 'INCOMPATIBLE|签名') {
        Write-Host @'

手机上装的是另一把证书打的包（多半是 debug 版），签名冲突装不上。
正式版换签名后必须卸载旧版才能装，注意这会清掉 App 里的设置和监听列表：
  adb -s <设备> uninstall cn.zhangheng.livemonitor
不想清数据就别装正式版，继续用 debug 版测试。
'@ -ForegroundColor Yellow
    }
    Die "安装失败（adb exit $($r.ExitCode)）"
}

$p = Invoke-Native $adb @('-s', $target, 'shell', 'dumpsys', 'package', $pkg)
$ver = $p.Out | Select-String -Pattern 'versionName=' | Select-Object -First 1
if ($ver) { Write-Host "已安装：$("$ver".Trim())" -ForegroundColor Green }

Invoke-Native $adb @('-s', $target, 'shell', 'monkey', '-p', $pkg, '-c', 'android.intent.category.LAUNCHER', '1') | Out-Null
Write-Host '已启动 App' -ForegroundColor Green
