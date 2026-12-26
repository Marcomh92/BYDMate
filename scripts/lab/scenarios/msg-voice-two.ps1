# Scenario msg-voice-two: two voice messages of one sender. Both recordings are played in order, each as
# a read-out part of its own, and "Reply?" is asked once, after the last one.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-voice-two' -VoiceNotes -Prefs @{ assistant_messages_strip_sec = 60 }
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Media voice -Seconds 3
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Media voice -Seconds 6
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Shall I read it\?'
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $lengths = foreach ($part in 1, 2) {
        $playing = Wait-LabNext -Serial $Serial -Pattern 'BENCH recording msg=' -TimeoutSec 40 -Forbid 'text=Reply'
        if ($playing -notmatch 'durationMs=(\d+) .*failed=false') { throw "Recording $part was not decoded: $playing" }
        [int]$Matches[1]
        if ($part -eq 1) { Save-LabScreenshot -Serial $Serial -Name '1-first' }
        $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH recording_end' -Forbid 'text=Reply'
    }
    if ([Math]::Abs($lengths[0] - 3000) -gt 500 -or [Math]::Abs($lengths[1] - 6000) -gt 500) {
        throw "Wrong recordings or wrong order (3 s, then 6 s expected): $($lengths -join ', ') ms"
    }
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?' -Forbid 'BENCH recording msg='
    Assert-LabNoCrash -Serial $Serial
    return "both recordings in order ($($lengths -join ', ') ms), then Reply? once"
}
