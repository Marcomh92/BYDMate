# Scenario msg-dutch: the exchange in Dutch. A photo in a group names the group; then a long text of
# Anna gets another message while it is read: the rest comes first, the new message after it.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-dutch' -Prefs @{ voice_language = 'nl'; assistant_messages_read_chars = 300 }
    Write-LabStep 'A photo in a group'
    Send-LabMessage -Serial $Serial -Chat 'g' -Sender 'Anna' -Group 'Familie' -Media photo
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Familie.*Zal ik het voorlezen\?'
    Invoke-LabSay -Serial $Serial -Text 'ja'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Anna heeft een foto gestuurd in Familie' -Forbid 'BENCH llm_request'
    Start-Sleep -Seconds 2
    Save-LabScreenshot -Serial $Serial -Name '1-group'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Antwoorden'
    Set-LabModelReply -Serial $Serial -Text 'Prima.'
    Invoke-LabSay -Serial $Serial -Text 'nee, dank je'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Prima\.'

    Write-LabStep 'A long text, and one more message while it is read'
    $long = (1..7 | ForEach-Object { "Zin nummer $_ gaat over de reis naar zee en wat we meenemen." }) -join ' '
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text $long
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Bericht van Anna\. Zal ik het voorlezen\?' -TimeoutSec 40
    Invoke-LabSay -Serial $Serial -Text 'ja'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Zin nummer 1 '
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text 'Neem ook de sleutel mee.'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Zal ik verder voorlezen\?' -TimeoutSec 40 -Forbid 'BENCH speech .*sleutel|text=Antwoorden'
    Invoke-LabSay -Serial $Serial -Text 'ja'
    $rest = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Zin nummer 7 ' -TimeoutSec 30 -Forbid 'BENCH llm_request|text=Antwoorden'
    if ($rest -notmatch 'sleutel') {
        $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*sleutel' -TimeoutSec 40 -Forbid 'text=Antwoorden'
    }
    Save-LabScreenshot -Serial $Serial -Name '2-added'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Antwoorden' -TimeoutSec 30
    Assert-LabNoCrash -Serial $Serial
    return 'group photo names the group; rest of the long text first, then the new message, then Antwoorden'
}
