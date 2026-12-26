# Scenario msg-early-yes: the driver presses the voice button and says "yes" while "Shall I read it?" is
# still being spoken. The answer counts from the first audio of the question, without a model round.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-early-yes'
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text 'Alpha one, I am leaving now.'
    $question = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech id=\d+.*Shall I read it\?'
    $id = [regex]::Match($question, 'speech id=(\d+)').Groups[1].Value
    Invoke-LabBench -Serial $Serial -Command 'ptt' | Out-Null
    Invoke-LabSay -Serial $Serial -Text 'yes'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH heard text=yes'
    $isInTime = @(Get-LabBenchLines -Serial $Serial | Where-Object { $_ -match "BENCH speech_end id=$id .*stopped=false" }).Count -eq 0
    if (-not $isInTime) { Write-LabWarn 'The voice button came after the end of the question; this run says nothing about an early yes.' }
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*Alpha one' -Forbid 'BENCH llm_request|Shall I read it'
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH speech .*text=Reply\?' -Forbid 'BENCH llm_request'
    Assert-LabNoCrash -Serial $Serial
    return "yes reads the message without a model round; said during the question: $isInTime"
}
