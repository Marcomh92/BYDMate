# Scenario missed-call: an unanswered incoming call must produce a missed-call strip on the car.
# The call rings for a couple of seconds (as if the driver did not answer) and is then cancelled;
# the phone's telephony call log records it as missed (LP.9 calls.missed). Expected to PASS.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    $null = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First car
    Write-LabStep 'Ringing the emulator phone (emu gsm call) and letting it ring unanswered'
    Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'call', '5551234') | Out-Null
    Start-Sleep -Milliseconds 2500
    Write-LabStep 'Ending the ringing call (emu gsm cancel) so the phone records it as missed'
    Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'cancel', '5551234') | Out-Null
    try {
        $strip = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH strip shown kind=missed call' -TimeoutSec 25
    } catch {
        try { Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'cancel', '5551234') | Out-Null } catch { }
        throw
    }
    return "unanswered call produced the missed-call strip: $strip"
}
