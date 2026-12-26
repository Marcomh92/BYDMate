# Helpers of the msg-* scenarios, dot-sourced by lab.ps1: the message sender app, an ordered walk
# through the bench log, screenshots and the head unit's screen size.

Set-StrictMode -Version Latest

$script:LabSenderPackage = 'com.whatsapp'
$script:LabSenderReceiver = 'com.whatsapp/.LabSender'
$script:LabOutputDir = if ($env:LAB_OUTPUT_DIR) { $env:LAB_OUTPUT_DIR } else { Join-Path $script:LabRoot '.opencode/temp/bench-lab' }
$script:LabCursor = 0
$script:LabScenarioName = ''

# --- Sender app ---

# The sender takes the package name of WhatsApp, so an installed copy that isn't the lab's own
# means that this is not a lab emulator.
function Install-LabSender {
    param([Parameter(Mandatory)][string]$Serial)
    Assert-LabEmulator -Serial $Serial
    $installed = Invoke-AdbShell -Serial $Serial -Command "dumpsys package $($script:LabSenderPackage) | grep versionName" -AllowFail
    if ($installed -match 'versionName=(\S+)' -and $Matches[1] -ne 'lab') {
        throw "A real $($script:LabSenderPackage) is installed on $Serial. The lab doesn't replace it."
    }
    New-Item -ItemType Directory -Force -Path $script:LabOutputDir | Out-Null
    $apk = Join-Path $script:LabOutputDir 'lab-sender.apk'
    $newestSource = (Get-ChildItem (Join-Path $PSScriptRoot 'sender') -Recurse -File | Sort-Object LastWriteTimeUtc | Select-Object -Last 1).LastWriteTimeUtc
    $isStale = -not (Test-Path -LiteralPath $apk) -or (Get-Item -LiteralPath $apk).LastWriteTimeUtc -lt $newestSource
    if ($isStale) {
        Write-LabStep 'Building the lab message sender'
        $null = & (Join-Path $PSScriptRoot 'sender/build.ps1') -OutputDir $script:LabOutputDir
    }
    if ($isStale -or $installed -notmatch 'versionName=lab') {
        Install-LabApk -Serial $Serial -ApkPath $apk -Package $script:LabSenderPackage -Label 'lab message sender'
    }
    Invoke-AdbShell -Serial $Serial -Command "pm grant $($script:LabSenderPackage) android.permission.POST_NOTIFICATIONS" | Out-Null
}

function Invoke-LabSender {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)][hashtable]$Extras)
    $parts = @('am', 'broadcast', '--include-stopped-packages', '-n', $script:LabSenderReceiver)
    foreach ($key in $Extras.Keys) {
        $parts += @('--es', $key, (ConvertTo-LabShellQuoted -Value ([string]$Extras[$key])))
    }
    $output = Invoke-AdbShell -Serial $Serial -Command ($parts -join ' ')
    if ($output -match '(?i)(Exception|Permission Denial|Error:)') { throw "Lab sender failed: $output" }
}

function Get-LabSenderLines {
    param([Parameter(Mandatory)][string]$Serial)
    $result = Invoke-AdbCall -Arguments @('-s', $Serial, 'logcat', '-d', '-s', 'LabSender') -TimeoutSec 15
    return @($result.Output -split "`r?`n" | Where-Object { $_ -match 'LAB ' } | ForEach-Object { $_.Substring($_.IndexOf('LAB ')).Trim() })
}

function Wait-LabSender {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)][string]$Pattern, [double]$TimeoutSec = 15, [int]$Count = 1)
    $until = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $until) {
        $hits = @(Get-LabSenderLines -Serial $Serial | Where-Object { $_ -match $Pattern })
        if ($hits.Count -ge $Count) { return [string]$hits[-1] }
        Start-Sleep -Milliseconds 300
    }
    throw "Timed out after ${TimeoutSec}s waiting for the sender log /$Pattern/. Sender: $((Get-LabSenderLines -Serial $Serial) -join ' || ')"
}

<#
Posts one message as a WhatsApp-like MessagingStyle notification and waits until it is posted.
-Media photo adds a picture; -Media voice stores -Files recordings of -Seconds first.
#>
function Send-LabMessage {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string]$Chat,
        [Parameter(Mandatory)][string]$Sender,
        [string]$Text = '',
        [string]$Group = '',
        [ValidateSet('', 'photo', 'voice')][string]$Media = '',
        [int]$Seconds = 3,
        [int]$Files = 1
    )
    $extras = @{ cmd = 'post'; chat = $Chat; sender = $Sender }
    if ($Text) { $extras.text = $Text }
    if ($Group) { $extras.group = $Group }
    if ($Media) { $extras.media = $Media }
    if ($Media -eq 'voice') { $extras.seconds = "$Seconds"; $extras.files = "$Files" }
    $before = @(Get-LabSenderLines -Serial $Serial | Where-Object { $_ -match "LAB posted chat=$Chat " }).Count
    Invoke-LabSender -Serial $Serial -Extras $extras
    $null = Wait-LabSender -Serial $Serial -Pattern "LAB posted chat=$Chat " -Count ($before + 1)
}

