# Scenario drive: one whole drive on the bench. A message, a navigation prompt, a missed call, park,
# car off, and a second start, with no crash and a working link at the end.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    $null = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First car
    Start-Sleep -Milliseconds 1500
    Write-LabStep 'A message while driving with navigation active'
    Invoke-LabBench -Serial $Serial -Command 'signals' -Extras @{ dest = 'Kerkstraat 1'; eta = '1500'; navTotal = '20000'; navDist = '900'; maneuver = '1' } | Out-Null
    Invoke-LabEmu -Serial $Serial -Arguments @('sms', 'send', '5551234', 'Running late') | Out-Null
    # Longer than a strip is shown (20 s): unread SMS of earlier runs give a summary strip first.
    $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH strip shown kind=message' -TimeoutSec 60

    Write-LabStep 'A call that rings during a navigation prompt and is not answered'
    Invoke-LabBench -Serial $Serial -Command 'signals' -Extras @{ navPromptMs = '4000' } | Out-Null
    try {
        Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'call', '5554321') | Out-Null
        $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH speech id=' -TimeoutSec 25
        Start-Sleep -Seconds 3
    } finally {
        try { Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'cancel', '5554321') | Out-Null } catch { }
    }
    $missed = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH strip shown kind=missed' -TimeoutSec 25

    Write-LabStep 'Parking and switching the car off; nothing may be spoken with the car off'
    Invoke-LabBench -Serial $Serial -Command 'signals' -Extras @{ nav = '0'; speed = '0'; gear = '1'; power = '1' } | Out-Null
    Start-Sleep -Seconds 4
    Invoke-LabBench -Serial $Serial -Command 'signals' -Extras @{ power = '0' } | Out-Null
    Start-Sleep -Seconds 3
    $baseline = @(Get-LabBenchLines -Serial $Serial).Count
    Invoke-LabEmu -Serial $Serial -Arguments @('sms', 'send', '5557777', 'While parked') | Out-Null
    Start-Sleep -Seconds 6
    $spoken = @(Get-LabBenchLinesSince -Serial $Serial -Baseline $baseline | Where-Object { $_ -match 'BENCH speech id=' })
    if ($spoken.Count -gt 0) { throw "Something was spoken with the car off: $($spoken -join ' || ')" }

    Write-LabStep 'The next start, an hour later'
    Invoke-LabBench -Serial $Serial -Command 'signals' -Extras @{ gapMs = '3600000'; power = '2'; gear = '4'; speed = '30' } | Out-Null
    Start-Sleep -Seconds 5
    $shownBefore = Get-LabBenchMatchCount -Serial $Serial -Pattern 'BENCH strip shown kind=message'
    Invoke-LabEmu -Serial $Serial -Arguments @('sms', 'send', '5551234', 'Second drive') | Out-Null
    $strip = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH strip shown kind=message' -TimeoutSec 60 -GreaterThan $shownBefore
    $dumpsBefore = Get-LabBenchMatchCount -Serial $Serial -Pattern 'BENCH dump link='
    Invoke-LabBench -Serial $Serial -Command 'dump' | Out-Null
    $dump = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH dump link=Connected' -TimeoutSec 20 -GreaterThan $dumpsBefore
    Assert-LabNoCrash -Serial $Serial
    return "$missed; second drive: $strip; $dump"
}
