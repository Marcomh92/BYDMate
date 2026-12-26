#!/usr/bin/env pwsh
<#
.SYNOPSIS
One-emulator bench lab for Assistant v3 production readiness (W-01).

.DESCRIPTION
Installs the car debug APK and the phone companion debug APK on one Android emulator,
drives the car app through its debug bench broadcasts (com.bydmate.app.bench.CONTROL)
and runs named scenarios with PASS/FAIL output. The phone companion's debug TCP listener
(127.0.0.1:47820, LP.2 T2) connects the two apps on the same emulator.

Commands:
  install          Install both debug APKs and prepare the emulator (permissions, listener access).
  run <scenario>   Reset to a clean bench, run one scenario; exit 0 on PASS, 1 on FAIL.
  all              Run all scenarios and print a summary.
  list             List the scenarios and their expected state.
  status           Show the emulator, APKs and installed packages.
  help             Show this help.

See scripts/lab/README.md for prerequisites, the bench broadcast contract and the
release APK check (scripts/lab/verify-release.ps1).

.EXAMPLE
pwsh scripts/lab/lab.ps1 list
.EXAMPLE
pwsh scripts/lab/lab.ps1 run pair-car-first
.EXAMPLE
pwsh scripts/lab/lab.ps1 all
#>
param(
    [Parameter(Position = 0)][string]$Command = 'help',
    [Parameter(Position = 1)][string]$Scenario = '',
    [string]$Serial = ''
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$script:LabRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$script:LabPhonePackage = 'com.bydmate.link.debug'
$script:LabPhoneActivity = 'com.bydmate.link.ui.MainActivity'
$script:LabPhoneListener = 'com.bydmate.link.debug/com.bydmate.link.features.messages.MessageListenerService'
$script:LabCarPackage = 'com.bydmate.app'
$script:LabCarActivity = 'com.bydmate.app/.MainActivity'
$script:LabCarReceiver = 'com.bydmate.app/.bench.BenchControlReceiver'
$script:LabBenchAction = 'com.bydmate.app.bench.CONTROL'
$script:LabBenchTag = 'BenchControl'
$script:LabDeadline = $null
$script:LabAdbPath = $null
$script:LabCarStarted = $false
$script:LabScreenSizes = @{}

# Scenarios known to fail until a named unit lands; W-04 (SET-01/SET-03) and W-06 (LNK-2) landed
# and their scenarios now pass, so this table is empty.
$script:LabExpectedFailures = [ordered]@{}

$script:LabScenarios = [ordered]@{
    'pair-car-first'   = 'the car confirms first, then the phone; link reaches Connected over debug TCP'
    'pair-phone-first' = 'the phone confirms first, then the car; link reaches Connected over debug TCP'
    'reconnect'        = 'connected link; bench reconnect asks the manager to redial; reaches Connected again'
    'sms-strip'        = 'incoming SMS on the phone produces a message strip on the car'
    'missed-call'      = 'unanswered incoming call produces a missed-call strip on the car'
    'incoming-call'    = 'ringing incoming call is announced through scripted speech'
    'switch-off'       = 'Messages and Calls off: no strip, no call announcement'
    'drive'            = 'a whole drive: message, navigation prompt, call, park, off and the next start'
    'link-lost-call'   = 'the phone app dies during a call: nothing is spoken into it and the link recovers'
    'car-killed'       = 'the car app is killed mid-drive: it reconnects without pairing and still shows messages'
    'phone-killed'     = 'the phone app is killed mid-drive: the car notices, reconnects and still shows messages'
    'pair-repeat'      = 'pairs LAB_PAIR_COUNT times (default 5) to catch a pairing that hangs now and then'
    'msg-offer'        = 'a message is offered aloud; "yes" reads it with its card, then "Reply?"'
    'msg-offer-no'     = 'a message is offered aloud; "no" drops it without a model round'
    'msg-reply'        = 'the driver dictates a reply; it reaches the messaging app'
    'msg-long'         = 'a text longer than "Read up to": "Shall I continue?", once yes and once no'
    'msg-photo'        = 'a photo: the card shows the picture while the message is read'
    'msg-voice'        = 'a WhatsApp voice message is fetched from the voice notes folder and played'
    'msg-voice-denied' = 'a voice message without access to the voice notes folder: the car says why'
    'msg-voice-unsure' = 'two recordings fit one voice message: the car says that it could not find it'
    'msg-queue'        = 'A writes three times and B once during another request: A, A, A, "Reply?", then B'
    'msg-play-busy'    = 'Play is tapped while the assistant is busy: the message waits for the answer'
    'msg-early-yes'    = 'the voice button and "yes" during the question: the message is read at once'
    'msg-voice-two'    = 'two voice messages of one sender: both are played in order, then one "Reply?"'
    'msg-switch'       = 'another chat is asked for in between: the question for the rest names the sender'
    'msg-no-speech'    = 'spoken output off: strip only with Play off, no question, microphone closed'
    'msg-dutch'        = 'in Dutch: a group photo, and a new message while a long text is read'
    'msg-before-link'  = 'unread messages from before the link: summary strip, then one chat after the other'
}

# The message scenarios talk through whole exchanges and drive is a whole trip: a longer default deadline.
$script:LabMessageTimeoutSec = 300

function Write-LabStep {
    param([string]$Message)
    Write-Host "==> $Message" -ForegroundColor Cyan
}

function Write-LabInfo {
    param([string]$Message)
    Write-Host "    $Message"
}

function Write-LabWarn {
    param([string]$Message)
    Write-Host "WARN: $Message" -ForegroundColor Yellow
}

function Get-LabRemainingSeconds {
    param([datetime]$Deadline)
    return [Math]::Max(0.0, ($Deadline - (Get-Date)).TotalSeconds)
}

function Invoke-External {
    param(
        [Parameter(Mandatory)][string]$FilePath,
        [string[]]$Arguments = @(),
        [int]$TimeoutSec = 60
    )
    $psi = [System.Diagnostics.ProcessStartInfo]::new()
    $psi.FileName = $FilePath
    foreach ($arg in $Arguments) { $psi.ArgumentList.Add([string]$arg) }
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
    $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $process = [System.Diagnostics.Process]::Start($psi)
    try {
        $stdout = $process.StandardOutput.ReadToEndAsync()
        $stderr = $process.StandardError.ReadToEndAsync()
        if (-not $process.WaitForExit($TimeoutSec * 1000)) {
            try { $process.Kill($true) } catch { }
            throw "Timed out after ${TimeoutSec}s: $(Split-Path -Leaf $FilePath) $($Arguments -join ' ')"
        }
        $process.WaitForExit()
        $output = ($stdout.Result + $stderr.Result).Trim()
        return [pscustomobject]@{ Output = $output; ExitCode = $process.ExitCode }
    } finally {
        $process.Dispose()
    }
}

function Get-LabAdbPath {
    if ($script:LabAdbPath) { return $script:LabAdbPath }
    $candidates = [System.Collections.Generic.List[string]]::new()
    foreach ($root in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)) {
        if (-not $root) { continue }
        $platformTools = Join-Path $root 'platform-tools'
        $candidates.Add((Join-Path $platformTools 'adb.exe'))
        $candidates.Add((Join-Path $platformTools 'adb'))
    }
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate) {
            $script:LabAdbPath = (Resolve-Path -LiteralPath $candidate).Path
            return $script:LabAdbPath
        }
    }
    $command = Get-Command adb -ErrorAction SilentlyContinue
    if ($command) {
        $script:LabAdbPath = $command.Source
        return $script:LabAdbPath
    }
    throw 'adb not found. Set ANDROID_HOME (or ANDROID_SDK_ROOT) to your Android SDK, or put adb on PATH.'
}

