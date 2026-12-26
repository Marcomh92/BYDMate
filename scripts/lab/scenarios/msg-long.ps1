# Scenario msg-long: a text longer than "Read up to" (300 characters here). The first part is read,
# "yes" to "Shall I continue?" reads on, "no" goes to "Reply?". The card always has the full text
# and scrolls.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-long' -Prefs @{ assistant_messages_read_chars = 300 }
    $long = (1..14 | ForEach-Object { "Sentence number $_ is about the trip to the coast and what to bring." }) -join ' '
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text $long
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Shall I read it\?'
    Invoke-LabSay -Serial $Serial -Text 'yes'

    Write-LabStep 'The first part, then "Shall I continue?"'
    $first = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Sentence number 1 '
    if ($first -match 'Sentence number 6 ') { throw "The first part is too long: $first" }
    Start-Sleep -Seconds 1
    Save-LabScreenshot -Serial $Serial -Name '1-card'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Shall I continue\?' -TimeoutSec 40 -Forbid 'text=Reply'
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $second = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Sentence number 5 ' -Forbid 'BENCH llm_request|text=Reply'
    if ($second -match 'Sentence number 1 ') { throw "The second part starts over: $second" }

    Write-LabStep 'Scrolling the card while it is read'
    $text = Find-LabUiNode -Serial $Serial -Pattern 'Sentence number 1 ' -TimeoutSec 10 -AllWindows
    if (-not $text) { throw "The card doesn't show the message: $(Get-LabScreenText -Serial $Serial)" }
    Invoke-AdbShell -Serial $Serial -Command "input swipe $($text.CenterX) $($text.CenterY) $($text.CenterX) 150 400" | Out-Null
    Start-Sleep -Seconds 1
    Save-LabScreenshot -Serial $Serial -Name '2-scrolled'

    Write-LabStep 'No to the next "Shall I continue?"'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Shall I continue\?' -TimeoutSec 40
    Invoke-LabSay -Serial $Serial -Text 'no'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?' -Forbid 'Sentence number 9 |BENCH llm_request'
    Set-LabModelReply -Serial $Serial -Text 'Okay.'
    Invoke-LabSay -Serial $Serial -Text 'no thanks'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Okay\.'
    Assert-LabQuiet -Serial $Serial -Pattern 'Shall I|Sentence number' -Seconds 15
    Assert-LabNoCrash -Serial $Serial
    return 'part 1, continue: yes, part 2, continue: no, Reply?'
}
