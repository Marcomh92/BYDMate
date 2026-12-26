# Scenario msg-offer-no: "no" to the spoken offer: nothing is read, no model round, and the chat isn't
# offered again; the next message is.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-offer-no'
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text 'Are you coming tonight?'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Message from Anna\. Shall I read it\?'
    Invoke-LabSay -Serial $Serial -Text 'no'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH heard text=no'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH strip hidden' -Forbid 'BENCH llm_request|coming tonight'
    Assert-LabQuiet -Serial $Serial -Pattern 'BENCH (speech |strip shown|card shown|llm_request)' -Seconds 25

    Write-LabStep 'A newer message is offered again'
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text 'It starts at eight.'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Message from Anna\. Shall I read it\?'
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $read = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*It starts at eight'
    if ($read -match 'coming tonight') { throw "The refused message was read, too: $read" }
    Assert-LabNoCrash -Serial $Serial
    return 'no drops the message without a model round; the next one is offered and read alone'
}
