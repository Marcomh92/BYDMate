package com.bydmate.app.ui.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Syntax contract of [CardImageHostGuard.allowedHttpUrl]: only absolute http(s) URLs on
 * hostname hosts pass, a pinned required host must match, URLs with userinfo are rejected,
 * and every IP-literal or numeric host form (dotted, single-integer, hex, octal, short IPv4,
 * bracketed IPv6) is rejected before any DNS lookup or connection. OkHttp does not numerically
 * canonicalize hosts (IDN only), so the rejection is syntactic in the guard itself. Public IP
 * literals are rejected too: the policy is hostname-only, with resolved addresses validated
 * later by `publicOnlyDns` at connect time.
 */
class CardImageHostGuardTest {

    @Test
    fun `allowedHttpUrl accepts http and https hostname urls`() {
        val accepted = listOf(
            "http://example.com/cat.jpg" to "example.com",
            "https://cdn.example.com/images/cat.jpg?size=large#top" to "cdn.example.com",
            "http://EXAMPLE.com:8080/cat.jpg" to "example.com",
            "https://123.example.com/cat.jpg" to "123.example.com",
            "https://example.123/cat.jpg" to "example.123",
            "http://example.co.uk/cat.jpg" to "example.co.uk",
        )
        for ((raw, expectedHost) in accepted) {
            val url = CardImageHostGuard.allowedHttpUrl(raw, requiredHost = null)
            assertNotNull("expected acceptance for $raw", url)
            assertEquals("host of $raw", expectedHost, url?.host)
        }
    }

    @Test
    fun `allowedHttpUrl accepts when the required host matches case-insensitively`() {
        assertNotNull(
            CardImageHostGuard.allowedHttpUrl("https://Example.COM/cat.jpg", requiredHost = "example.com"),
        )
        assertNotNull(
            // The redirect pin compares hosts only; a port or scheme hop on the same host passes here.
            CardImageHostGuard.allowedHttpUrl("http://example.com:8443/cat.jpg", requiredHost = "EXAMPLE.com"),
        )
    }

    @Test
    fun `allowedHttpUrl rejects a mismatching required host`() {
        val rejected = listOf(
            "https://other.example.com/cat.jpg" to "example.com",
            "https://example.com.evil.com/cat.jpg" to "example.com",
            "https://example.com/cat.jpg" to "cdn.example.com",
        )
        for ((raw, requiredHost) in rejected) {
            assertNull(
                "expected rejection for $raw pinned to $requiredHost",
                CardImageHostGuard.allowedHttpUrl(raw, requiredHost = requiredHost),
            )
        }
        // Even a matching required host cannot rescue an IP-literal URL.
        assertNull(CardImageHostGuard.allowedHttpUrl("http://127.0.0.1/cat.jpg", requiredHost = "127.0.0.1"))
    }

    @Test
    fun `allowedHttpUrl rejects every non-http scheme`() {
        // OkHttp's parser already refuses non-http(s) schemes, so these pin the combined
        // parser+guard behaviour rather than the guard's scheme line in isolation.
        val rejected = listOf(
            "file:///etc/passwd",
            "ftp://example.com/cat.jpg",
            "ws://example.com/cat.jpg",
            "wss://example.com/cat.jpg",
            "javascript:alert(1)",
            "data:image/png;base64,iVBORw0KGgo=",
            "intent://example.com/cat.jpg",
            "content://media/external/images/1",
        )
        for (raw in rejected) {
            assertNull("expected rejection for $raw", CardImageHostGuard.allowedHttpUrl(raw, requiredHost = null))
        }
    }

    @Test
    fun `allowedHttpUrl rejects blank schemeless and malformed urls`() {
        val rejected = listOf(
            "",
            "   ",
            "example.com/cat.jpg",
            "/cat.jpg",
            "//example.com/cat.jpg",
            "http://",
            "https://:8080/cat.jpg",
            "http://exa mple.com/cat.jpg",
        )
        for (raw in rejected) {
            assertNull("expected rejection for '$raw'", CardImageHostGuard.allowedHttpUrl(raw, requiredHost = null))
        }
    }

