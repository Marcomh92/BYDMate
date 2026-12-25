# Scenario switch-off: Messages and Calls are switched off before the drive; an SMS and an
# incoming call must produce no strip and no announcement, while the link stays connected.
# Expected to PASS (W-04 implemented the off switches, SET-01, SET-03).

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Write-LabStep 'Writing the Messages and Calls off switches into voice prefs before launch'
    Set-LabCarPrefs -Serial $Serial -Values @{
        'assistant_messages_enabled'  = 'false'
        'assistant_link_use_messages' = 'false'
        'assistant_link_use_calls'    = 'false'
        # Keep speech on, so the "no call announcement" check below is a real one.
        'tts_enabled'                 = 'true'
    }
    $null = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First car
    Start-Sleep -Milliseconds 1500
    $baseline = @(Get-LabBenchLines -Serial $Serial).Count
    try {
        Write-LabStep 'Sending an SMS and ringing an incoming call with both switches off'
        Invoke-LabEmu -Serial $Serial -Arguments @('sms', 'send', '5551234', 'Bench off') | Out-Null
        Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'call', '5551234') | Out-Null
        Start-Sleep -Seconds 8
    } finally {
        try { Invoke-LabEmu -Serial $Serial -Arguments @('gsm', 'cancel', '5551234') | Out-Null } catch { }
    }
    $lines = @(Get-LabBenchLines -Serial $Serial)
    $new = if ($lines.Count -gt $baseline) { @($lines[$baseline..($lines.Count - 1)]) } else { @() }
    $forbidden = @($new | Where-Object {
        $_ -match 'BENCH strip shown' -or
        $_ -match 'BENCH speech .* text=.*(5551234|\p{IsCyrillic}|is calling)'
    })
    if ($forbidden.Count -gt 0) {
        throw "Messages/Calls off was ignored: $($forbidden -join ' || ') (SET-01/SET-03)"
    }
    Invoke-LabBench -Serial $Serial -Command 'dump' | Out-Null
    $dump = Wait-LabBenchMatch -Serial $Serial -Pattern 'BENCH dump link=Connected' -TimeoutSec 8
    return "no strip and no call announcement with Messages and Calls off; $dump"
}