function Invoke-AdbCall {
    param(
        [Parameter(Mandatory)][string[]]$Arguments,
        [int]$TimeoutSec = 30
    )
    if ($script:LabDeadline) {
        $remaining = [Math]::Floor(($script:LabDeadline - (Get-Date)).TotalSeconds)
        if ($remaining -lt 1) { throw 'The scenario deadline expired (LAB_SCENARIO_TIMEOUT_S).' }
        if ($TimeoutSec -gt $remaining) { $TimeoutSec = [int]$remaining }
    }
    return (Invoke-External -FilePath (Get-LabAdbPath) -Arguments $Arguments -TimeoutSec $TimeoutSec)
}

function Invoke-AdbShell {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string]$Command,
        [switch]$AllowFail,
        [int]$TimeoutSec = 30
    )
    $result = Invoke-AdbCall -Arguments @('-s', $Serial, 'shell', $Command) -TimeoutSec $TimeoutSec
    if ($result.ExitCode -ne 0 -and -not $AllowFail) {
        throw "adb shell failed on ${Serial}: $Command`n$($result.Output)"
    }
    return $result.Output
}

function Invoke-LabEmu {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string[]]$Arguments
    )
    $result = Invoke-AdbCall -Arguments (@('-s', $Serial, 'emu') + $Arguments) -TimeoutSec 20
    if ($result.ExitCode -ne 0 -or $result.Output -match '^(?i)(KO|error)') {
        throw "Emulator console command failed ($($Arguments -join ' ')): $($result.Output)"
    }
    return $result.Output
}

function Resolve-LabSerial {
    param([string]$Requested)
    $result = Invoke-AdbCall -Arguments @('devices') -TimeoutSec 15
    if ($result.ExitCode -ne 0) { throw "adb devices failed: $($result.Output)" }
    $online = [System.Collections.Generic.List[string]]::new()
    foreach ($line in ($result.Output -split "`r?`n")) {
        if ($line -match '^(\S+)\s+device(\s|$)') { $online.Add($Matches[1]) }
    }
    $chosen = $Requested
    if (-not $chosen) { $chosen = $env:LAB_SERIAL }
    if ($chosen) {
        if (@($online) -notcontains $chosen) {
            throw "Device '$chosen' is not online. adb devices: $(@($online) -join ', ')"
        }
        Assert-LabEmulator -Serial $chosen
        return $chosen
    }
    $emulators = @($online | Where-Object { $_ -match '^emulator-\d+$' })
    if ($emulators.Count -eq 1) { return $emulators[0] }
    if ($emulators.Count -gt 1) {
        throw "Multiple emulators are online ($($emulators -join ', ')). Pass -Serial or set LAB_SERIAL."
    }
    throw 'No online Android emulator found (adb devices). Start one with at least 3 GB memory and retry.'
}

# The lab uninstalls apps and clears their data, which would destroy a real head unit's trips,
# charges, settings and keys, so every other device is refused, an explicit serial included.
function Assert-LabEmulator {
    param([Parameter(Mandatory)][string]$Serial)
    if ($Serial -match '^emulator-\d+$') { return }
    $isQemu = Invoke-AdbShell -Serial $Serial -Command 'getprop ro.kernel.qemu; getprop ro.boot.qemu' -AllowFail
    if ($isQemu -match '(?m)^1\s*$') { return }
    throw "Device '$Serial' is not an emulator. The lab wipes app data and only runs on an Android emulator."
}

function Find-LabNewestApk {
    param([Parameter(Mandatory)][string]$Directory)
    if (-not (Test-Path -LiteralPath $Directory)) { return $null }
    $candidates = @(Get-ChildItem -LiteralPath $Directory -Filter '*.apk' -File | Where-Object { $_.Name -notmatch 'androidTest' })
    if ($candidates.Count -eq 0) { return $null }
    return ($candidates | Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1).FullName
}

function Resolve-LabCarApk {
    if ($env:LAB_CAR_APK) {
        if (-not (Test-Path -LiteralPath $env:LAB_CAR_APK)) { throw "LAB_CAR_APK points to a missing file: $($env:LAB_CAR_APK)" }
        return (Resolve-Path -LiteralPath $env:LAB_CAR_APK).Path
    }
    $directory = Join-Path $script:LabRoot 'app/build/outputs/apk/debug'
    $apk = Find-LabNewestApk -Directory $directory
    if (-not $apk) { throw "No debug APK found in $directory. Build it first: ./gradlew :app:assembleDebug" }
    return $apk
}

function Resolve-LabPhoneApk {
    if ($env:LAB_PHONE_APK) {
        if (-not (Test-Path -LiteralPath $env:LAB_PHONE_APK)) { throw "LAB_PHONE_APK points to a missing file: $($env:LAB_PHONE_APK)" }
        return (Resolve-Path -LiteralPath $env:LAB_PHONE_APK).Path
    }
    $phoneRoot = Join-Path (Split-Path $script:LabRoot -Parent) 'BYDMate-Phone-Companion'
    $directory = Join-Path $phoneRoot 'app/build/outputs/apk/debug'
    $apk = Find-LabNewestApk -Directory $directory
    if (-not $apk) {
        throw "No phone companion debug APK found in $directory. Build it first in the phone project: ./gradlew :app:assembleDebug (or set LAB_PHONE_APK)."
    }
    return $apk
}

function Test-LabBytesContain {
    param(
        [Parameter(Mandatory)][AllowEmptyCollection()][byte[]]$Bytes,
        [Parameter(Mandatory)][string]$Text,
        [System.Text.Encoding]$Encoding = [System.Text.Encoding]::ASCII
    )
    $needle = $Encoding.GetBytes($Text)
    if ($needle.Length -eq 0 -or $Bytes.Length -lt $needle.Length) { return $false }
    $limit = $Bytes.Length - $needle.Length
    for ($i = 0; $i -le $limit; $i++) {
        if ($Bytes[$i] -ne $needle[0]) { continue }
        $matched = $true
        for ($j = 1; $j -lt $needle.Length; $j++) {
            if ($Bytes[$i + $j] -ne $needle[$j]) { $matched = $false; break }
        }
        if ($matched) { return $true }
    }
    return $false
}

