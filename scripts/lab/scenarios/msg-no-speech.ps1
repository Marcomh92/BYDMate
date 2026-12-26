# Scenario msg-no-speech: spoken output is off. A message gives the strip only: nothing is said and the
# microphone stays closed. Play is greyed out and does nothing.

Set-StrictMode -Version Latest

function Invoke-LabScenario {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][datetime]$Deadline
    )
    Connect-LabMessages -Serial $Serial -Deadline $Deadline -Scenario 'msg-no-speech' -Prefs @{ tts_enabled = 'false'; assistant_messages_read_chars = 300; assistant_messages_strip_sec = 60 }
    Skip-LabLog -Serial $Serial
    $long = (1..8 | ForEach-Object { "Sentence number $_ is about the trip to the coast and what to bring." }) -join ' '
    Send-LabMessage -Serial $Serial -Chat 'a' -Sender 'Anna' -Text $long
    $null = Wait-LabNext -Serial $Serial -Pattern 'BENCH strip shown kind=message'
    Assert-LabQuiet -Serial $Serial -Pattern 'BENCH (speech |listening open=true)' -Seconds 5
    Save-LabScreenshot -Serial $Serial -Name '1-strip'
    Invoke-LabTapOverlay -Serial $Serial -Pattern '^Play$'
    Assert-LabQuiet -Serial $Serial -Pattern 'BENCH (speech |card shown|listening open=true|llm_request|strip hidden)' -Seconds 10
    Assert-LabNoCrash -Serial $Serial
    return 'strip only; Play is off, nothing said and the microphone stayed closed'
}
