# Scenario sms-strip: an incoming SMS on the emulator phone must reach the car as a message strip.
# Needs an emulator whose default SMS app is in the car's message allowlist (for example
# com.google.android.apps.messaging on a Google APIs image). Expected to PASS.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    $null = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First car
    # Give the first exchange time to push session.settings (messages.apps) to the phone.
    Start-Sleep -Milliseconds 1200
    Write-LabStep 'Sending an SMS to the emulator phone (emu sms send)'
    Invoke-LabEmu -Serial $Serial -Arguments @('sms', 'send', '5551234', 'Bench message') | Out-Null
    $strip = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH strip shown kind=message' -TimeoutSec 20
    return "SMS produced the message strip: $strip"
}