    @Test
    fun `allowedHttpUrl rejects dotted ipv4 literals including public ones`() {
        val rejected = listOf(
            "http://127.0.0.1/cat.jpg",
            "http://127.0.0.1./cat.jpg",
            "http://10.0.0.1/cat.jpg",
            "http://192.168.1.5/cat.jpg",
            "http://172.16.0.9/cat.jpg",
            "http://169.254.169.254/latest/meta-data/",
            "http://0.0.0.0/cat.jpg",
            "http://8.8.8.8/cat.jpg",
            "https://1.1.1.1/cat.jpg",
        )
        for (raw in rejected) {
            assertNull("expected rejection for $raw", CardImageHostGuard.allowedHttpUrl(raw, requiredHost = null))
        }
    }

    @Test
    fun `allowedHttpUrl rejects every numeric ipv4 bypass form syntactically`() {
        // OkHttp leaves numeric hosts uncanonicalized (IDN only), so the guard itself rejects
        // them: all-digits/dots hosts (single-integer decimal/octal, short and dotted forms)
        // and dotted labels that are each decimal or 0x-hex (the U3-B SSRF bypass regression).
        val rejected = listOf(
            "http://2130706433/cat.jpg",
            "http://2852039166/cat.jpg",
            "http://017700000001/cat.jpg",
            "http://0x7f000001/cat.jpg",
            "http://0X7F000001/cat.jpg",
            "http://127.1/cat.jpg",
            "http://0177.0.0.1/cat.jpg",
            "http://0x7f.0.0.1/cat.jpg",
            "http://0x7f.1/cat.jpg",
            "http://127.0x1/cat.jpg",
            "http://1.2.3.4.5/cat.jpg",
        )
        for (raw in rejected) {
            assertNull("expected rejection for $raw", CardImageHostGuard.allowedHttpUrl(raw, requiredHost = null))
        }
    }

    @Test
    fun `allowedHttpUrl rejects ipv6 literals in every bracketed form`() {
        val rejected = listOf(
            "http://[::1]/cat.jpg",
            "http://[::]/cat.jpg",
            "http://[fe80::1]/cat.jpg",
            "http://[fc00::1]/cat.jpg",
            "http://[fd12:3456::1]/cat.jpg",
            "http://[::ffff:127.0.0.1]/cat.jpg",
            "http://[2001:db8::1]/cat.jpg",
            "http://[2001:4860:4860::8888]/cat.jpg",
            "http://[fe80::1%25eth0]/cat.jpg",
        )
        for (raw in rejected) {
            assertNull("expected rejection for $raw", CardImageHostGuard.allowedHttpUrl(raw, requiredHost = null))
        }
    }

    @Test
    fun `allowedHttpUrl rejects urls carrying userinfo`() {
        val rejected = listOf(
            "https://user:secret@example.com/cat.jpg",
            "https://user@example.com/cat.jpg",
            "https://:secret@example.com/cat.jpg",
        )
        for (raw in rejected) {
            assertNull("expected rejection for $raw", CardImageHostGuard.allowedHttpUrl(raw, requiredHost = null))
        }
    }
}

/*
 * Logic Verified: allowedHttpUrl accepts absolute http/https hostname URLs (host lowercased by
 * OkHttp IDN handling, ports/paths/queries ignored by the host pin), requires an exact
 * case-insensitive host match when requiredHost is given, rejects userinfo URLs, non-http
 * schemes (via the OkHttp parser plus the guard) and blank/schemeless/malformed input, and
 * rejects syntactically - without any DNS resolution - dotted, single-integer, hex, octal and
 * short IPv4 forms plus bracketed/compressed/mapped IPv6 literals, including public literals
 * and a literal that matches the required host.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none.
 * Review Status: pending dedicated test review.
 */