function Test-LabApkDexContains {
    param(
        [Parameter(Mandatory)][string]$ApkPath,
        [Parameter(Mandatory)][string]$Marker
    )
    Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction SilentlyContinue
    $zip = [System.IO.Compression.ZipFile]::OpenRead($ApkPath)
    try {
        foreach ($entry in $zip.Entries) {
            if ($entry.FullName -notmatch '^classes\d*\.dex$') { continue }
            $stream = $entry.Open()
            try {
                $memory = [System.IO.MemoryStream]::new()
                $stream.CopyTo($memory)
                $bytes = $memory.ToArray()
            } finally {
                $stream.Dispose()
            }
            if (Test-LabBytesContain -Bytes $bytes -Text $Marker) { return $true }
        }
        return $false
    } finally {
        $zip.Dispose()
    }
}

function Assert-LabCarApkHasBench {
    param([Parameter(Mandatory)][string]$ApkPath)
    if (-not (Test-LabApkDexContains -ApkPath $ApkPath -Marker 'Lcom/bydmate/app/bench/BenchControlReceiver;')) {
        throw "Car APK $ApkPath does not contain the W-01 bench receiver (Lcom/bydmate/app/bench/BenchControlReceiver;). Build and pass the debug APK: ./gradlew :app:assembleDebug (or set LAB_CAR_APK)."
    }
}

function Install-LabApk {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string]$ApkPath,
        [Parameter(Mandatory)][string]$Package,
        [Parameter(Mandatory)][string]$Label
    )
    $result = Invoke-AdbCall -Arguments @('-s', $Serial, 'install', '-r', $ApkPath) -TimeoutSec 240
    if ($result.Output -notmatch '(?m)^Success') {
        if ($result.Output -match 'INSTALL_FAILED_UPDATE_INCOMPATIBLE|signatures do not match|INSTALL_FAILED_DOWNGRADE|INSTALL_FAILED_VERSION_DOWNGRADE') {
            Write-LabWarn "$Label on $Serial has a different signature; uninstalling the installed copy first"
            Invoke-AdbCall -Arguments @('-s', $Serial, 'uninstall', $Package) -TimeoutSec 60 | Out-Null
            $result = Invoke-AdbCall -Arguments @('-s', $Serial, 'install', '-r', $ApkPath) -TimeoutSec 240
        }
    }
    if ($result.Output -notmatch '(?m)^Success') {
        throw "Installing $Label failed on ${Serial}: $($result.Output)"
    }
    Write-LabInfo "Installed $Label on $Serial ($(Split-Path -Leaf $ApkPath))"
}

function Install-LabApps {
    param([Parameter(Mandatory)][string]$Serial)
    $car = Resolve-LabCarApk
    $phone = Resolve-LabPhoneApk
    Assert-LabCarApkHasBench -ApkPath $car
    Install-LabApk -Serial $Serial -ApkPath $car -Package $script:LabCarPackage -Label 'car debug app'
    Install-LabApk -Serial $Serial -ApkPath $phone -Package $script:LabPhonePackage -Label 'phone companion debug app'
    Write-LabInfo "Car APK: $car"
    Write-LabInfo "Phone APK: $phone"
}

function Test-LabPackageInstalled {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)][string]$Package)
    $output = Invoke-AdbShell -Serial $Serial -Command "pm path $Package" -AllowFail
    return ($output -match 'package:')
}

function Ensure-LabAppsInstalled {
    param([Parameter(Mandatory)][string]$Serial)
    $reinstall = ($env:LAB_REINSTALL -eq '1')
    if (-not $reinstall -and
        (Test-LabPackageInstalled -Serial $Serial -Package $script:LabCarPackage) -and
        (Test-LabPackageInstalled -Serial $Serial -Package $script:LabPhonePackage)) {
        return
    }
    Write-LabStep 'Installing the car debug APK and the phone companion debug APK'
    Install-LabApps -Serial $Serial
}

function Get-LabBluetoothState {
    param([Parameter(Mandatory)][string]$Serial)
    $dump = Invoke-AdbShell -Serial $Serial -Command 'dumpsys bluetooth_manager' -AllowFail
    if ($dump -match '(?m)^\s{2}state:\s*(\w+)') { return $Matches[1] }
    return 'UNKNOWN'
}

function Set-LabBluetoothOn {
    param([Parameter(Mandatory)][string]$Serial)
    if ((Get-LabBluetoothState -Serial $Serial) -eq 'ON') { return }
    foreach ($command in @('cmd bluetooth_manager enable', 'svc bluetooth enable')) {
        Invoke-AdbShell -Serial $Serial -Command $command -AllowFail | Out-Null
        $until = (Get-Date).AddSeconds(5)
        while ((Get-Date) -lt $until) {
            if ((Get-LabBluetoothState -Serial $Serial) -eq 'ON') { return }
            Start-Sleep -Milliseconds 500
        }
    }
    $state = Get-LabBluetoothState -Serial $Serial
    if ($state -ne 'ON') {
        throw "Bluetooth is not on ($state). The phone app refuses to pair while its virtual Bluetooth radio is broken; enable Bluetooth on the emulator and retry."
    }
}

function Configure-LabDevice {
    param([Parameter(Mandatory)][string]$Serial)
    Invoke-AdbShell -Serial $Serial -Command 'settings put global heads_up_notifications_enabled 0; svc power stayon true; settings put system screen_off_timeout 1800000; input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard' -AllowFail | Out-Null
    Set-LabBluetoothOn -Serial $Serial

    $phonePermissions = @(
        'android.permission.BLUETOOTH_CONNECT',
        'android.permission.POST_NOTIFICATIONS',
        'android.permission.READ_CALENDAR',
        'android.permission.WRITE_CALENDAR',
        'android.permission.READ_CONTACTS',
        'android.permission.SEND_SMS',
        'android.permission.READ_PHONE_STATE',
        'android.permission.READ_CALL_LOG',
        'android.permission.ANSWER_PHONE_CALLS'
    )
    # The car app asks for these runtime permissions on first launch; an unanswered request dialog
    # sits over the shared emulator screen and blocks the phone app's UI, so grant them up front.
    $carPermissions = @(
        'android.permission.ACCESS_FINE_LOCATION',
        'android.permission.ACCESS_COARSE_LOCATION',
        'android.permission.ACCESS_BACKGROUND_LOCATION',
        'android.permission.READ_EXTERNAL_STORAGE',
        'android.permission.WRITE_EXTERNAL_STORAGE',
        'android.permission.READ_CONTACTS',
        'android.permission.CALL_PHONE',
        'android.permission.READ_PHONE_STATE',
        'android.permission.POST_NOTIFICATIONS'
    )
    $grants = @(
        @{ Package = $script:LabPhonePackage; Permissions = $phonePermissions },
        @{ Package = $script:LabCarPackage; Permissions = $carPermissions }
    )
    foreach ($grant in $grants) {
        foreach ($permission in $grant.Permissions) {
            $output = Invoke-AdbShell -Serial $Serial -Command "pm grant $($grant.Package) $permission" -AllowFail
            if ($output -match 'Exception|Error') { Write-LabWarn "pm grant $permission`: $($output.Trim())" }
        }
    }

    # The car app draws the notification strip in a TYPE_APPLICATION_OVERLAY window, which needs
    # the overlay app-op before it attaches (without it the strip is dropped).
    Invoke-AdbShell -Serial $Serial -Command "appops set $($script:LabCarPackage) SYSTEM_ALERT_WINDOW allow" -AllowFail | Out-Null

    Invoke-AdbShell -Serial $Serial -Command ('cmd notification allow_listener ' + $script:LabPhoneListener) -AllowFail | Out-Null
    $enabled = Invoke-AdbShell -Serial $Serial -Command 'settings get secure enabled_notification_listeners' -AllowFail
    if ($enabled -notmatch [regex]::Escape($script:LabPhoneListener)) {
        Start-Sleep -Milliseconds 500
        $enabled = Invoke-AdbShell -Serial $Serial -Command 'settings get secure enabled_notification_listeners' -AllowFail
        if ($enabled -notmatch [regex]::Escape($script:LabPhoneListener)) {
            throw "Notification listener access was not granted for $($script:LabPhoneListener). enabled_notification_listeners=$($enabled.Trim())"
        }
    }
}

