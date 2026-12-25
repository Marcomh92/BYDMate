#!/usr/bin/env pwsh
<#
.SYNOPSIS
Checks that a BYDMate release APK contains no bench classes (W-01 acceptance).

.DESCRIPTION
The bench mode lives in app/src/debug/kotlin/com/bydmate/app/bench/ and must never reach a
release APK. A release APK stores its classes inside classes*.dex, so listing zip entries with
jar tf or unzip -l is not enough: this helper reads every classes*.dex entry and fails when it
finds the DEX type-descriptor prefix Lcom/bydmate/app/bench/. It also checks zip entry names and
the manifest string pool for the bench receiver.

.PARAMETER ApkPath
Release APK to check. Defaults to the newest APK in app/build/outputs/apk/release.

.EXAMPLE
pwsh scripts/lab/verify-release.ps1
.EXAMPLE
pwsh scripts/lab/verify-release.ps1 -ApkPath app/build/outputs/apk/release/BYDMate-v5.0.0-fork.1.apk
#>
param(
    [string]$ApkPath = ''
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Test-BytesContain {
    param(
        [Parameter(Mandatory)][AllowEmptyCollection()][byte[]]$Bytes,
        [Parameter(Mandatory)][string]$Text,
        [System.Text.Encoding]$Encoding = [System.Text.Encoding]::ASCII
    )
    $needle = $Encoding.GetBytes($Text)
    if ($needle.Length -eq 0 -or $Bytes.Length -lt $needle.Length) { return $false }
    $limit = $Bytes.Length - $needle.Length
    for ($i = 0; $i -le $limit; $i++) {
        if ($Bytes[$i] -ne $needle[0]) { continue }
        $matched = $true
        for ($j = 1; $j -lt $needle.Length; $j++) {
            if ($Bytes[$i + $j] -ne $needle[$j]) { $matched = $false; break }
        }
        if ($matched) { return $true }
    }
    return $false
}

function Read-ZipEntryBytes {
    param([Parameter(Mandatory)]$Entry)
    $stream = $Entry.Open()
    try {
        $memory = [System.IO.MemoryStream]::new()
        $stream.CopyTo($memory)
        return $memory.ToArray()
    } finally {
        $stream.Dispose()
    }
}

if (-not $ApkPath) {
    $root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
    $directory = Join-Path $root 'app/build/outputs/apk/release'
    if (-not (Test-Path -LiteralPath $directory)) {
        throw "Release output directory not found: $directory. Build it first: ./gradlew :app:assembleRelease"
    }
    $candidates = @(Get-ChildItem -LiteralPath $directory -Filter '*.apk' -File | Where-Object { $_.Name -notmatch 'androidTest' })
    if ($candidates.Count -eq 0) {
        throw "No release APK found in $directory. Build it first: ./gradlew :app:assembleRelease"
    }
    $ApkPath = ($candidates | Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1).FullName
}
if (-not (Test-Path -LiteralPath $ApkPath)) { throw "APK not found: $ApkPath" }
$resolvedApk = (Resolve-Path -LiteralPath $ApkPath).Path

Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction SilentlyContinue
$findings = [System.Collections.Generic.List[string]]::new()
$dexMarker = 'Lcom/bydmate/app/bench/'
$manifestMarkers = @('com.bydmate.app.bench.CONTROL', 'BenchControlReceiver', 'BenchEntryPoint')

$zip = [System.IO.Compression.ZipFile]::OpenRead($resolvedApk)
try {
    foreach ($entry in $zip.Entries) {
        $name = $entry.FullName
        if ($name -match '^com/bydmate/app/bench(/|$)') {
            $findings.Add("APK entry '$name' is a bench class/resource")
        }
        if ($name -match '^classes\d*\.dex$') {
            $bytes = Read-ZipEntryBytes -Entry $entry
            if (Test-BytesContain -Bytes $bytes -Text $dexMarker) {
                $findings.Add("DEX $name contains DEX descriptor '$dexMarker' (bench classes are present)")
            }
        }
        if ($name -eq 'AndroidManifest.xml') {
            $bytes = Read-ZipEntryBytes -Entry $entry
            foreach ($marker in $manifestMarkers) {
                if ((Test-BytesContain -Bytes $bytes -Text $marker) -or
                    (Test-BytesContain -Bytes $bytes -Text $marker -Encoding ([System.Text.Encoding]::Unicode))) {
                    $findings.Add("AndroidManifest.xml mentions '$marker'")
                }
            }
        }
    }
} finally {
    $zip.Dispose()
}

if ($findings.Count -eq 0) {
    Write-Host "OK: no bench classes in $resolvedApk" -ForegroundColor Green
    exit 0
}
Write-Host "FAIL: bench code found in $resolvedApk" -ForegroundColor Red
foreach ($finding in $findings) { Write-Host "  $finding" }
exit 1
