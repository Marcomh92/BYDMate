#!/usr/bin/env pwsh
<#
.SYNOPSIS
Builds the lab's message sender (package com.whatsapp) with the SDK build tools, without Gradle.

.DESCRIPTION
Prints the APK path. The app is only for the emulator lab: lab.ps1 installs it on an emulator and
nothing else in the project uses it. Needs the Android SDK, a JDK (JAVA_HOME or javac on PATH) and
the standard debug keystore.
#>
param([Parameter(Mandatory)][string]$OutputDir)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Invoke-Tool {
    param([string]$Path, [string[]]$Arguments)
    $output = & $Path @Arguments 2>&1
    if ($LASTEXITCODE -ne 0) { throw "$(Split-Path -Leaf $Path) failed: $($output -join "`n")" }
}

$sdk = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path ([Environment]::GetFolderPath('LocalApplicationData')) 'Android/Sdk')) |
    Where-Object { $_ -and (Test-Path -LiteralPath $_) } | Select-Object -First 1
if (-not $sdk) { throw 'Android SDK not found. Set ANDROID_HOME.' }
$tools = (Get-ChildItem (Join-Path $sdk 'build-tools') -Directory | Sort-Object { [version]($_.Name -replace '[^\d.].*$') } | Select-Object -Last 1).FullName
$androidJar = Join-Path $sdk 'platforms/android-34/android.jar'
if (-not (Test-Path -LiteralPath $androidJar)) { throw 'SDK platform android-34 is not installed.' }
$exe = if ($IsWindows) { '.exe' } else { '' }
$bat = if ($IsWindows) { '.bat' } else { '' }
$javac = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin/javac$exe" } else { 'javac' }
$keystore = Join-Path $HOME '.android/debug.keystore'
if (-not (Test-Path -LiteralPath $keystore)) { throw "The debug keystore is missing: $keystore. Any Android debug build creates it." }

$work = Join-Path $OutputDir 'sender-build'
if (Test-Path -LiteralPath $work) { Remove-Item -Recurse -Force -LiteralPath $work }
$classes = New-Item -ItemType Directory -Force -Path (Join-Path $work 'classes')
$unaligned = Join-Path $work 'unaligned.apk'
$apk = Join-Path $OutputDir 'lab-sender.apk'

Invoke-Tool (Join-Path $tools "aapt2$exe") @('link', '-o', $unaligned, '-I', $androidJar, '--manifest', (Join-Path $PSScriptRoot 'AndroidManifest.xml'))
$sources = @(Get-ChildItem (Join-Path $PSScriptRoot 'src') -Recurse -Filter '*.java' | ForEach-Object FullName)
Invoke-Tool $javac (@('-source', '11', '-target', '11', '-Xlint:-options', '-encoding', 'UTF-8', '-cp', $androidJar, '-d', $classes.FullName) + $sources)
$classFiles = @(Get-ChildItem $classes -Recurse -Filter '*.class' | ForEach-Object FullName)
Invoke-Tool (Join-Path $tools "d8$bat") (@('--min-api', '29', '--lib', $androidJar, '--output', $work) + $classFiles)

Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($unaligned, 'Update')
try {
    [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, (Join-Path $work 'classes.dex'), 'classes.dex')
} finally {
    $zip.Dispose()
}
Invoke-Tool (Join-Path $tools "zipalign$exe") @('-f', '4', $unaligned, $apk)
Invoke-Tool (Join-Path $tools "apksigner$bat") @('sign', '--ks', $keystore, '--ks-pass', 'pass:android', '--ks-key-alias', 'androiddebugkey', $apk)
Remove-Item -Recurse -Force -LiteralPath $work
Write-Output $apk
