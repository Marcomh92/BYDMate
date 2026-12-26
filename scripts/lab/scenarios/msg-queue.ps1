# Scenario msg-queue: A writes three times and B once while the driver asks something else. Nothing is
# shown or said until that is answered (Q-2). Then A's three messages are read as one, "Reply?" is
# asked, and only then comes B (Q-1, Q-3, Q-4). The model never hears of B before (Q-13).

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-queue' -Prefs @{ assistant_messages_auto_read = 'true' }
    Invoke-LabBench -Serial $Serial -Command 'llm-watch' -Extras @{ words = 'Ben|Bravo' } | Out-Null
    Write-LabStep 'The driver asks something that takes a while'
    Skip-LabLog -Serial $Serial
    Set-LabModelReply -Serial $Serial -Text 'The tower was finished in the year eighteen eighty nine.' -DelayMs 7000
    Invoke-LabBench -Serial $Serial -Command 'ptt' | Out-Null
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH listening open=true'
    Invoke-LabSay -Serial $Serial -Text 'when was the big tower in Paris finished'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH llm_request'

    Write-LabStep 'Meanwhile A, B, A, A'
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text 'Alpha one, I am leaving now.'
    Send-LabMessage -Serial $Serial -Chat 'b' -Sender 'Ben' -Text 'Bravo one, the parcel is here.'
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text 'Alpha two, the train is late.'
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text 'Alpha three, see you at eight.'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*The tower was finished' -Forbid 'BENCH (strip shown|card shown)|Alpha|Bravo'

    Write-LabStep "A's messages together, then the reply question"
    $read = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Alpha one' -TimeoutSec 60 -Forbid 'text=.*\bBen\b|Bravo'
    if ($read -notmatch 'Alpha one.*Alpha two.*Alpha three') { throw "A's messages are not read in order as one: $read" }
    Start-Sleep -Seconds 1
    Save-LabScreenshot -Serial $Serial -Name '1-anna'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?' -Forbid 'text=.*\bBen\b|Bravo'
    Save-LabScreenshot -Serial $Serial -Name '2-reply'
    Set-LabModelReply -Serial $Serial -Text 'Okay.'
    Invoke-LabSay -Serial $Serial -Text 'no thanks'
    $request = Wait-LabNext -Serial $Serial -Pattern 'BENCH llm_request' -Forbid 'Bravo'
    if ($request -notmatch 'seen=\[\]') { throw "The model heard of the waiting chat: $request" }

    Write-LabStep 'Now B'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Bravo one' -TimeoutSec 60 -Forbid 'Alpha'
    Start-Sleep -Seconds 1
    Save-LabScreenshot -Serial $Serial -Name '3-ben'
    $screen = Get-LabScreenText -Serial $Serial
    if ($screen -match 'Alpha') { throw "A's text is still on the screen during B: $screen" }
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?'
    Assert-LabNoCrash -Serial $Serial
    return 'answer, then A A A, Reply?, then B, Reply?'
}