# --- Bench log, read in order ---

# Forgets everything logged so far, so that the next Wait-LabNext only sees new lines.
function Skip-LabLog {
    param([Parameter(Mandatory)][string]$Serial)
    $script:LabCursor = @(Get-LabBenchLines -Serial $Serial).Count
}

<#
Waits for the next bench line that matches -Pattern after the last one found, and moves on to it.
-Forbid fails when a line matching it comes first. -Peek doesn't move on.
#>
function Wait-LabNext {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string]$Pattern,
        [double]$TimeoutSec = 20,
        [string]$Forbid = '',
        [switch]$Peek
    )
    $until = (Get-Date).AddSeconds($TimeoutSec)
    if ($script:LabDeadline -and $script:LabDeadline -lt $until) { $until = $script:LabDeadline }
    while ($true) {
        $lines = @(Get-LabBenchLines -Serial $Serial)
        for ($i = $script:LabCursor; $i -lt $lines.Count; $i++) {
            if ($lines[$i] -match $Pattern) {
                if (-not $Peek) {
                    $script:LabCursor = $i + 1
                    Write-LabInfo $lines[$i].Substring(0, [Math]::Min(170, $lines[$i].Length))
                }
                return [string]$lines[$i]
            }
            if ($Forbid -and $lines[$i] -match $Forbid) {
                throw "Came before /$Pattern/, but must not: $($lines[$i])"
            }
        }
        if ((Get-Date) -ge $until) { break }
        Start-Sleep -Milliseconds 300
    }
    $tail = @($lines | Select-Object -Skip $script:LabCursor | Select-Object -Last 14) -join "`n"
    throw "Timed out after ${TimeoutSec}s waiting for /$Pattern/. Bench lines since the last match:`n$tail"
}

# Fails when a line matching -Pattern appears within -Seconds from now or since the last match.
function Assert-LabQuiet {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)][string]$Pattern, [double]$Seconds = 5)
    Start-Sleep -Seconds $Seconds
    $hits = @(Get-LabBenchLinesSince -Serial $Serial -Baseline $script:LabCursor | Where-Object { $_ -match $Pattern })
    if ($hits.Count -gt 0) { throw "Must not happen here: $($hits -join ' || ')" }
}

# Queues what the driver says next; it is heard as soon as the microphone is open.
function Invoke-LabSay {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)][string]$Text)
    Invoke-LabBench -Serial $Serial -Command 'say' -Extras @{ text = $Text } | Out-Null
}

# Queues the scripted model's next answer.
function Set-LabModelReply {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [string]$Text = '',
        [string]$Tool = '',
        [string]$ToolArgs = '{}',
        [int]$DelayMs = 0
    )
    $extras = @{ delayMs = "$DelayMs" }
    if ($Tool) { $extras.tool = $Tool; $extras.args = $ToolArgs } else { $extras.text = $Text }
    Invoke-LabBench -Serial $Serial -Command 'llm-reply' -Extras $extras | Out-Null
}

# --- Screen ---

# Saves a screenshot as <scenario>-<name>.png in the output directory.
function Save-LabScreenshot {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)][string]$Name)
    New-Item -ItemType Directory -Force -Path $script:LabOutputDir | Out-Null
    $local = Join-Path $script:LabOutputDir "$($script:LabScenarioName)-$Name.png"
    Invoke-AdbShell -Serial $Serial -Command 'screencap -p /sdcard/lab_shot.png' | Out-Null
    $pull = Invoke-AdbCall -Arguments @('-s', $Serial, 'pull', '/sdcard/lab_shot.png', $local) -TimeoutSec 20
    if ($pull.ExitCode -ne 0) { throw "Screenshot failed: $($pull.Output)" }
    Write-LabInfo "Screenshot: $local"
}

# Texts now on the screen, overlays included.
function Get-LabScreenText {
    param([Parameter(Mandatory)][string]$Serial)
    return (@(Get-LabUiNodes -Serial $Serial -AllWindows | Where-Object Visible | ForEach-Object { if ($_.Text) { $_.Text } else { $_.Desc } } | Select-Object -Unique) -join ' | ')
}

function Invoke-LabTapOverlay {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)][string]$Pattern)
    $node = Find-LabUiNode -Serial $Serial -Pattern $Pattern -TimeoutSec 10 -AllWindows
    if (-not $node) { throw "No '$Pattern' on the screen: $(Get-LabScreenText -Serial $Serial)" }
    Invoke-LabTapNode -Serial $Serial -Node $node
}

# --- Setup and cleanup ---

