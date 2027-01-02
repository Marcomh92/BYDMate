package com.bydmate.app.helper

// Text handling of the audio monitor's dumps and log lines: what is masked, kept and cut.

// A binder transaction holds about 1 MB and a string takes 2 bytes per character.
internal const val AUDIO_DUMP_REPLY_MAX_CHARS = 200_000

/** The line [shExecBounded] ends its output with when the command ran out of time. */
internal val TIMEOUT_LINE = Regex("""\n\[timeout \d+ms]$""")

private const val NAME_MASK = "<device-name>"

// Shorter names would also be replaced inside unrelated words.
private const val MIN_REPEATED_NAME_CHARS = 3

private val MAC_ADDRESS = Regex(
    """(?<![0-9A-Za-z])(?:[0-9A-Fa-fXx*]{2}[:_-]){5}[0-9A-Fa-fXx*]{2}(?![0-9A-Za-z])""",
)

// International with "+", national with a leading 0 (with or without one separator), and bare
// 11-12 digit runs. Narrower than a general phone matcher on purpose: the dumps hold columns of
// numbers, frame counts and millisecond times that have to stay readable.
private val PHONE_LIKE = Regex(
    """(?<![\w.+])(\+\d(?:[ -]?\d){6,14}|0\d{8,14}|0\d{1,3}[ -]\d{6,8}|\d{11,12})(?![\w.])""",
)

// "name:", "mName=", "device name:", "alias=" and the like, but not "packageName=". The value runs
// to the next field or the end of the line, since a device name may hold any punctuation.
private val NAME_FIELD = Regex(
    """(?<![A-Za-z])((?:m?[Dd]evice|[Pp]roduct|[Ff]riendly|[Bb]luetooth|[Bb]t|[Pp]ort|m)?[ _]?""" +
        """(?:[Nn]ame|[Aa]lias)\s*[:=][ \t]*)(\S.*?)""" +
        """(?=\s*$|\s*[;|]|\s*[\]})]+\s*$|,\s*\w+\s*[:=]|""" +
        """,?\s+(?:addr(?:ess)?|codec\w*|sensorUuid|profiles|descriptors|type|role|encod\w*|sample\w*|id|uid|pid)\s*[:=])""",
)

