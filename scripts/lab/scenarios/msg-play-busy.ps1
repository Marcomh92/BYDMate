# Scenario msg-play-busy: the driver talks to the assistant while a message strip is on the screen, and
# taps Play during the answer. The answer isn't interrupted; the message is read right after (Q-5).

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-play-busy' -Prefs @{ assistant_messages_strip_sec = 60 }
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text 'Alpha one, I am leaving now.'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH strip shown kind=message'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Shall I read it\?'

    Write-LabStep 'The driver asks something else instead of answering'
    Set-LabModelReply -Serial $Serial -DelayMs 7000 -Text 'The tower was finished in the year eighteen eighty nine, and it has been painted many times since then.'
    Invoke-LabSay -Serial $Serial -Text 'when was the big tower in Paris finished'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH llm_request'
    Save-LabScreenshot -Serial $Serial -Name '1-busy'
    Invoke-LabTapOverlay -Serial $Serial -Pattern '^Play$'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH strip hidden'
    $answer = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech id=(\d+).*The tower was finished' -Forbid 'Alpha'
    $id = [regex]::Match($answer, 'speech id=(\d+)').Groups[1].Value
    $null = Wait-LabNext -Serial $Serial -Pattern "BENCH speech_end id=$id .*stopped=false" -Forbid 'Alpha|BENCH stop$'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Alpha one' -TimeoutSec 40 -Forbid 'Shall I read it'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?'
    Assert-LabNoCrash -Serial $Serial
    return 'Play during a turn: the answer is finished first, then the message is read'
}