# --- UI helpers (uiautomator dump + input tap) ---

function Get-LabUiNodes {
    # -AllWindows includes overlays (the strip and the card), not only the active window.
    param([Parameter(Mandatory)][string]$Serial, [switch]$AllWindows)
    $option = if ($AllWindows) { '--windows ' } else { '' }
    try {
        $dump = Invoke-AdbShell -Serial $Serial -Command "uiautomator dump $option/sdcard/lab_ui.xml" -AllowFail -TimeoutSec 15
    } catch {
        return @()
    }
    if ($dump -notmatch '(?i)dumped') { return @() }
    try {
        $xmlResult = Invoke-AdbCall -Arguments @('-s', $Serial, 'exec-out', 'cat', '/sdcard/lab_ui.xml') -TimeoutSec 15
    } catch {
        return @()
    }
    if ($xmlResult.ExitCode -ne 0 -or $xmlResult.Output -notmatch '<hierarchy') { return @() }
    try {
        [xml]$document = $xmlResult.Output
    } catch {
        return @()
    }
    $list = [System.Collections.Generic.List[object]]::new()
    foreach ($node in $document.SelectNodes('//node')) {
        $text = [string]$node.GetAttribute('text')
        $desc = [string]$node.GetAttribute('content-desc')
        if (-not $text -and -not $desc) { continue }
        $bounds = [string]$node.GetAttribute('bounds')
        if ($bounds -notmatch '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$') { continue }
        $x1 = [int]$Matches[1]; $y1 = [int]$Matches[2]; $x2 = [int]$Matches[3]; $y2 = [int]$Matches[4]
        $list.Add([pscustomobject]@{
            Text      = $text
            Desc      = $desc
            Bounds    = $bounds
            CenterX   = [int](($x1 + $x2) / 2)
            CenterY   = [int](($y1 + $y2) / 2)
            Enabled   = (([string]$node.GetAttribute('enabled')) -eq 'true')
            Visible   = ($x2 -gt $x1 -and $y2 -gt $y1)
        })
    }
    return @($list)
}

function Get-LabVisibleTexts {
    param([Parameter(Mandatory)][string]$Serial)
    $nodes = @(Get-LabUiNodes -Serial $Serial)
    $texts = @($nodes | Where-Object { $_.Visible -and ($_.Text -or $_.Desc) } | ForEach-Object {
        if ($_.Text) { $_.Text } else { $_.Desc }
    } | Select-Object -Unique)
    return ($texts -join ' | ')
}

function Get-LabScreenSize {
    param([Parameter(Mandatory)][string]$Serial)
    if ($script:LabScreenSizes.ContainsKey($Serial)) { return $script:LabScreenSizes[$Serial] }
    $output = Invoke-AdbShell -Serial $Serial -Command 'wm size' -AllowFail
    if ($output -match '(\d+)x(\d+)') {
        $size = @{ Width = [int]$Matches[1]; Height = [int]$Matches[2] }
    } else {
        $size = @{ Width = 1080; Height = 2400 }
    }
    $script:LabScreenSizes[$Serial] = $size
    return $size
}

function Invoke-LabScrollDown {
    param([Parameter(Mandatory)][string]$Serial)
    $size = Get-LabScreenSize -Serial $Serial
    $x = [int]($size.Width / 2)
    $fromY = [int]($size.Height * 0.75)
    $toY = [int]($size.Height * 0.25)
    Invoke-AdbShell -Serial $Serial -Command "input swipe $x $fromY $x $toY 300" -AllowFail | Out-Null
}

function Find-LabUiNode {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string]$Pattern,
        [double]$TimeoutSec = 10,
        [switch]$Scroll,
        [int]$MaxScrolls = 8,
        [switch]$IncludeDisabled,
        [switch]$AllWindows
    )
    $until = (Get-Date).AddSeconds($TimeoutSec)
    if ($script:LabDeadline -and $script:LabDeadline -lt $until) { $until = $script:LabDeadline }
    $nextScrollAt = (Get-Date).AddMilliseconds(700)
    $scrolls = 0
    while ((Get-Date) -lt $until) {
        $nodes = @(Get-LabUiNodes -Serial $Serial -AllWindows:$AllWindows)
        foreach ($node in $nodes) {
            if (-not $node.Visible) { continue }
            if (-not $IncludeDisabled -and -not $node.Enabled) { continue }
            if (($node.Text -match $Pattern) -or ($node.Desc -match $Pattern)) { return $node }
        }
        if ($Scroll -and $scrolls -lt $MaxScrolls -and (Get-Date) -ge $nextScrollAt) {
            Invoke-LabScrollDown -Serial $Serial
            $scrolls++
            $nextScrollAt = (Get-Date).AddMilliseconds(700)
            continue
        }
        Start-Sleep -Milliseconds 300
    }
    return $null
}

function Wait-LabUiText {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string]$Pattern,
        [double]$TimeoutSec = 10,
        [switch]$Scroll
    )
    return (Find-LabUiNode -Serial $Serial -Pattern $Pattern -TimeoutSec $TimeoutSec -Scroll:$Scroll -IncludeDisabled)
}

function Invoke-LabTapNode {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)]$Node)
    Invoke-AdbShell -Serial $Serial -Command "input tap $($Node.CenterX) $($Node.CenterY)" -AllowFail | Out-Null
}

function Invoke-LabTapText {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string]$Pattern,
        [Parameter(Mandatory)][string]$Description,
        [double]$TimeoutSec = 8,
        [switch]$Scroll
    )
    $node = Find-LabUiNode -Serial $Serial -Pattern $Pattern -TimeoutSec $TimeoutSec -Scroll:$Scroll
    if (-not $node) {
        throw "Could not find UI control '$Description' (pattern '$Pattern'). Visible: $(Get-LabVisibleTexts -Serial $Serial)"
    }
    Invoke-LabTapNode -Serial $Serial -Node $node
}

# --- Bench broadcast and logcat helpers ---

function ConvertTo-LabShellQuoted {
    param([AllowEmptyString()][string]$Value)
    if ($Value -match '^[A-Za-z0-9_.:+/-]+$') { return $Value }
    return "'" + ($Value -replace "'", "'\''") + "'"
}

