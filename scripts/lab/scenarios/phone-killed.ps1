# Scenario phone-killed: Android kills the phone app mid-drive. The car must notice, reconnect once
# the phone app is back, and a new SMS must still produce a strip.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    $null = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First car
    Start-Sleep -Milliseconds 1500
    $connectedBefore = Get-LabBenchMatchCount -Serial $Serial -Pattern 'BENCH link_state Connected'
    $baseline = @(Get-LabBenchLines -Serial $Serial).Count
    Write-LabStep 'Killing the phone app'
    Stop-LabProcess -Serial $Serial -Package $script:LabPhonePackage
    $until = (Get-Date).AddSeconds(45)
    do {
        Start-Sleep -Milliseconds 500
        $lost = @(Get-LabBenchLinesSince -Serial $Serial -Baseline $baseline | Where-Object { $_ -match 'BENCH link_state (?!Connected)' })
    } while ($lost.Count -eq 0 -and (Get-Date) -lt $until)
    if ($lost.Count -eq 0) { throw 'The car did not notice within 45 s that the phone app was gone.' }
    Write-LabStep 'Starting the phone app again'
    Start-LabPhoneApp -Serial $Serial
    Enable-LabPhoneTcp -Serial $Serial
    $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH link_state Connected' -TimeoutSec 60 -GreaterThan $connectedBefore
    Start-Sleep -Seconds 2
    $shownBefore = Get-LabBenchMatchCount -Serial $Serial -Pattern 'BENCH strip shown kind=message'
    Invoke-LabEmu -Serial $Serial -Arguments @('sms', 'send', '5551234', 'After the phone restart') | Out-Null
    $strip = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH strip shown kind=message' -TimeoutSec 20 -GreaterThan $shownBefore
    Assert-LabNoCrash -Serial $Serial
    return "loss seen ($($lost[0])), reconnected; $strip"
}
