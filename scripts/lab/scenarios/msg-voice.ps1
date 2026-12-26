# Scenario msg-voice: a WhatsApp voice message. The phone app finds its recording in the voice notes
# folder, the car fetches, decodes and plays it, and then asks "Reply?".

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-voice' -VoiceNotes
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Media voice -Seconds 4
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Shall I read it\?'
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Anna sent a voice message'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH card shown kind=message' -Peek
    $playing = Wait-LabNext -Serial $Serial -Pattern 'BENCH recording msg=' -Forbid 'text=Reply'
    Save-LabScreenshot -Serial $Serial -Name '1-playing'
    if ($playing -notmatch 'durationMs=(\d+) peak=([\d.]+) failed=false') { throw "The recording was not decoded: $playing" }
    if ([Math]::Abs([int]$Matches[1] - 4000) -gt 500 -or [double]::Parse($Matches[2], [cultureinfo]::InvariantCulture) -lt 0.1) {
        throw "The recording is not the one that was sent (4 s tone): $playing"
    }
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH recording_end' -Forbid 'text=Reply'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?'
    Assert-LabNoCrash -Serial $Serial
    return $playing
}
