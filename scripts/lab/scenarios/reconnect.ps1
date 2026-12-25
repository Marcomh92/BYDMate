# Scenario reconnect: pair and connect, then ask the link bench command to drop and redial.
# The link must reach Connected again by itself. Expected to PASS.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    $null = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First car
    $before = Get-LabBenchMatchCount -Serial $Serial -Pattern 'BENCH link_state Connected'
    Write-LabStep 'Requesting a reconnect over the bench (drop and redial)'
    Invoke-LabBench -Serial $Serial -Command 'reconnect' | Out-Null
    $null = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH reconnect_requested' -TimeoutSec 6
    $connected = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH link_state Connected' -TimeoutSec 25 -GreaterThan $before
    Invoke-LabBench -Serial $Serial -Command 'dump' | Out-Null
    $dump = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH dump link=Connected' -TimeoutSec 8
    return "reconnected after bench reconnect: $connected; $dump"
}
