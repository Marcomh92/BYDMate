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
    /** Maximum entries in the ring; overflow follows the pinning and eviction order of [record]. */
    const val CAPACITY = 200

    /**
     * How many of the oldest entries per source stay pinned; unpinned entries are evicted first,
     * so the first snapshots of a source survive a long flood of later updates from that source.
     */
    const val PINNED_PER_SOURCE = 10

    /** Auto-off window after [start]: 15 minutes. */
    const val AUTO_OFF_MS = 900_000L

    /** Maximum texts kept per [record] call. */
    const val MAX_TEXTS_PER_ENTRY = 24

    /** Maximum characters kept per key and value. */
    const val MAX_TEXT_CHARS = 160

    /** Source tag of the accessibility summary-panel texts, evicted ahead of other sources. */
    const val SOURCE_A11Y_PANEL = "a11y_panel_texts"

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
     * Records one entry while capture is active, capping the texts at [MAX_TEXTS_PER_ENTRY] and
     * folding each key and value to a single line of at most [MAX_TEXT_CHARS] characters.
     *
     * Returns true only when the entry was appended. Returns false when capture is off, and for
     * a snapshot whose cleaned texts equal an existing entry of the same [source]; such a
     * duplicate neither appends nor evicts, and sources are deduplicated independently of each
     * other. [start] clears the ring, so a snapshot can record again after a restart.
     *
     * The first [PINNED_PER_SOURCE] entries of each source, counted oldest first, are pinned so
     * route-start snapshots survive a flood of later updates from the same source. When the ring
     * is full, the oldest unpinned [SOURCE_A11Y_PANEL] entry is evicted if one is present
     * (notification entries outrank a11y entries), otherwise the oldest unpinned entry, and only
     * when every entry is pinned the oldest entry overall; the remaining entries keep their
     * chronological order.
     */
    fun record(source: String, texts: List<Pair<String, String>>): Boolean = synchronized(lock) {
        if (!isActiveLocked()) return@synchronized false
        val cleaned = texts.take(MAX_TEXTS_PER_ENTRY).map { (key, value) ->
            oneLine(key).take(MAX_TEXT_CHARS) to oneLine(value).take(MAX_TEXT_CHARS)
        }
        if (ring.any { it.source == source && it.texts == cleaned }) return@synchronized false
        if (ring.size >= CAPACITY) evictOldestLocked()
        ring.addLast(Entry(nowMs(), source, cleaned))
        true
    }

    /**
     * Frees one slot: the oldest unpinned a11y panel entry first so notification entries survive,
     * else the oldest unpinned entry, and the oldest entry overall only when all are pinned.
     *
     * An entry is pinned while it is among the first [PINNED_PER_SOURCE] entries of its own
     * source counted oldest first, so the ring is scanned in chronological order.
     */
    private fun evictOldestLocked() {
        val seenPerSource = HashMap<String, Int>()
        var a11yIndex: Int? = null
        var unpinnedIndex: Int? = null
        for (index in ring.indices) {
            val entry = ring[index]
            val occurrence = seenPerSource[entry.source] ?: 0
            seenPerSource[entry.source] = occurrence + 1
            val isUnpinned = occurrence >= PINNED_PER_SOURCE
            if (isUnpinned && unpinnedIndex == null) unpinnedIndex = index
            if (isUnpinned && a11yIndex == null && entry.source == SOURCE_A11Y_PANEL) a11yIndex = index
        }
        ring.removeAt(a11yIndex ?: unpinnedIndex ?: 0)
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
