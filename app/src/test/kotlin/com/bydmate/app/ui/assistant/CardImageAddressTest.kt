package com.bydmate.app.ui.assistant

import java.lang.reflect.Method
import java.net.InetAddress
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Address-classification contract behind `CardImageHostGuard.publicOnlyDns`: every special-use
 * IPv4 prefix and every blocked IPv6 range from the U3-B review is non-public, while the
 * addresses just outside each blocked prefix (the boundary neighbours) stay public. Addresses
 * are built from raw bytes, so no DNS or network is involved; the private classifier is invoked
 * reflectively (the CardWindowAnchorTest precedent for private seams) because the production
 * guard exposes no public address helper.
 */
class CardImageAddressTest {

    private val isPublicAddressMethod: Method =
        CardImageHostGuard::class.java
            .getDeclaredMethod("isPublicAddress", InetAddress::class.java)
            .apply { isAccessible = true }

    private fun isPublic(address: InetAddress): Boolean =
        isPublicAddressMethod.invoke(CardImageHostGuard, address) as Boolean

    private fun ipv4(parts: List<Int>): InetAddress =
        InetAddress.getByAddress(ByteArray(parts.size) { parts[it].toByte() })

    private fun ipv6(groups: List<Int>): InetAddress =
        InetAddress.getByAddress(ByteArray(16) { index ->
            val group = groups[index / 2]
            if (index % 2 == 0) (group shr 8).toByte() else (group and 0xFF).toByte()
        })

    @Test
    fun `special-use ipv4 prefixes are not public`() {
        val blocked = listOf(
            listOf(0, 1, 2, 3),
            listOf(10, 0, 0, 1),
            listOf(100, 64, 0, 1),
            listOf(100, 127, 255, 255),
            listOf(127, 0, 0, 1),
            listOf(127, 5, 6, 7),
            listOf(169, 254, 1, 1),
            listOf(172, 16, 0, 1),
            listOf(172, 31, 255, 255),
            listOf(192, 0, 0, 1),
            listOf(192, 0, 2, 1),
            listOf(192, 88, 99, 1),
            listOf(192, 168, 0, 1),
            listOf(198, 18, 0, 1),
            listOf(198, 19, 255, 255),
            listOf(198, 51, 100, 1),
            listOf(203, 0, 113, 1),
            listOf(224, 0, 0, 1),
            listOf(239, 255, 255, 255),
            listOf(240, 0, 0, 1),
            listOf(255, 255, 255, 255),
        )
        for (parts in blocked) {
            assertFalse("expected non-public for $parts", isPublic(ipv4(parts)))
        }
    }

    @Test
    fun `public ipv4 addresses and prefix boundary neighbours are public`() {
        val allowed = listOf(
            listOf(8, 8, 8, 8),
            listOf(1, 1, 1, 1),
            listOf(100, 63, 255, 255),
            listOf(100, 128, 0, 1),
            listOf(172, 15, 255, 255),
            listOf(172, 32, 0, 1),
            listOf(192, 0, 1, 1),
            listOf(192, 0, 3, 1),
            listOf(192, 88, 100, 1),
            listOf(198, 17, 255, 255),
            listOf(198, 20, 0, 1),
            listOf(203, 0, 114, 1),
            listOf(223, 255, 255, 255),
        )
        for (parts in allowed) {
            assertTrue("expected public for $parts", isPublic(ipv4(parts)))
        }
    }

    @Test
    fun `special-use ipv6 ranges are not public`() {
        val blocked = listOf(
            listOf(0, 0, 0, 0, 0, 0, 0, 0),
            listOf(0, 0, 0, 0, 0, 0, 0, 1),
            listOf(0, 0, 0, 0, 0, 0, 0x7f00, 1),
            listOf(0, 0, 0, 0, 0, 0xffff, 0x7f00, 1),
            listOf(0, 0, 0, 0, 0, 0xffff, 0x0a00, 1),
            listOf(0x64, 0xff9b, 0, 0, 0, 0, 0x0808, 0x0808),
            listOf(0x2001, 0x0db8, 0, 0, 0, 0, 0, 1),
            listOf(0x2001, 0x0db8, 0xffff, 0xffff, 0, 0, 0, 0),
            listOf(0xfc00, 0, 0, 0, 0, 0, 0, 1),
            listOf(0xfd12, 0x3456, 0, 0, 0, 0, 0, 1),
            listOf(0xfe80, 0, 0, 0, 0, 0, 0, 1),
            listOf(0xff02, 0, 0, 0, 0, 0, 0, 1),
        )
        for (groups in blocked) {
            assertFalse("expected non-public for $groups", isPublic(ipv6(groups)))
        }
    }

    @Test
    fun `public ipv6 addresses and range boundary neighbours are public`() {
        val allowed = listOf(
            listOf(0x2001, 0x4860, 0x4860, 0, 0, 0, 0, 0x8888),
            listOf(0x2606, 0x4700, 0x4700, 0, 0, 0, 0, 0x1111),
            listOf(0x2001, 0x0db9, 0, 0, 0, 0, 0, 1),
            listOf(0x64, 0xff9c, 0, 0, 0, 0, 0, 1),
            listOf(0xfb00, 0, 0, 0, 0, 0, 0, 1),
        )
        for (groups in allowed) {
            assertTrue("expected public for $groups", isPublic(ipv6(groups)))
        }
    }

    @Test
    fun `publicOnlyDns fails closed for loopback and documentation literals and returns public ones`() {
        // IP-literal arguments parse locally in the system resolver, so no network is touched.
        assertThrows(UnknownHostException::class.java) { CardImageHostGuard.publicOnlyDns.lookup("127.0.0.1") }
        assertThrows(UnknownHostException::class.java) { CardImageHostGuard.publicOnlyDns.lookup("::1") }
        assertThrows(UnknownHostException::class.java) { CardImageHostGuard.publicOnlyDns.lookup("2001:db8::1") }
        assertThrows(UnknownHostException::class.java) { CardImageHostGuard.publicOnlyDns.lookup("localhost") }
        assertEquals(
            listOf(InetAddress.getByName("8.8.8.8")),
            CardImageHostGuard.publicOnlyDns.lookup("8.8.8.8"),
        )
    }
}

/*
 * Logic Verified: the address classifier behind publicOnlyDns rejects every special-use IPv4
 * prefix (0/8, 10/8, 100.64/10, 127/8, 169.254/16, 172.16/12, 192.0.0/24, 192.0.2/24,
 * 192.88.99/24, 192.168/16, 198.18/15, 198.51.100/24, 203.0.113/24, 224/3 incl. 240/4 and
 * broadcast) and the blocked IPv6 ranges (::, ::1, ::/96, ::ffff:0:0/96, 64:ff9b::/96,
 * 2001:db8::/32, fc00::/7, fe80::/10 link-local, ff00::/8 multicast), while public addresses
 * and the neighbours just outside the CGNAT, private, benchmark, documentation and multicast
 * prefixes stay public. Addresses are raw-byte fixtures; no DNS is resolved.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none.
 * Review Status: pending dedicated test review.
 */
