package com.bydmate.app.service

/**
 * Returns true when [remote] is a later release than [local].
 *
 * Compares the dotted base version first, then the `-fork.N` pre-release number on a tie:
 * `5.0.1-fork.1` beats `5.0.0-fork.1`, and `5.0.0-fork.2` beats `5.0.0-fork.1`. A tag without a
 * `-fork.N` suffix carries fork number 0, so upstream's plain `5.0.0` cannot displace the fork's
 * `5.0.0-fork.1` — the two APKs carry different signing keys (ADR-009 D5/D7).
 *
 * Both arguments accept a leading `v`. Kept free of Android and network dependencies so the
 * release-ordering rules stay unit-testable.
 */
internal fun isNewerVersion(remote: String, local: String): Boolean {
    // The base version is everything before the pre-release marker. Splitting the raw string
    // instead would turn "0-fork" into a dropped segment and shift ".1" into the patch slot.
    fun baseSegments(raw: String): List<Int> =
        raw.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-')
            .split(".")
            .mapNotNull { it.toIntOrNull() }

    fun forkNumber(raw: String): Int {
        val preRelease = raw.trim().removePrefix("v").removePrefix("V").substringAfter('-', "")
        return preRelease.substringAfter("fork.", "").substringBefore('.').toIntOrNull() ?: 0
    }

    val r = baseSegments(remote)
    val l = baseSegments(local)
    for (i in 0 until maxOf(r.size, l.size)) {
        val rv = r.getOrElse(i) { 0 }
        val lv = l.getOrElse(i) { 0 }
        if (rv > lv) return true
        if (rv < lv) return false
    }
    return forkNumber(remote) > forkNumber(local)
}
