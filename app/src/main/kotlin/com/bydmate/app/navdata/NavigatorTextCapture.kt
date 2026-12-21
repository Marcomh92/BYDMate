package com.bydmate.app.navdata

/**
 * In-memory ring of navigator texts for the opt-in D4.4 diagnostic capture.
 *
 * The only production destination of captured values is [lines], which feeds the local
 * diagnostic dump; [entries] is a snapshot API for inspection and tests.
 * Nothing here logs, traces, persists or sends them. The holder owns the [AUTO_OFF_MS]
 * auto-off lazily in [isActive], so no timer or coroutine keeps it alive. All public
 * methods synchronize on one lock and every snapshot is a deep copy.
 */
internal object NavigatorTextCapture {
    /** Maximum entries in the ring; the oldest entry is dropped when it is full. */
    const val CAPACITY = 200

    /** Auto-off window after [start]: 15 minutes. */
    const val AUTO_OFF_MS = 900_000L

    /** Maximum texts kept per [record] call. */
    const val MAX_TEXTS_PER_ENTRY = 24

    /** Maximum characters kept per key and value. */
    const val MAX_TEXT_CHARS = 160

    private val LINE_BREAKS = Regex("[\\r\\n]+")

    /** One captured event: epoch timestamp, source tag and key/value texts. */
    data class Entry(val atMs: Long, val source: String, val texts: List<Pair<String, String>>)

    private val lock = Any()
    private val ring = ArrayDeque<Entry>(CAPACITY)
    private var enabled = false
    private var deadlineMs = 0L

    /** Clock seam for tests; [resetForTest] restores the default. */
    @Volatile internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /** Starts a fresh capture session: enables recording for [AUTO_OFF_MS] and clears the ring. */
    fun start() {
        synchronized(lock) {
            enabled = true
            deadlineMs = nowMs() + AUTO_OFF_MS
            ring.clear()
        }
    }

    /** Disables recording but keeps captured entries, so a post-auto-off dump still contains them. */
    fun stop() {
        synchronized(lock) { enabled = false }
    }

    /** Whether capture is on, lazily applying the [AUTO_OFF_MS] deadline once it has passed. */
    fun isActive(): Boolean = synchronized(lock) { isActiveLocked() }

    /**
     * Records one entry while capture is active. Returns false (dropping the texts) when
     * capture is off, caps the texts at [MAX_TEXTS_PER_ENTRY], folds each key and value to a
     * single line of at most [MAX_TEXT_CHARS] characters, and drops the oldest entry when the
     * ring is full.
     */
    fun record(source: String, texts: List<Pair<String, String>>): Boolean = synchronized(lock) {
        if (!isActiveLocked()) return@synchronized false
        val cleaned = texts.take(MAX_TEXTS_PER_ENTRY).map { (key, value) ->
            oneLine(key).take(MAX_TEXT_CHARS) to oneLine(value).take(MAX_TEXT_CHARS)
        }
        if (ring.size == CAPACITY) ring.removeFirst()
        ring.addLast(Entry(nowMs(), source, cleaned))
        true
    }

    /** Snapshot of the captured entries, oldest first, with deep-copied text lists. */
    fun entries(): List<Entry> = synchronized(lock) {
        ring.map { Entry(it.atMs, it.source, it.texts.toList()) }
    }

    /**
     * Snapshot of the dump lines: one `[atMs] source` header per entry followed by
     * two-space-indented `key=value` lines, oldest first, no blank lines. Settles the lazy
     * auto-off before rendering.
     */
    fun lines(): List<String> = synchronized(lock) {
        isActiveLocked()
        buildList {
            for (entry in ring) {
                add("[${entry.atMs}] ${entry.source}")
                entry.texts.forEach { (key, value) -> add("  $key=$value") }
            }
        }
    }

    /** Restores a clean, disabled holder with the default clock. */
    fun resetForTest() {
        synchronized(lock) {
            enabled = false
            deadlineMs = 0L
            ring.clear()
            nowMs = { System.currentTimeMillis() }
        }
    }

    private fun isActiveLocked(): Boolean {
        if (enabled && nowMs() >= deadlineMs) enabled = false
        return enabled
    }

    private fun oneLine(value: String): String = value.trim().replace(LINE_BREAKS, " ")
}
