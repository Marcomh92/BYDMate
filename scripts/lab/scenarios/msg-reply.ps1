# Scenario msg-reply: the whole way back: the driver answers "Reply?" with a dictated text, confirms it,
# and the messaging app gets it. The scripted model makes the calls that the real one would make.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-reply'
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text 'Are you coming tonight?'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH strip shown kind=message ref=(t\d+)'
    $ref = [regex]::Match((Get-LabBenchTail -Serial $Serial -Count 40), 'kind=message ref=(t\d+)').Groups[1].Value
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Shall I read it\?'
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?' -TimeoutSec 30

    Write-LabStep 'Dictating the reply'
    Set-LabModelReply -Serial $Serial -Tool 'send_message' -ToolArgs "{`"reply_to`":`"$ref`",`"text`":`"Yes, I will be there at seven.`"}"
    Set-LabModelReply -Serial $Serial -Text 'Send it to Anna?'
    Invoke-LabSay -Serial $Serial -Text 'tell her yes, I will be there at seven'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH card shown kind=confirmation' -Peek
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Send it to Anna\?'
    Save-LabScreenshot -Serial $Serial -Name '1-confirm'

    Write-LabStep 'Confirming it'
    Set-LabModelReply -Serial $Serial -Tool 'confirm' -ToolArgs '{"proposal":"@proposal"}'
    Set-LabModelReply -Serial $Serial -Text 'Sent.'
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $reply = Wait-LabSender -Serial $Serial -Pattern 'LAB reply chat=a text=Yes, I will be there at seven\.' -TimeoutSec 30
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*[Ss]ent'
    Assert-LabQuiet -Serial $Serial -Pattern 'Shall I read it|strip shown' -Seconds 12
    if (@(Get-LabSenderLines -Serial $Serial | Where-Object { $_ -match 'LAB reply' }).Count -ne 1) { throw 'The reply was sent more than once.' }
    Assert-LabNoCrash -Serial $Serial
    return "the messaging app got: $reply"
}