function Invoke-LabBench {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string]$Command,
        [hashtable]$Extras = @{}
    )
    $parts = @(
        'am', 'broadcast', '--include-stopped-packages', '-a', $script:LabBenchAction, '-n', $script:LabCarReceiver,
        '--es', 'cmd', (ConvertTo-LabShellQuoted -Value $Command)
    )
    foreach ($key in $Extras.Keys) {
        $parts += '--es'
        $parts += (ConvertTo-LabShellQuoted -Value ([string]$key))
        $parts += (ConvertTo-LabShellQuoted -Value ([string]$Extras[$key]))
    }
    $output = Invoke-AdbShell -Serial $Serial -Command ($parts -join ' ') -AllowFail
    if ($output -match '(?i)(SecurityException|Permission Denial|Error:|Exception|unknown receiver)') {
        throw "Bench broadcast '$Command' failed: $($output.Trim())"
    }
    return $output
}

function Get-LabBenchLines {
    param([Parameter(Mandatory)][string]$Serial)
    $result = Invoke-AdbCall -Arguments @('-s', $Serial, 'logcat', '-d', '-s', $script:LabBenchTag) -TimeoutSec 15
    if ($result.ExitCode -ne 0) { return @() }
    $lines = [System.Collections.Generic.List[string]]::new()
    foreach ($line in ($result.Output -split "`r?`n")) {
        if ($line -match 'BENCH ') {
            $index = $line.IndexOf('BENCH ')
            $lines.Add($line.Substring($index).Trim())
        }
    }
    return @($lines)
}

function Get-LabBenchMatchCount {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)][string]$Pattern)
    return @((Get-LabBenchLines -Serial $Serial) | Where-Object { $_ -match $Pattern }).Count
}

function Wait-LabBenchMatch {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string]$Pattern,
        [double]$TimeoutSec = 10,
        [int]$GreaterThan = 0
    )
    $until = (Get-Date).AddSeconds($TimeoutSec)
    if ($script:LabDeadline -and $script:LabDeadline -lt $until) { $until = $script:LabDeadline }
    $last = @()
    while ((Get-Date) -lt $until) {
        $lines = @(Get-LabBenchLines -Serial $Serial)
        $matched = @($lines | Where-Object { $_ -match $Pattern })
        if ($matched.Count -gt $GreaterThan) { return [string]$matched[$matched.Count - 1] }
        $last = $lines
        Start-Sleep -Milliseconds 350
    }
    $tail = (@($last | Select-Object -Last 14) -join "`n")
    throw "Timed out after ${TimeoutSec}s waiting for bench log /$Pattern/. Recent bench lines:`n$tail"
}

function Get-LabBenchTail {
    param([Parameter(Mandatory)][string]$Serial, [int]$Count = 10)
    $lines = @(Get-LabBenchLines -Serial $Serial | Select-Object -Last $Count)
    return ($lines -join "`n")
}

# --- Car / phone app orchestration ---

function Start-LabPhoneApp {
    param([Parameter(Mandatory)][string]$Serial)
    Invoke-AdbShell -Serial $Serial -Command "am force-stop $($script:LabPhonePackage); am start -n $($script:LabPhonePackage)/$($script:LabPhoneActivity)" -AllowFail | Out-Null
    $homeNode = Wait-LabUiText -Serial $Serial -Pattern '^(Connection status|Diagnostics)$' -TimeoutSec 20
    if (-not $homeNode) {
        throw "The phone app did not reach its Home screen. Visible: $(Get-LabVisibleTexts -Serial $Serial)"
    }
}

function Enable-LabPhoneTcp {
    param([Parameter(Mandatory)][string]$Serial)
    Write-LabStep 'Enabling the phone app debug TCP listener (Diagnostics)'
    $tab = Find-LabUiNode -Serial $Serial -Pattern '^Diagnostics$' -TimeoutSec 10
    if (-not $tab) { throw "The phone Diagnostics tab was not found. Visible: $(Get-LabVisibleTexts -Serial $Serial)" }
    Invoke-LabTapNode -Serial $Serial -Node $tab
    $control = Find-LabUiNode -Serial $Serial -Pattern '^(Start TCP listener|Stop TCP listener|TCP listener is running)$' -TimeoutSec 15 -Scroll -MaxScrolls 10 -IncludeDisabled
    if (-not $control) {
        throw "The phone Diagnostics screen has no TCP listener control. Visible: $(Get-LabVisibleTexts -Serial $Serial)"
    }
    if ($control.Text -eq 'Start TCP listener') {
        Invoke-LabTapNode -Serial $Serial -Node $control
        $running = Wait-LabUiText -Serial $Serial -Pattern '^(TCP listener is running|Stop TCP listener)$' -TimeoutSec 6
        if (-not $running) {
            throw "The phone did not report the TCP listener as running. Visible: $(Get-LabVisibleTexts -Serial $Serial)"
        }
    }
    $serviceUp = $false
    $until = (Get-Date).AddSeconds(6)
    while ((Get-Date) -lt $until) {
        $services = Invoke-AdbShell -Serial $Serial -Command "dumpsys activity services $($script:LabPhonePackage)" -AllowFail
        if ($services -match 'com\.bydmate\.link\.core\.LinkService') { $serviceUp = $true; break }
        Start-Sleep -Milliseconds 400
    }
    if (-not $serviceUp) {
        throw 'The phone app did not start core.LinkService; its TCP listener on 127.0.0.1:47820 is not accepting connections.'
    }
}

function Open-LabPhonePairScreen {
    param([Parameter(Mandatory)][string]$Serial)
    # The car app is started before pairing and, on a cleared install, its first-run dialogs sit on
    # the shared screen; bring the phone app back to the foreground before driving its UI.
    Invoke-AdbShell -Serial $Serial -Command "am start -n $($script:LabPhonePackage)/$($script:LabPhoneActivity)" -AllowFail | Out-Null
    $pairTab = $null
    $searchUntil = (Get-Date).AddSeconds(8)
    while (-not $pairTab -and (Get-Date) -lt $searchUntil) {
        # Home also carries a 'Pair' button inside its scroll viewport, clipped to a sliver at the
        # viewport edge; the bottom-navigation tab is the lowest visible 'Pair' label.
        $pairNodes = @(Get-LabUiNodes -Serial $Serial |
            Where-Object { $_.Visible -and $_.Enabled -and $_.Text -eq 'Pair' } |
            Sort-Object CenterY -Descending)
        if ($pairNodes.Count -gt 0) { $pairTab = $pairNodes[0]; break }
        Start-Sleep -Milliseconds 350
    }
    if ($pairTab) {
        Invoke-LabTapNode -Serial $Serial -Node $pairTab
    } else {
        Invoke-AdbShell -Serial $Serial -Command "am start -n $($script:LabPhonePackage)/$($script:LabPhoneActivity) --ez com.bydmate.link.extra.OPEN_PAIR true" -AllowFail | Out-Null
    }
    $until = (Get-Date).AddSeconds(10)
    if ($script:LabDeadline -and $script:LabDeadline -lt $until) { $until = $script:LabDeadline }
    while ((Get-Date) -lt $until) {
        $nodes = @(Get-LabUiNodes -Serial $Serial)
        foreach ($node in $nodes) {
            if (-not $node.Visible) { continue }
            if ($node.Text -match '(?i)^(Pair with car|Paired with .*|Allow nearby devices|Pairing)$') { return }
        }
        Start-Sleep -Milliseconds 300
    }
    throw "The phone app did not show its Pair screen. Visible: $(Get-LabVisibleTexts -Serial $Serial)"
}

