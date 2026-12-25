# Scenario incoming-call: a ringing incoming call must be announced by the assistant.
# With the scripted speech engine wired in debug builds, the announcement is a BENCH speech
# line whose text contains the caller number or the calling phrase. Expected to PASS.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    $null = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First car
    $before = Get-LabBenchMatchCount -Serial $Serial -Pattern 'BENCH speech '
    Write-LabStep 'Ringing the emulator phone (emu gsm call)'
    $speech = $null
    try {
        Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'call', '5551234') | Out-Null
        $speech = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH speech .* text=.*(5551234|\p{IsCyrillic}|is calling|ruft an|llamando|dzwoni|sună|Opnemen|Açılsın)' -TimeoutSec 15 -GreaterThan $before
    } finally {
        try {
            Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'cancel', '5551234') | Out-Null
        } catch {
            Write-LabWarn "Ending the ringing call failed: $($_.Exception.Message)"
        }
    }
    return "incoming call announced through scripted speech: $speech"
}
