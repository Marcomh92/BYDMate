# Scenario link-lost-call: the phone app dies while a call is active. Nothing may be spoken into
# the call, and after the call and the reconnect the next caller is announced again.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    $null = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First car
    Start-Sleep -Milliseconds 1500
    $number = '5551234'
    try {
        Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'call', $number) | Out-Null
        $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH speech ' -TimeoutSec 20
        Write-LabStep 'Answering, then killing the phone app during the call'
        Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'accept', $number) | Out-Null
        Start-Sleep -Seconds 3
        $connectedBefore = Get-LabBenchMatchCount -Serial $Serial -Pattern 'BENCH link_state Connected'
        $baseline = @(Get-LabBenchLines -Serial $Serial).Count
        Stop-LabProcess -Serial $Serial -Package $script:LabPhonePackage
        Invoke-LabEmu -Serial $Serial -Arguments @('sms', 'send', '5559876', 'During the call') | Out-Null
        Start-Sleep -Seconds 12
        $spoken = @(Get-LabBenchLinesSince -Serial $Serial -Baseline $baseline | Where-Object { $_ -match 'BENCH speech id=' })
        if ($spoken.Count -gt 0) { throw "Something was spoken into the call: $($spoken -join ' || ')" }
    } finally {
        try { Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'cancel', $number) | Out-Null } catch { }
    }
    Write-LabStep 'Starting the phone app again after the call'
    Start-LabPhoneApp -Serial $Serial
    Enable-LabPhoneTcp -Serial $Serial
    $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH link_state Connected' -TimeoutSec 60 -GreaterThan $connectedBefore
    Start-Sleep -Seconds 3
    $spokenBefore = Get-LabBenchMatchCount -Serial $Serial -Pattern 'BENCH speech id='
    try {
        Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'call', '5554321') | Out-Null
        $speech = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH speech id=' -TimeoutSec 25 -GreaterThan $spokenBefore
    } finally {
        try { Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'cancel', '5554321') | Out-Null } catch { }
    }
    Assert-LabNoCrash -Serial $Serial
    return "silent during the call; next caller announced: $speech"
}