function Start-LabCar {
    param([Parameter(Mandatory)][string]$Serial)
    Write-LabStep 'Arming bench mode, starting the car debug app and enabling the bench receiver'
    # The app reads bench mode at process start, and the broadcast itself starts a process.
    Invoke-LabBench -Serial $Serial -Command 'bench-arm' | Out-Null
    $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH armed=true' -TimeoutSec 12
    Invoke-AdbShell -Serial $Serial -Command "am force-stop $($script:LabCarPackage); am start -n $($script:LabCarActivity)" -AllowFail | Out-Null
    Start-Sleep -Milliseconds 700
    Invoke-LabBench -Serial $Serial -Command 'tcp-on' | Out-Null
    try {
        $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH tcp active=true' -TimeoutSec 12
    } catch {
        Invoke-LabBench -Serial $Serial -Command 'tcp-on' | Out-Null
        $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH tcp active=true' -TimeoutSec 12
    }
    Invoke-LabBench -Serial $Serial -Command 'reset' | Out-Null
    $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH reset$' -TimeoutSec 8
    $script:LabCarStarted = $true
}

function Set-LabCarPrefs {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)][hashtable]$Values)
    $builder = [System.Text.StringBuilder]::new()
    [void]$builder.AppendLine("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>")
    [void]$builder.AppendLine('<map>')
    foreach ($key in $Values.Keys) {
        $value = [string]$Values[$key]
        if ($value -eq 'true' -or $value -eq 'false') {
            [void]$builder.AppendLine("    <boolean name=`"$key`" value=`"$value`" />")
        } elseif ($Values[$key] -is [int]) {
            [void]$builder.AppendLine("    <int name=`"$key`" value=`"$value`" />")
        } else {
            [void]$builder.AppendLine("    <string name=`"$key`">$value</string>")
        }
    }
    [void]$builder.AppendLine('</map>')
    $tempDir = Join-Path $script:LabRoot '.opencode/temp/bench-lab'
    New-Item -ItemType Directory -Force -Path $tempDir | Out-Null
    $local = Join-Path $tempDir 'voice.xml'
    Set-Content -LiteralPath $local -Value $builder.ToString() -Encoding utf8
    $remote = '/data/local/tmp/bydmate-bench-voice.xml'
    $push = Invoke-AdbCall -Arguments @('-s', $Serial, 'push', $local, $remote) -TimeoutSec 30
    if ($push.ExitCode -ne 0) { throw "adb push for the bench voice prefs failed: $($push.Output)" }
    $command = "run-as $($script:LabCarPackage) sh -c 'mkdir -p shared_prefs && cat $remote > shared_prefs/voice.xml && rm -f $remote'"
    $output = Invoke-AdbShell -Serial $Serial -Command $command -AllowFail
    if ($output -match '(?i)(Error|Exception|Permission Denial|not debuggable)') {
        throw "Writing the bench voice prefs failed: $($output.Trim())"
    }
    $readBack = Invoke-AdbShell -Serial $Serial -Command "run-as $($script:LabCarPackage) cat shared_prefs/voice.xml" -AllowFail
    if ($readBack -notmatch '<map>') { throw 'Writing the bench voice prefs failed: voice.xml could not be read back.' }
}

<#
Puts the phone app into pairing mode and waits until it asks for the car to start pairing.
Taps 'Try again' on a failed pairing card or 'Pair with car' on the idle card, so it also
re-arms the phone between pairing attempts. Throws when the phone never shows the waiting
state.
#>
function Enter-LabPhonePairingMode {
    param([Parameter(Mandatory)][string]$Serial)
    if (Wait-LabUiText -Serial $Serial -Pattern '^Start pairing on the car$' -TimeoutSec 1) { return }
    $button = Find-LabUiNode -Serial $Serial -Pattern '^(Pair with car|Try again)$' -TimeoutSec 6 -Scroll
    if (-not $button) {
        throw "The phone Pair screen has no 'Pair with car' or 'Try again' button. Visible: $(Get-LabVisibleTexts -Serial $Serial)"
    }
    Invoke-LabTapNode -Serial $Serial -Node $button
    $waiting = Wait-LabUiText -Serial $Serial -Pattern '^Start pairing on the car$' -TimeoutSec 10
    if (-not $waiting) {
        throw "The phone did not enter pairing mode. Visible: $(Get-LabVisibleTexts -Serial $Serial)"
    }
}

<#
Asks the car to pair over the synthetic TCP target and waits for the pairing code display.

Retries once when the first handshake produces no code: the car gives up waiting for the
phone's pair_commit after PAIR_STEP_TIMEOUT_MS (10 s, protocol Limits) which an emulator
stall can exceed without either app being wrong. The retry resets the car prompt and
re-arms phone pairing mode; a second failure is thrown to the scenario as a real failure.
Returns the `BENCH pair_state ShowCode ...` log line.
#>
function Start-LabCarPairing {
    param([Parameter(Mandatory)][string]$Serial)
    $showCodePattern = 'BENCH pair_state ShowCode code="\d{3} ?\d{3}"'
    $attempts = 2
    for ($attempt = 1; $attempt -le $attempts; $attempt++) {
        if ($attempt -gt 1) {
            Write-LabWarn "The pairing code did not appear; retrying the pairing handshake (attempt $attempt of $attempts)"
            Invoke-LabBench -Serial $Serial -Command 'pair-reset' | Out-Null
            Enter-LabPhonePairingMode -Serial $Serial
        }
        Invoke-LabBench -Serial $Serial -Command 'pair-list' | Out-Null
        $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH pair_list tcp=true' -TimeoutSec 6
        $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH pair_list_item .*transport=tcp' -TimeoutSec 6
        $showCodeBefore = Get-LabBenchMatchCount -Serial $Serial -Pattern $showCodePattern
        Invoke-LabBench -Serial $Serial -Command 'pair-start' | Out-Null
        try {
            return (Wait-LabBenchMatch -Serial $Serial -Pattern $showCodePattern -TimeoutSec 12 -GreaterThan $showCodeBefore)
        } catch {
            if ($attempt -ge $attempts) { throw }
        }
    }
}

function Connect-LabPairedLink {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline,
        [ValidateSet('car', 'phone')][string]$First = 'car'
    )
    if (-not $script:LabCarStarted) { Start-LabCar -Serial $Serial }

    Write-LabStep 'Simulating the car on and driving (bench signals)'
    Invoke-LabBench -Serial $Serial -Command 'signals' -Extras @{ power = '2'; gear = '4'; speed = '50'; belt = '1' } | Out-Null
    $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH signals power=2' -TimeoutSec 8
    Start-Sleep -Milliseconds 400

    Write-LabStep 'Putting the phone app into pairing mode'
    Open-LabPhonePairScreen -Serial $Serial
    Enter-LabPhonePairingMode -Serial $Serial

    Write-LabStep 'Verifying the synthetic TCP pairing target and starting pairing on the car'
    $showCode = Start-LabCarPairing -Serial $Serial
    Write-LabInfo "Car pairing state: $showCode"

    $codesMatch = Wait-LabUiText -Serial $Serial -Pattern '^Codes match$' -TimeoutSec 12 -Scroll
    if (-not $codesMatch) {
        throw "The phone did not show its pairing code and the 'Codes match' button. Visible: $(Get-LabVisibleTexts -Serial $Serial)"
    }

    if ($First -eq 'car') {
        Write-LabStep 'Confirming on the car first, then on the phone'
        Invoke-LabBench -Serial $Serial -Command 'pair-confirm' | Out-Null
        $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH pair_confirm sent' -TimeoutSec 6
        Invoke-LabTapText -Serial $Serial -Pattern '^Codes match$' -Description 'phone Codes match button' -Scroll -TimeoutSec 8
    } else {
        Write-LabStep 'Confirming on the phone first, then on the car'
        Invoke-LabTapText -Serial $Serial -Pattern '^Codes match$' -Description 'phone Codes match button' -Scroll -TimeoutSec 8
        $null = Wait-LabUiText -Serial $Serial -Pattern 'Waiting for confirmation from the car' -TimeoutSec 5
        Invoke-LabBench -Serial $Serial -Command 'pair-confirm' | Out-Null
        $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH pair_confirm sent' -TimeoutSec 6
    }

    $connected = $null
    try {
        $connected = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH link_state Connected' -TimeoutSec 20
    } catch {
        throw "The link did not reach Connected after pairing. $($_.Exception.Message)"
    }
    Write-LabInfo "Link connected: $connected"
    return "link Connected ($connected)"
}

function Reset-LabDevice {
    param([Parameter(Mandatory)][string]$Serial)
    Ensure-LabAppsInstalled -Serial $Serial
    $script:LabCarStarted = $false
    Invoke-AdbShell -Serial $Serial -Command "am force-stop $($script:LabCarPackage); am force-stop $($script:LabPhonePackage)" -AllowFail | Out-Null
    Invoke-AdbShell -Serial $Serial -Command "pm clear $($script:LabCarPackage); pm clear $($script:LabPhonePackage)" -AllowFail | Out-Null
    Configure-LabDevice -Serial $Serial
    # "Speak replies aloud" defaults to off after a clear, and the incoming-call announcement is
    # only spoken with it on (SpeechSink returns no queue otherwise).
    Set-LabCarPrefs -Serial $Serial -Values @{ 'tts_enabled' = 'true' }
    Invoke-AdbCall -Arguments @('-s', $Serial, 'logcat', '-c') -TimeoutSec 15 | Out-Null
    Start-LabPhoneApp -Serial $Serial
    Enable-LabPhoneTcp -Serial $Serial
}

# --- Interruptions and health checks ---

# Kills one app process the way Android does under memory pressure: no force-stop, so alarms,
# sticky services and stored state stay as they would in the car.
function Stop-LabProcess {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)][string]$Package)
    $before = (Invoke-AdbShell -Serial $Serial -Command "pidof $Package" -AllowFail).Trim()
    if (-not $before) { throw "$Package is not running, so it can't be killed." }
    Invoke-AdbShell -Serial $Serial -Command "run-as $Package kill -9 $before" -AllowFail | Out-Null
    Start-Sleep -Milliseconds 800
    $after = (Invoke-AdbShell -Serial $Serial -Command "pidof $Package" -AllowFail).Trim()
    if ($after -eq $before) { throw "$Package survived kill -9 (pid $before)." }
}

function Assert-LabNoCrash {
    param([Parameter(Mandatory)][string]$Serial)
    $result = Invoke-AdbCall -Arguments @('-s', $Serial, 'logcat', '-d', '-b', 'crash') -TimeoutSec 15
    $lines = @($result.Output -split "`r?`n")
    $hits = @($lines | Where-Object { $_ -match "Process: ($([regex]::Escape($script:LabCarPackage))|$([regex]::Escape($script:LabPhonePackage)))" })
    if ($hits.Count -gt 0) { throw "An app crashed: $(($lines | Select-Object -Last 12) -join ' || ')" }
}

# The bench lines logged after the first $Baseline ones.
function Get-LabBenchLinesSince {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)][int]$Baseline)
    return @((Get-LabBenchLines -Serial $Serial) | Select-Object -Skip $Baseline)
}

# --- Command runner ---

function Resolve-LabScenarioName {
    param([string]$Requested)
    if (-not $Requested) { return $null }
    return ($script:LabScenarios.Keys | Where-Object { $_ -ieq $Requested } | Select-Object -First 1)
}

function Invoke-LabScenarioRun {
    param([Parameter(Mandatory)][string]$Name, [Parameter(Mandatory)][string]$DeviceSerial)
    $isMessageScenario = $Name -like 'msg-*'
    $timeout = if ($isMessageScenario -or $Name -eq 'drive') { $script:LabMessageTimeoutSec } elseif ($Name -eq 'pair-repeat') { 7200 } else { 120 }
    if ($env:LAB_SCENARIO_TIMEOUT_S) {
        $parsed = 0
        if ([int]::TryParse($env:LAB_SCENARIO_TIMEOUT_S, [ref]$parsed) -and $parsed -gt 0) { $timeout = $parsed }
    }
    $deadline = (Get-Date).AddSeconds($timeout)
    $script:LabDeadline = $deadline
    $stopwatch = [System.Diagnostics.Stopwatch]::StartNew()
    Write-LabStep "Scenario $Name (device $DeviceSerial, deadline ${timeout}s)"
    $passed = $false
    $message = ''
    $failureRecord = $null
    try {
        Reset-LabDevice -Serial $DeviceSerial
        if ($isMessageScenario) { . (Join-Path $PSScriptRoot 'messages.ps1') }
        . (Join-Path $PSScriptRoot "scenarios/$Name.ps1")
        $message = [string](Invoke-LabScenario -Serial $DeviceSerial -Deadline $deadline)
        $passed = $true
    } catch {
        $message = $_.Exception.Message
        $failureRecord = $_
    } finally {
        $script:LabDeadline = $null
        if ($isMessageScenario -and (Get-Command Reset-LabMessages -ErrorAction SilentlyContinue)) {
            try { Reset-LabMessages -Serial $DeviceSerial -Scenario $Name -IsFailed:(-not $passed) } catch { Write-LabWarn $_.Exception.Message }
        }
        try {
            Invoke-AdbShell -Serial $DeviceSerial -Command "am force-stop $($script:LabCarPackage); am force-stop $($script:LabPhonePackage)" -AllowFail | Out-Null
        } catch { }
    }
    $elapsed = [Math]::Round($stopwatch.Elapsed.TotalSeconds, 1)
    if ($passed) {
        Write-Host ("PASS: {0} ({1}s) - {2}" -f $Name, $elapsed, $message) -ForegroundColor Green
    } else {
        Write-Host ("FAIL: {0} ({1}s) - {2}" -f $Name, $elapsed, $message) -ForegroundColor Red
        if ($env:LAB_DEBUG -and $failureRecord) { Write-Host ($failureRecord | Out-String) }
    }
    return [pscustomobject]@{ Name = $Name; Passed = $passed; Seconds = $elapsed; Message = $message }
}

function Invoke-LabRunAll {
    $deviceSerial = Resolve-LabSerial -Requested $Serial
    $results = [System.Collections.Generic.List[object]]::new()
    foreach ($name in $script:LabScenarios.Keys) {
        $results.Add((Invoke-LabScenarioRun -Name $name -DeviceSerial $deviceSerial))
    }
    Write-Host ''
    Write-Host '==> Bench lab summary'
    $unexpected = 0
    foreach ($result in $results) {
        if ($result.Passed) {
            Write-LabInfo ("{0,-16} PASS ({1}s)" -f $result.Name, $result.Seconds)
        } elseif ($script:LabExpectedFailures.Contains($result.Name)) {
            Write-LabInfo ("{0,-16} FAIL (expected until {1}) ({2}s)" -f $result.Name, $script:LabExpectedFailures[$result.Name], $result.Seconds)
        } else {
            Write-LabInfo ("{0,-16} FAIL (unexpected) - {1}" -f $result.Name, $result.Message)
            $unexpected++
        }
    }
    if ($unexpected -gt 0) {
        Write-Host "FAILED: $unexpected unexpected scenario failure(s)." -ForegroundColor Red
        return 1
    }
    if ($script:LabExpectedFailures.Count -gt 0) {
        Write-Host 'All non-expected scenarios passed.' -ForegroundColor Green
    } else {
        Write-Host 'All scenarios passed.' -ForegroundColor Green
    }
    return 0
}

function Show-LabStatus {
    $states = @()
    $devices = Invoke-AdbCall -Arguments @('devices') -TimeoutSec 15
    Write-Host '== adb devices =='
    foreach ($line in ($devices.Output -split "`r?`n")) {
        if ($line -match '^(\S+)\s+(device|offline|unauthorized)') {
            $states += $Matches[1]
            Write-LabInfo "$($Matches[1]) $($Matches[2])"
        }
    }
    if ($states.Count -eq 0) { Write-LabInfo 'none' }
    Write-Host '== APKs =='
    foreach ($pair in @(@('car', { Resolve-LabCarApk }), @('phone', { Resolve-LabPhoneApk }))) {
        try {
            Write-LabInfo ("{0,-5} {1}" -f $pair[0], (& $pair[1]))
        } catch {
            Write-LabWarn ("{0,-5} {1}" -f $pair[0], $_.Exception.Message)
        }
    }
    if ($states.Count -gt 0) {
        Write-Host '== packages =='
        try {
            $deviceSerial = Resolve-LabSerial -Requested $Serial
            Write-LabInfo "device $deviceSerial"
            foreach ($package in @($script:LabCarPackage, $script:LabPhonePackage)) {
                $installed = Test-LabPackageInstalled -Serial $deviceSerial -Package $package
                Write-LabInfo ("{0,-24} installed={1}" -f $package, $installed)
            }
        } catch {
            Write-LabWarn $_.Exception.Message
        }
    }
    if ($script:LabExpectedFailures.Count -gt 0) {
        Write-Host '== expected failures (until the named unit lands) =='
        foreach ($name in $script:LabExpectedFailures.Keys) {
            Write-LabInfo ("{0,-16} {1}" -f $name, $script:LabExpectedFailures[$name])
        }
    }
}

function Show-LabUsage {
    Write-Host @'
BYDMate Assistant v3 bench lab (W-01), one Android emulator.

Usage:
  pwsh scripts/lab/lab.ps1 <command> [scenario] [-Serial <adb serial>]

Commands:
  install          Install both debug APKs and prepare the emulator (permissions, listener access).
  run <scenario>   Reset to a clean bench, run one scenario. Prints PASS or FAIL and exits 0 or 1.
  all              Run all scenarios and print a summary.
  list             List the scenarios and what each one checks.
  status           Show adb devices, APK paths and installed packages.
  help             Show this help.

Release check (separate helper):
  pwsh scripts/lab/verify-release.ps1 [-ApkPath <release.apk>]
      Scans classes*.dex in the release APK for Lcom/bydmate/app/bench/ and fails if found.

Environment overrides:
  LAB_SERIAL                 Emulator serial (default: -Serial, else the single online emulator;
                             any device that isn't an emulator is refused)
  LAB_CAR_APK                Car debug APK (default: newest app/build/outputs/apk/debug/*.apk)
  LAB_PHONE_APK              Phone companion debug APK (default: sibling project's debug APK)
  LAB_SCENARIO_TIMEOUT_S     Per-scenario deadline in seconds (default 120, msg-* and drive 300, pair-repeat 7200)
  LAB_PAIR_COUNT             Rounds of pair-repeat (default 5)
  LAB_OUTPUT_DIR             Screenshots, logs and the sender app of the message scenarios
                             (default .opencode/temp/bench-lab)
  LAB_REINSTALL              Set to 1 to reinstall both APKs on every reset
  LAB_DEBUG                  Set to 1 to print the failure stack trace
  ANDROID_HOME / ANDROID_SDK_ROOT   Android SDK root (else adb from PATH)

Scenario scripts live in scripts/lab/scenarios/. See scripts/lab/README.md for prerequisites,
the bench broadcast contract and the scenario list.
'@
}

$exitCode = 0
try {
    switch ($Command.ToLowerInvariant()) {
        'install' {
            $deviceSerial = Resolve-LabSerial -Requested $Serial
            Install-LabApps -Serial $deviceSerial
            Configure-LabDevice -Serial $deviceSerial
            Write-Host "Done: both apps installed on $deviceSerial" -ForegroundColor Green
        }
        'run' {
            $name = Resolve-LabScenarioName -Requested $Scenario
            if (-not $name) {
                Write-Host "Unknown or missing scenario '$Scenario'. Available: $($script:LabScenarios.Keys -join ', ')" -ForegroundColor Red
                $exitCode = 2
            } else {
                $deviceSerial = Resolve-LabSerial -Requested $Serial
                $result = Invoke-LabScenarioRun -Name $name -DeviceSerial $deviceSerial
                $exitCode = if ($result.Passed) { 0 } else { 1 }
            }
        }
        'all' {
            $exitCode = Invoke-LabRunAll
        }
        'list' {
            foreach ($key in $script:LabScenarios.Keys) {
                $expected = if ($script:LabExpectedFailures.Contains($key)) { " (expected FAIL until $($script:LabExpectedFailures[$key]))" } else { '' }
                Write-Host ("  {0,-16} {1}{2}" -f $key, $script:LabScenarios[$key], $expected)
            }
        }
        'status' {
            Show-LabStatus
        }
        'help' {
            Show-LabUsage
        }
        default {
            Write-Host "Unknown command '$Command'." -ForegroundColor Red
            Show-LabUsage
            $exitCode = 2
        }
    }
} catch {
    Write-Host "ERROR: $($_.Exception.Message)" -ForegroundColor Red
    if ($env:LAB_DEBUG) { Write-Host ($_ | Out-String) }
    $exitCode = 1
}
exit $exitCode