// Audio policy port descriptions carry the name as a bare quoted string.
private val QUOTED_NAME_LINE = Regex("""Port ID|AUDIO_DEVICE_|;\s*"""")
private val QUOTED_NAME = Regex(""""(.*)"""")

private val BLUETOOTH_LINE = Regex("""(?i)bluetooth|a2dp|\bbt\b|\bbt_|_sco\b|\bsco\b|ble_|hearing.?aid""")

private val BUILTIN_DEVICE_LINE = Regex(
    """AUDIO_DEVICE_(OUT|IN)_(BUS|SPEAKER|EARPIECE|BUILTIN|BACK_MIC)|""" +
        """type:\s*(0x[0-9a-fA-F]+\s*\()?(bus|speaker|earpiece|mic|back_mic)\b""",
)

// A name made only of these words (or numbers) is the system's own, not somebody's device.
private val SYSTEM_NAME_WORDS = (
    "a a2dp aid alarm assistant audio audiodirectout audioin audiommapin audiommapout audiomix " +
        "audiooffload audioout back ble bluetooth bt buffer built builtin bus call capture car carkit " +
        "compress compressed deep default device direct earpiece echo fast fm front guidance hal hdmi " +
        "headphones headset hearing hi hifi in incall input kit latency line low media mic microphone mix " +
        "mixport mmap module music nav navigation none notification null offload out output pcm playback " +
        "port primary proxy raw record reference remote res ring ringtone rx safe sco sound speaker " +
        "stream submix surround system telephony tts tuner tx unknown usb voice voip volume wired"
    ).split(' ').toSet()
private val NUMBERED_WORD = Regex("""\d+[A-Fa-f]?|[A-Za-z]|(bus|mic|speaker)\d+""")
private val NAME_WORD_BREAK = Regex("""[^\p{L}\p{N}]+""")
private val PACKAGE_NAME = Regex("""[a-z][a-z0-9_]*(\.[A-Za-z0-9_]+){2,}""")

// `logcat -v time`: "MM-DD HH:MM:SS.mmm P/Tag     (  pid): message".
private val LOG_LINE = Regex("""^\d\d-\d\d [\d:.]+ [VDIWEF]/(.*?)\(\s*\d+\): (.*)$""")

// Matched against the tag, not the message, so that another app's text cannot pull its line in.
// AS.BtHelper is left out on purpose: it is Bluetooth profile handling.
private val AUDIO_LOG_TAG = Regex(
    listOf(
        """AS\.(AudioService|AudioDeviceBroker|AudioDeviceInventory|MediaFocusControl|FocusRequester)""",
        """AS\.(PlaybackActivityMon|RecordingActivityMon)""",
        "AudioService|AudioDeviceBroker|MediaFocusControl|AudioManager|AudioSystem|AudioTrack|AudioTrackShared",
        // Policy and flinger.
        "AudioPolicy[A-Za-z]*|APM[A-Za-z_:]*|AudioFlinger[A-Za-z:_]*|AudioMixer|FastMixer|FastThread",
        // HAL (Qualcomm names and generic ones).
        "audio_hw[A-Za-z0-9_.-]*|AHAL[A-Za-z0-9_.:-]*|audio_route|audio_platform|msm[0-9]+_platform",
        "[A-Za-z0-9_.]*[Aa]udio[A-Za-z0-9_.]*(HAL|Hal)[A-Za-z0-9_.]*|BYD[A-Za-z]*(Audio|Sound)[A-Za-z]*",
        // MCU volume, and whatever could name the parking radar or reverse warning sound.
        "[A-Za-z0-9_.]*(Volume|Radar|radar|Chime|Beep|Buzzer)[A-Za-z0-9_.]*",
        "[A-Za-z0-9_.]*(Reverse|Parking)[A-Za-z]*(Sound|Warn|Audio)[A-Za-z]*",
    ).joinToString("|"),
)

// These name the volume and voice mode calls under tags that are not known in advance.
private val AUDIO_LOG_MESSAGE = Regex("""setMCUVolume|setStreamVolumeIndex\(\) stream|mActiveStream|[Aa]utoVoice""")

// Written for every read of the monitor's own sampling; they push the lines that matter out.
private val OWN_POLLING_MESSAGE =
    Regex("""getStreamVolume, streamType is|isSpeakerphoneOn\(\)|isBluetoothScoOn\(\)""")

// A broad tag pattern (Volume) must not let a telephony or Bluetooth tag through. OutputCheck is
// our own report, which repeats earlier setMCUVolume lines.
private val EXCLUDED_LOG_TAG = Regex("[Bb]luetooth|Telecom|Telephony|Contact|Hfp|A2dp|Avrcp|OutputCheck")

// Room for the line that says a section was shortened.
private const val CUT_MARKER_CHARS = 64
private const val SECTION_HEAD_PERCENT = 60

// Sections of the three dumps, by how much they say about where sound goes now and why. The
// audio service's headings follow Android 13.
private const val TIER_ROUTING = 0
private const val TIER_OTHER = 1
private const val TIER_STATIC = 2
private val ROUTING_HEADER = Regex(
    """^\s*(-\s*)?(Outputs( dump| \(\d+\))|Inputs( dump| \(\d+\))|(Output|Input) \d+ dump|""" +
        """(Output|Input) thread |Available (output|input) devices|Audio ?[Pp]atches|""" +
        """Hardware [Pp]atches|Patches\b|Clients\b|Client list|""" +
        // Audio service: mode owner, focus, communication route, volumes, event logs, activity.
        """Audio mode|Mode owner|MediaFocusControl|(Multi )?Audio Focus|AudioDeviceBroker|""" +
        """Communication route|Computed Preferred communication|Active communication device|""" +
        """Stream volumes|mute affected|Ringer mode|Audio routes|Events? log:|Audio event log:|""" +
        """PlaybackActivityMonitor|Record(ing)?ActivityMonitor|[Pp]layback activity|[Rr]ecord(ing)? activity)""",
)
private val STATIC_HEADER = Regex(
    """^\s*(-\s*)?(HW Modules|Hardware modules|Module \d+|Streams dump|Volume (Groups|Curves|curves|Activities)|""" +
        """Product Strateg|Policy Engine|Total Effects|Registered effects|Effect libraries|Libraries|Surround|""" +
        """VOLUME GROUPS|Supported [Ss]ystem [Uu]sages|Spatial audio|Spatializer|Loaded sound effects|""" +
        """Sound ?[Ee]ffects|Loudness)""",
)

private class DumpSection(val tier: Int, val text: String)

/**
 * [text] without MAC addresses (`<mac>`), device names (`<device-name>`) and phone numbers
 * (`<number>`). Names of built-in and bus devices stay, as do all device types. A name field is
 * masked unless it consists of system words only or is a package name; a name masked on a
 * Bluetooth line is also masked wherever else it occurs.
 */
internal fun maskPrivateData(text: String): String {
    val bluetoothNames = mutableSetOf<String>()
    var masked = MAC_ADDRESS.replace(text, "<mac>")
        .split('\n')
        .joinToString("\n") { maskLineNames(it, bluetoothNames) }
    bluetoothNames.sortedByDescending { it.length }.forEach { masked = masked.replace(it, NAME_MASK) }
    return PHONE_LIKE.replace(masked, "<number>")
}

private fun maskLineNames(line: String, bluetoothNames: MutableSet<String>): String {
    val isBluetooth = BLUETOOTH_LINE.containsMatchIn(line)
    if (!isBluetooth && BUILTIN_DEVICE_LINE.containsMatchIn(line)) return line
    fun mask(value: String): String {
        val name = value.trim(' ', '"', '\'')
        if (name == NAME_MASK || isSystemName(name)) return value
        if (isBluetooth && name.length >= MIN_REPEATED_NAME_CHARS) bluetoothNames += name
        return NAME_MASK
    }
    val masked = NAME_FIELD.replace(line) { it.groupValues[1] + mask(it.groupValues[2]) }
    if (!QUOTED_NAME_LINE.containsMatchIn(line)) return masked
    return QUOTED_NAME.replace(masked) { "\"" + mask(it.groupValues[1]) + "\"" }
}

private fun isSystemName(name: String): Boolean {
    if (name.isEmpty() || PACKAGE_NAME.matches(name)) return true
    val words = name.split(NAME_WORD_BREAK).filter { it.isNotEmpty() }
    return words.isNotEmpty() && words.all { it.lowercase() in SYSTEM_NAME_WORDS || NUMBERED_WORD.matches(it) }
}

/**
 * The audio lines of a `logcat -v time` dump without those our own volume and route reads cause,
 * plus its `[timeout ...]` line when it has one.
 */
internal fun filterAudioLogLines(log: String): String =
    log.lineSequence().filter(::isAudioLogLine).joinToString("\n")

private fun isAudioLogLine(line: String): Boolean {
    if (line.startsWith("[timeout ")) return true
    val (tag, message) = LOG_LINE.find(line)?.destructured ?: return false
    if (EXCLUDED_LOG_TAG.containsMatchIn(tag) || OWN_POLLING_MESSAGE.containsMatchIn(message)) return false
    return AUDIO_LOG_TAG.matches(tag.trim()) || AUDIO_LOG_MESSAGE.containsMatchIn(message)
}

/**
 * [text] in at most [maxChars] characters, for a system dump. Room goes first to the sections on
 * mode, focus, routes, volumes, event logs, outputs, inputs, threads, clients and patches, then to
 * unrecognised text, and last to static tables; sections of equal rank share it, each losing its
 * middle. The last section never ranks as static, so the end of the dump stays. Every shortened or
 * dropped section leaves a `[cut: ...]` line, and a `[timeout ...]` line stays at the end.
 */
internal fun cutDump(text: String, maxChars: Int = AUDIO_DUMP_REPLY_MAX_CHARS): String {
    if (text.length <= maxChars) return text
    val timeoutLine = TIMEOUT_LINE.find(text)?.value.orEmpty()
    val sections = splitSections(text.removeSuffix(timeoutLine))
    val allowed = IntArray(sections.size)
    var room = (maxChars - timeoutLine.length - sections.size * CUT_MARKER_CHARS).coerceAtLeast(0)
    sections.indices.groupBy { sections[it].tier }.toSortedMap().values.forEach { sameTier ->
        // Smallest first, so that what they leave of their share goes to the larger ones.
        sameTier.sortedBy { sections[it].text.length }.forEachIndexed { done, index ->
            allowed[index] = minOf(sections[index].text.length, room / (sameTier.size - done))
            room -= allowed[index]
        }
    }
    val kept = sections.indices.joinToString("") { cutSection(sections[it].text, allowed[it]) }
    return kept.take((maxChars - timeoutLine.length).coerceAtLeast(0)) + timeoutLine
}

private fun splitSections(text: String): List<DumpSection> {
    val sections = mutableListOf<DumpSection>()
    var tier = TIER_OTHER
    var start = 0
    var lineStart = 0
    text.splitToSequence('\n').forEach { line ->
        val headerTier = when {
            ROUTING_HEADER.containsMatchIn(line) -> TIER_ROUTING
            STATIC_HEADER.containsMatchIn(line) -> TIER_STATIC
            else -> null
        }
        if (headerTier != null) {
            if (lineStart > start) sections += DumpSection(tier, text.substring(start, lineStart))
            tier = headerTier
            start = lineStart
        }
        lineStart += line.length + 1
    }
    // An unrecognised event log may follow the last static heading.
    sections += DumpSection(minOf(tier, TIER_OTHER), text.substring(start))
    return sections
}

private fun cutSection(section: String, maxChars: Int): String {
    if (section.length <= maxChars) return section
    val marker = "\n[cut: section of ${section.length} chars shortened]\n"
    val budget = maxChars - marker.length
    if (budget <= 0) return marker
    val headChars = budget * SECTION_HEAD_PERCENT / 100
    return section.take(headChars) + marker + section.takeLast(budget - headChars)
}

/** [text] in at most [maxChars] characters: its last whole lines, after a line saying older ones were left out. */
internal fun keepNewest(text: String, maxChars: Int = AUDIO_DUMP_REPLY_MAX_CHARS): String {
    if (text.length <= maxChars) return text
    val marker = "[cut: older lines left out]\n"
    return marker + text.takeLast((maxChars - marker.length).coerceAtLeast(0)).substringAfter('\n')
}
