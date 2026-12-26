# Scenario pair-repeat: pairs LAB_PAIR_COUNT times (default 5) from two fresh apps, confirming on the car
# and on the phone first in turn. Pairing polls for frames, so a lost frame only shows up now and then.
# Every round runs, also after a failure; the log of a failed round is saved.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    $count = 0
    if (-not [int]::TryParse($env:LAB_PAIR_COUNT, [ref]$count) -or $count -lt 1) { $count = 5 }
    $output = if ($env:LAB_OUTPUT_DIR) { $env:LAB_OUTPUT_DIR } else { Join-Path $script:LabRoot '.opencode/temp/bench-lab' }
    New-Item -ItemType Directory -Force -Path $output | Out-Null
    $failures = @()
    for ($round = 1; $round -le $count; $round++) {
        $first = if ($round % 2) { 'car' } else { 'phone' }
        $clock = [System.Diagnostics.Stopwatch]::StartNew()
        try {
            if ($round -gt 1) { Reset-LabDevice -Serial $Serial }
            $null = Connect-LabPairedLink -Serial $Serial -Deadline $Deadline -First $first 6> $null
            Write-LabInfo "Round ${round}: connected, $first first, $([int]$clock.Elapsed.TotalSeconds) s"
        } catch {
            $reason = ($_.Exception.Message -split "`n")[0]
            $failures += "round $round ($first first): $reason"
            Write-LabWarn "Round ${round}: $first first, $reason"
            $log = Invoke-AdbCall -Arguments @('-s', $Serial, 'logcat', '-d', '-v', 'time') -TimeoutSec 60
            Set-Content -LiteralPath (Join-Path $output "pair-repeat-$round.log") -Value $log.Output -Encoding utf8
        }
        if ((Get-Date) -ge $Deadline) { throw "The deadline came after $round of $count rounds. Failures: $($failures -join ' || ')" }
    }
    if ($failures.Count -gt 0) { throw "$($failures.Count) of $count pairings failed: $($failures -join ' || ')" }
    return "$count of $count pairings connected"
}
