package com.bydmate.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Pure JVM test of the release-ordering comparator behind the update check.
// isNewerVersion is internal to this package with no Android or network dependencies.
class VersionComparatorTest {

    @Test
    fun `base-version bump wins - fork suffix must not collapse into segments`() {
        // Regression: the old split-raw-on-dot parse read "5.0.0-fork.1" as [5,0,1],
        // identical to "5.0.1-fork.1", so the next fork release compared equal forever.
        assertTrue(isNewerVersion("5.0.1-fork.1", "5.0.0-fork.1"))
    }

    @Test
    fun `fork-number bump wins on an equal base`() {
        assertTrue(isNewerVersion("5.0.0-fork.2", "5.0.0-fork.1"))
    }

    @Test
    fun `plain upstream tag does not displace a fork build`() {
        // A tag without -fork.N carries fork number 0; the APKs use different signing keys.
        assertFalse(isNewerVersion("5.0.0", "5.0.0-fork.1"))
    }

    @Test
    fun `identical versions are not newer`() {
        assertFalse(isNewerVersion("5.0.0-fork.1", "5.0.0-fork.1"))
    }

    @Test
    fun `leading v prefix is accepted`() {
        assertTrue(isNewerVersion("v5.0.1-fork.1", "5.0.0-fork.1"))
    }

    @Test
    fun `uppercase V prefix and surrounding whitespace are stripped`() {
        assertTrue(isNewerVersion("V5.0.1-fork.1", "5.0.0-fork.1"))
        assertTrue(isNewerVersion(" 5.0.1-fork.1 ", "5.0.0-fork.1"))
    }

    @Test
    fun `older remote base is not newer`() {
        assertFalse(isNewerVersion("4.7.1", "5.0.0"))
    }

    @Test
    fun `shorter remote still wins when its minor segment is higher`() {
        assertTrue(isNewerVersion("5.1", "5.0.9"))
    }

    @Test
    fun `longer remote with a trailing non-zero segment is newer`() {
        // Reaches past the local's segment count, so the zero-pad path decides it.
        assertTrue(isNewerVersion("5.0.0.1", "5.0.0-fork.1"))
    }

    @Test
    fun `longer local with a trailing segment is not displaced`() {
        assertFalse(isNewerVersion("5.1", "5.1.1"))
        assertFalse(isNewerVersion("5.1.0", "5.1"))
    }

    @Test
    fun `multi-digit base segments compare numerically, not as text`() {
        assertTrue(isNewerVersion("5.0.10", "5.0.9"))
        assertTrue(isNewerVersion("5.10.0", "5.9.0"))
    }

    @Test
    fun `multi-digit fork numbers compare numerically`() {
        assertTrue(isNewerVersion("5.0.0-fork.10", "5.0.0-fork.9"))
    }

    @Test
    fun `newer upstream base still displaces an older fork base`() {
        assertTrue(isNewerVersion("5.0.1", "5.0.0-fork.1"))
    }

    @Test
    fun `fork suffix never outweighs the base version`() {
        // The ".2" inside "-fork.2" belongs to the suffix and must not leak into base segments.
        assertFalse(isNewerVersion("5.0.0-fork.2", "5.0.1-fork.1"))
    }

    @Test
    fun `non-numeric pre-release without fork number is not newer`() {
        assertFalse(isNewerVersion("5.0.1-beta", "5.0.1"))
    }

    @Test
    fun `older fork number is not newer`() {
        assertFalse(isNewerVersion("5.0.0-fork.1", "5.0.0-fork.2"))
    }

    @Test
    fun `malformed remote never offers an update`() {
        // Fail closed: unparseable tags carry no segments and must not read as newer.
        assertFalse(isNewerVersion("", "5.0.0"))
        assertFalse(isNewerVersion("banana", "5.0.0"))
    }
}
