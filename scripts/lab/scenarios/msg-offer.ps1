# Scenario msg-offer: automatic reading is off, so the app asks aloud (O-3). "Yes" reads the
# message without a model round and with its card (O-4); then "Reply?" is asked, and the card goes
# after the exchange ended.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-offer'
    Write-LabStep 'A message arrives; the app offers to read it'
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text 'Are you coming tonight? We start at seven.'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH strip shown kind=message'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Message from Anna\. Shall I read it\?'
    Save-LabScreenshot -Serial $Serial -Name '1-offer'
    Invoke-LabSay -Serial $Serial -Text 'yes'

    Write-LabStep 'Yes: the message is read, with its card'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH heard text=yes'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH card shown kind=message' -Peek -Forbid 'BENCH llm_request'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Are you coming tonight\?' -Forbid 'BENCH llm_request'
    Save-LabScreenshot -Serial $Serial -Name '2-card'
    $screen = Get-LabScreenText -Serial $Serial
    if ($screen -notmatch 'We start at seven') { throw "The card doesn't show the message: $screen" }

    Write-LabStep 'The reply question, answered with no'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?'
    Set-LabModelReply -Serial $Serial -Text 'Okay.'
    Invoke-LabSay -Serial $Serial -Text 'no thanks'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH heard text=no thanks'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Okay\.' -Forbid 'Shall I read it'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH card hidden' -TimeoutSec 60
    Assert-LabQuiet -Serial $Serial -Pattern 'BENCH (speech |strip shown)' -Seconds 8
    Assert-LabNoCrash -Serial $Serial
    return 'offer, yes, read-out with card, Reply?, no, card gone'
}
