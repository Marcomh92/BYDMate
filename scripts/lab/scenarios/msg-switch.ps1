# Scenario msg-switch: at Anna's "Shall I continue?" the driver asks for Ben's message. Ben is read at
# once; afterwards the app asks whether to continue with Anna, by name. Every "yes" reads on where it
# stopped: no sentence is skipped or read twice, the card is back with the full text, then "Reply?".

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-switch' -Prefs @{ assistant_messages_read_chars = 300 }
    $long = (1..14 | ForEach-Object { "Sentence number $_ is about the trip to the coast and what to bring." }) -join ' '
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text $long
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Shall I read it\?'
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $parts = @(Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Sentence number 1 ')
    Send-LabMessage -Serial $Serial -Chat 'b' -Sender 'Ben' -Text 'Bravo one, the parcel is here.'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Shall I continue\?' -TimeoutSec 40 -Forbid 'Bravo|text=.*\bBen\b'

    Write-LabStep 'The driver asks for the message of Ben instead'
    Set-LabModelReply -Serial $Serial -Tool 'messages' -ToolArgs '{"action":"read","ref":"t2"}'
    Invoke-LabSay -Serial $Serial -Text 'first read the message from Ben'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Bravo one' -TimeoutSec 30 -Forbid 'Sentence number 5'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply'
    Set-LabModelReply -Serial $Serial -Text 'Okay.'
    Invoke-LabSay -Serial $Serial -Text 'no thanks'

    Write-LabStep 'Back to Anna, by name'
    $question = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=.*\?$' -TimeoutSec 60 -Forbid 'Sentence number'
    if ($question -notmatch 'text=Shall I continue with the message from Anna\?$') { throw "Wrong question after Ben: $question" }
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $parts += Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Sentence number' -Forbid 'BENCH llm_request|text=Reply'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH card shown kind=message ref=t1' -TimeoutSec 10 -Peek
    Start-Sleep -Seconds 1
    Save-LabScreenshot -Serial $Serial -Name '1-back'
    $screen = Get-LabScreenText -Serial $Serial
    if ($screen -notmatch 'Sentence number 1 .*Sentence number 14 ') { throw "The card doesn't have Anna's full text: $screen" }

    Write-LabStep 'Yes until everything is read, then the reply question'
    while ($true) {
        $next = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=(Shall I continue|Reply)' -TimeoutSec 40 -Forbid 'BENCH llm_request|Bravo'
        if ($next -match 'text=Reply') { break }
        Invoke-LabSay -Serial $Serial -Text 'yes'
        $parts += Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Sentence number' -Forbid 'BENCH llm_request|text=Reply'
    }
    $read = @([regex]::Matches(($parts -join ' '), 'Sentence number (\d+) ') | ForEach-Object { [int]$_.Groups[1].Value })
    if (($read -join ',') -ne ((1..14) -join ',')) { throw "Sentences read: $($read -join ',')" }
    Assert-LabNoCrash -Serial $Serial
    return "Ben in between, continue with Anna by name, sentences $($read -join ','), then: $($next -replace '^.*text=', '')"
}
