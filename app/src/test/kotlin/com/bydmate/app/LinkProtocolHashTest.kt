package com.bydmate.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * SET-21 (plan `plans/assistant-v3-production-readiness-plan.md`): the BYDMate Link
 * Protocol contract hash must survive a Windows checkout, and this test recomputes it.
 *
 * Logic verified: SHA-256 recomputed over the contract block in `docs/LINK_PROTOCOL.md`
 * — from the first byte of the BEGIN marker line to the last byte of the END marker line,
 * without a final line break, with line endings normalized to LF (LP.13) — equals the
 * contracted digest. `.gitattributes` pins the file to LF endings so CRLF conversion
 * cannot change the hash. A worktree checkout that still carries CRLF bytes (the
 * `.gitattributes` pin only takes effect on a fresh checkout) hashes identically once
 * normalized.
 * Bugs documented: none.
 */
class LinkProtocolHashTest {

    private fun repoFile(repoRelative: String): File {
        val roots = mutableListOf<File>()
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            val current = dir ?: return@repeat
            roots += current
            dir = current.parentFile
        }
        roots += File("app")
        for (root in roots) {
            val direct = File(root, repoRelative)
            if (direct.isFile) return direct
        }
        error("cannot locate $repoRelative from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `SET-21 LINK_PROTOCOL hash recomputes to the contracted digest`() {
        // LP.13: the hash covers the bytes from the first byte of the BEGIN line to the
        // last byte of the END line, without a final line break, as UTF-8 with LF endings.
        val beginMarker =
            "<!-- BYDMATE-LINK-CONTRACT v1.1 BEGIN: identical in both plans; change it only as LP.13 says -->"
        val endMarker = "<!-- BYDMATE-LINK-CONTRACT v1.1 END -->"
        val normalized = repoFile("docs/LINK_PROTOCOL.md").readText(Charsets.UTF_8)
            .replace("\r\n", "\n")
        val beginIndex = normalized.indexOf(beginMarker)
        val endIndex = normalized.indexOf(endMarker)
        assertTrue("BEGIN marker not found in docs/LINK_PROTOCOL.md", beginIndex >= 0)
        assertTrue(
            "END marker not found after BEGIN in docs/LINK_PROTOCOL.md",
            endIndex >= beginIndex,
        )
        val block = normalized.substring(beginIndex, endIndex + endMarker.length)
        val bytes = block.toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

        assertEquals(
            "fb83acd64a7a3ae89c38844653da55a7684760e1fc7818423f45095ee61dc4f5",
            digest,
        )
    }

    @Test
    fun `SET-21 gitattributes pins LINK_PROTOCOL to LF endings`() {
        val attributes = repoFile(".gitattributes").readText()
        assertTrue(
            attributes.contains("docs/LINK_PROTOCOL.md text eol=lf"),
        )
    }
}