# Allows the voice notes folder in the phone app the way the owner does: Setup, folder picker.
function Grant-LabVoiceNotes {
    param([Parameter(Mandatory)][string]$Serial)
    Write-LabStep 'Allowing the WhatsApp voice notes folder in the phone app'
    Invoke-AdbShell -Serial $Serial -Command "am start -n $($script:LabPhonePackage)/$($script:LabPhoneActivity)" -AllowFail | Out-Null
    Invoke-LabTapText -Serial $Serial -Pattern '^Setup$' -Description 'phone Setup tab'
    Invoke-LabTapText -Serial $Serial -Pattern '^Fix: Voice messages$' -Description 'Voice messages item' -Scroll -TimeoutSec 25
    Invoke-LabTapText -Serial $Serial -Pattern '(?i)^use this folder$' -Description 'folder picker' -TimeoutSec 15
    Invoke-LabTapText -Serial $Serial -Pattern '(?i)^allow$' -Description 'folder permission' -TimeoutSec 10
    $done = Find-LabUiNode -Serial $Serial -Pattern '^Remove access: Voice messages$' -TimeoutSec 15 -Scroll
    if (-not $done) { throw "The phone app doesn't show the folder as allowed. Visible: $(Get-LabVisibleTexts -Serial $Serial)" }
}

<#
Starts from two fresh apps: installs the sender, writes -Prefs, pairs, starts the scripted model
and switches to a head unit's screen. -BeforeLink runs after the start of the phone app and
before pairing.
#>
function Connect-LabMessages {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline,
        [Parameter(Mandatory)][string]$Scenario,
        [hashtable]$Prefs = @{},
        [switch]$VoiceNotes,
        [scriptblock]$BeforeLink
    )
    $script:LabScenarioName = $Scenario
    Invoke-AdbCall -Arguments @('-s', $Serial, 'logcat', '-G', '16M') -TimeoutSec 15 | Out-Null
    Install-LabSender -Serial $Serial
    Invoke-LabSender -Serial $Serial -Extras @{ cmd = 'clear' }
    $null = Wait-LabSender -Serial $Serial -Pattern 'LAB cleared'
    # Unread SMS and missed calls of other scenarios would join in as earlier messages.
    Invoke-AdbShell -Serial $Serial -Command 'am force-stop com.google.android.apps.messaging; am force-stop com.google.android.dialer' -AllowFail | Out-Null
    $values = @{
        voice_enabled  = 'true'
        tts_enabled    = 'true'
        voice_language = 'en'
    }
    foreach ($key in $Prefs.Keys) { $values[$key] = $Prefs[$key] }
    Set-LabCarPrefs -Serial $Serial -Values $values
    Invoke-AdbShell -Serial $Serial -Command "pm grant $($script:LabCarPackage) android.permission.RECORD_AUDIO" | Out-Null
    if ($VoiceNotes) { Grant-LabVoiceNotes -Serial $Serial }
    if ($BeforeLink) { & $BeforeLink }
    $null = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First car
    Invoke-LabBench -Serial $Serial -Command 'llm-on' | Out-Null
    $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH llm enabled' -TimeoutSec 10
    # The strip and the card are laid out for the head unit, not for a phone in portrait.
    Invoke-AdbShell -Serial $Serial -Command 'input keyevent KEYCODE_HOME; wm size 1920x1080; wm density 240' | Out-Null
    Start-Sleep -Seconds 2
    # Counted from the start: a summary strip may already be there.
    $script:LabCursor = 0
}

# The spoken steps of a saved log with the milliseconds since the line before, for the pauses a driver hears.
function Get-LabTimeline {
    param([Parameter(Mandatory)][string]$LogPath)
    $previous = $null
    foreach ($line in Get-Content -LiteralPath $LogPath) {
        if ($line -notmatch '^\d\d-\d\d (\d\d:\d\d:\d\d\.\d{3}).*?BENCH ((strip|card|listening|heard|speech|speech_end|recording|recording_end|llm_request) .*)$') { continue }
        $text = $Matches[2].Substring(0, [Math]::Min(120, $Matches[2].Length))
        $at = [timespan]::Parse($Matches[1], [cultureinfo]::InvariantCulture)
        $gap = if ($null -eq $previous) { 0 } else { [int]($at - $previous).TotalMilliseconds }
        $previous = $at
        '{0,7} ms  {1}' -f $gap, $text
    }
}

# Restores the phone screen, saves the log and takes the sender's notifications away.
function Reset-LabMessages {
    param([Parameter(Mandatory)][string]$Serial, [Parameter(Mandatory)][string]$Scenario, [switch]$IsFailed)
    if ($IsFailed -and $script:LabScenarioName) { Save-LabScreenshot -Serial $Serial -Name 'failed' }
    New-Item -ItemType Directory -Force -Path $script:LabOutputDir | Out-Null
    $log = Invoke-AdbCall -Arguments @('-s', $Serial, 'logcat', '-d', '-v', 'time') -TimeoutSec 60
    $logPath = Join-Path $script:LabOutputDir "$Scenario.log"
    Set-Content -LiteralPath $logPath -Value $log.Output -Encoding utf8
    Get-LabTimeline -LogPath $logPath | Set-Content -LiteralPath (Join-Path $script:LabOutputDir "$Scenario-times.txt") -Encoding utf8
    Invoke-AdbShell -Serial $Serial -Command 'wm size reset; wm density reset' | Out-Null
    Invoke-LabSender -Serial $Serial -Extras @{ cmd = 'clear' }
}
