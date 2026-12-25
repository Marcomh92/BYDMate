package com.bydmate.app.bench

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The bench lab uninstalls apps and clears their data, so it must never pick a real head unit
 * (link:H1). The real `Resolve-LabSerial` and `Assert-LabEmulator` functions are taken out of
 * `scripts/lab/lab.ps1` and run in PowerShell with a scripted `adb`; no real `adb` is involved.
 * Skipped when `pwsh` is not on the path.
 */
class LabDeviceGuardTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val labScript: File by lazy {
        generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .map { File(it, "scripts/lab/lab.ps1") }
            .first { it.isFile }
    }

    /** Runs the device choice; returns `chosen=<serial>` or `refused=<message>`. */
    private fun resolve(
        devices: List<String>,
        requested: String = "",
        labSerial: String = "",
        qemu: String = "",
    ): String {
        val script = File(folder.root, "resolve.ps1")
        script.writeText(HARNESS)
        val builder = ProcessBuilder("pwsh", "-NoProfile", "-NonInteractive", "-File", script.absolutePath)
            .redirectErrorStream(true)
        builder.environment().apply {
            put("LAB_SCRIPT", labScript.absolutePath)
            put("FAKE_DEVICES", (listOf("List of devices attached") + devices.map { "$it\tdevice" }).joinToString("\n"))
            put("FAKE_QEMU", qemu)
            put("REQUESTED", requested)
            put("LAB_SERIAL", labSerial)
        }
        val started = runCatching { builder.start() }
        assumeTrue("pwsh is needed to run the lab script", started.isSuccess)
        val process = started.getOrThrow()
        assertTrue("pwsh did not finish", process.waitFor(60, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText().trim()
        assertEquals(output, 0, process.exitValue())
        return output
    }

    @Test
    fun `the only online device being a head unit is refused`() {
        val result = resolve(listOf("HEADUNIT123"))
        assertTrue(result, result.startsWith("refused=No online Android emulator"))
    }

    @Test
    fun `a head unit named by argument or LAB_SERIAL is refused`() {
        for (result in listOf(
            resolve(listOf("HEADUNIT123"), requested = "HEADUNIT123"),
            resolve(listOf("HEADUNIT123"), labSerial = "HEADUNIT123"),
        )) {
            assertTrue(result, result.startsWith("refused=") && result.contains("is not an emulator"))
        }
    }

    @Test
    fun `an emulator is chosen next to a head unit, and a networked one by its qemu property`() {
        assertEquals("chosen=emulator-5554", resolve(listOf("HEADUNIT123", "emulator-5554")))
        assertEquals(
            "chosen=127.0.0.1:5555",
            resolve(listOf("127.0.0.1:5555"), requested = "127.0.0.1:5555", qemu = "1"),
        )
    }

    private companion object {
        val HARNESS = """
            ${'$'}ErrorActionPreference = 'Stop'
            Set-StrictMode -Version Latest
            ${'$'}ast = [System.Management.Automation.Language.Parser]::ParseFile(${'$'}env:LAB_SCRIPT, [ref]${'$'}null, [ref]${'$'}null)
            foreach (${'$'}name in 'Resolve-LabSerial', 'Assert-LabEmulator') {
                ${'$'}found = ${'$'}ast.FindAll({ param(${'$'}n) ${'$'}n -is [System.Management.Automation.Language.FunctionDefinitionAst] }, ${'$'}true) |
                    Where-Object { ${'$'}_.Name -eq ${'$'}name }
                . ([scriptblock]::Create(${'$'}found.Extent.Text))
            }
            function Invoke-AdbCall { param([string[]]${'$'}Arguments, [int]${'$'}TimeoutSec) [pscustomobject]@{ Output = ${'$'}env:FAKE_DEVICES; ExitCode = 0 } }
            function Invoke-AdbShell { param([string]${'$'}Serial, [string]${'$'}Command, [switch]${'$'}AllowFail, [int]${'$'}TimeoutSec) return "${'$'}env:FAKE_QEMU" }
            try { "chosen=${'$'}(Resolve-LabSerial -Requested "${'$'}env:REQUESTED")" } catch { "refused=${'$'}(${'$'}_.Exception.Message)" }
        """.trimIndent()
    }
}
