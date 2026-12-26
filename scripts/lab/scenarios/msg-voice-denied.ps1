# Scenario msg-voice-denied: the driver never allowed the voice notes folder in BYDMate Link. The car says
# so in one sentence and goes on to "Reply?".

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-voice-denied'
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Media voice -Seconds 4
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Shall I read it\?'
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $said = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*no access to voice messages.*Allow it in BYDMate Link' -Forbid 'text=Reply|BENCH recording'
    Save-LabScreenshot -Serial $Serial -Name '1-denied'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?' -Forbid 'BENCH recording'
    Assert-LabNoCrash -Serial $Serial
    return $said
}
