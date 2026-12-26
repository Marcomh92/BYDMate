# Scenario msg-before-link: Anna (twice) and Ben (once) wrote before the phone was linked. The car shows one
# summary strip; Play reads the chats one after the other, each with its own "Reply?" (Q-12).

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-before-link' -Prefs @{ assistant_messages_strip_sec = 60 } -BeforeLink {
        Write-LabStep 'Messages arrive before the link'
        Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text 'Alpha one, I am leaving now.'
        Send-LabMessage -Serial $Serial -Chat 'b' -Sender 'Ben' -Text 'Bravo one, the parcel is here.'
        Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text 'Alpha two, the train is late.'
    }
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH strip shown kind=earlier' -TimeoutSec 30 -Forbid 'Alpha|Bravo'
    Save-LabScreenshot -Serial $Serial -Name '1-summary'
    Invoke-LabTapOverlay -Serial $Serial -Pattern '^Play$'
    $first = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*(Alpha|Bravo) one' -TimeoutSec 30
    Start-Sleep -Seconds 1
    Save-LabScreenshot -Serial $Serial -Name '2-first'
    $isAnnaFirst = $first -match 'Alpha one'
    if ($isAnnaFirst -and $first -notmatch 'Alpha one.*Alpha two') { throw "Anna's messages are not read together: $first" }
    $waiting = if ($isAnnaFirst) { 'Bravo' } else { 'Alpha' }
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?' -Forbid $waiting
    Set-LabModelReply -Serial $Serial -Text 'Okay.'
    Invoke-LabSay -Serial $Serial -Text 'no thanks'
    $null = Wait-LabNext -Serial $Serial -Pattern "BENCH speech .*$waiting one" -TimeoutSec 60
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?'
    Assert-LabNoCrash -Serial $Serial
    $order = if ($isAnnaFirst) { 'Anna, then Ben' } else { 'Ben, then Anna' }
    return "summary strip; Play reads $order, each with Reply?"
}
