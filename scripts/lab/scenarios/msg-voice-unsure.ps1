# Scenario msg-voice-unsure: two recordings of the same length were stored at the time of one voice
# message, so nothing tells which one belongs to it. The phone app doesn't guess (O-2): the car
# says that it could not find the voice message and goes on to "Reply?".

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-voice-unsure' -VoiceNotes
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Media voice -Seconds 4 -Files 2
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Shall I read it\?'
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $said = Wait-LabNext -Serial $Serial -Pattern "BENCH speech .*couldn't find that voice message" -TimeoutSec 40 -Forbid 'text=Reply|BENCH recording'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?' -Forbid 'BENCH recording'
    Assert-LabNoCrash -Serial $Serial
    return $said
}
