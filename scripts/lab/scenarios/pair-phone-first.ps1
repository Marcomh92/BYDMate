# Scenario pair-phone-first: the phone confirms the pairing code first, the car confirms second.
# Expected to PASS (W-06 fixed LNK-2: the car keeps one pairing reader across the phone-first
# handshake).

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    $summary = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First phone
    Invoke-LabBench -Serial $Serial -Command 'dump' | Out-Null
    $dump = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH dump link=Connected' -TimeoutSec 8
    return "paired with the phone confirming first; $summary; $dump"
}
