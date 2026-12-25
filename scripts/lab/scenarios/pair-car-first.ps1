# Scenario pair-car-first: car confirms the pairing code first, the phone confirms second.
# Proves LP.4 pairing over the debug TCP transport and that the handshake on the same connection
# reaches Connected. Expected to PASS.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    $summary = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First car
    Invoke-LabBench -Serial $Serial -Command 'dump' | Out-Null
    $dump = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH dump link=Connected' -TimeoutSec 8
    return "paired over debug TCP; $summary; $dump"
}
