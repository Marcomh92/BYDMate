# Scenario car-killed: Android kills the car app mid-drive. After a restart it must find the paired
# phone again without pairing, and a new SMS must still produce a strip.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    $null = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First car
    Start-Sleep -Milliseconds 1500
    Write-LabStep 'Killing the car app and starting it again'
    Stop-LabProcess -Serial $Serial -Package $script:LabCarPackage
    $baseline = @(Get-LabBenchLines -Serial $Serial).Count
    Invoke-AdbShell -Serial $Serial -Command "am start -n $($script:LabCarActivity)" -AllowFail | Out-Null
    Start-Sleep -Seconds 1
    Invoke-LabBench -Serial $Serial -Command 'tcp-on' | Out-Null
    Invoke-LabBench -Serial $Serial -Command 'signals' -Extras @{ power = '2'; gear = '4'; speed = '50'; belt = '1' } | Out-Null
    $connectedBefore = @((Get-LabBenchLines -Serial $Serial) | Select-Object -First $baseline | Where-Object { $_ -match 'BENCH link_state Connected' }).Count
    $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH link_state Connected' -TimeoutSec 45 -GreaterThan $connectedBefore
    Write-LabStep 'Sending an SMS after the restart'
    Start-Sleep -Seconds 2
    $shownBefore = Get-LabBenchMatchCount -Serial $Serial -Pattern 'BENCH strip shown kind=message'
    Invoke-LabEmu -Serial $Serial -Arguments @('sms', 'send', '5551234', 'After the restart') | Out-Null
    $strip = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH strip shown kind=message' -TimeoutSec 20 -GreaterThan $shownBefore
    Assert-LabNoCrash -Serial $Serial
    return "reconnected without pairing; $strip"
}
