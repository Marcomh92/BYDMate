# Scenario msg-photo: a photo without a caption is announced as a photo and shown on the card; a photo
# with a caption is read with the caption. Both pictures come through messages.media.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-photo'
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Media photo
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Shall I read it\?'
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH card shown kind=message' -Peek
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Anna sent a photo'
    Start-Sleep -Seconds 2
    Save-LabScreenshot -Serial $Serial -Name '1-photo'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?'
    Set-LabModelReply -Serial $Serial -Text 'Okay.'
    Invoke-LabSay -Serial $Serial -Text 'no thanks'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Okay\.'

    Write-LabStep 'A photo with a caption'
    Send-LabMessage -Serial $Serial -Chat 'b' -Sender 'Ben' -Media photo -Text 'The new garden after a week of hard work, what do you think?'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Message from Ben' -TimeoutSec 40
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*The new garden'
    Start-Sleep -Seconds 2
    Save-LabScreenshot -Serial $Serial -Name '2-caption'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?'
    Assert-LabNoCrash -Serial $Serial
    return 'photo announced and shown, with and without a caption; see the screenshots'
}
