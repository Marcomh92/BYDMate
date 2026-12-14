package com.bydmate.app.voice

import com.bydmate.app.R

enum class TtsGender { MALE, FEMALE }

/** PIPER voices are single-speaker sherpa-onnx archives (model + tokens.txt +
 *  espeak-ng-data). VITS_MULTI is a single multispeaker archive (model +
 *  tokens.txt + stress.tsv, no espeak-ng-data) shared by several [TtsVoice]s
 *  that differ only by [TtsVoice.speakerId]. SUPERTONIC is a single
 *  multispeaker archive (4 onnx + tts.json + unicode_indexer.bin + voice.bin,
 *  no tokens.txt). */
enum class TtsVoiceEngine { PIPER, VITS_MULTI, SUPERTONIC }

/** Upstream quality tier of an offline voice; available for a UI grouping by tier. */
enum class TtsVoiceQuality { LOW, MEDIUM, HIGH }

/** One downloadable offline TTS voice. [id] is the pref value + UI key.
 *  [modelDirId] is the on-disk dir under filesDir/tts/<modelDirId> and the
 *  archive filename -- several voices can share one [modelDirId] (a
 *  multispeaker archive), selected apart by [speakerId] at synthesis time.
 *  [archiveRevision] goes up when [url] starts serving a different archive: an
 *  install holding an older revision fetches the new one (TtsModelManager.isOutdated).
 *  Voices sharing a [modelDirId] share one revision.
 *  [sha256] is checked against the downloaded archive before it is unpacked when
 *  non-blank (the rdh fp32 archive publishes no checksum). [licence] records the
 *  upstream model-card terms where verified; blank means not recorded yet. NC/ND
 *  variants are rejected by the catalog guard test. */
data class TtsVoice(
    val id: String,
    val labelRes: Int,
    val url: String,
    val gender: TtsGender,
    val engine: TtsVoiceEngine,
    val modelDirId: String,
    val speakerId: Int,
    val sizeMb: Int,
    val archiveRevision: Int = 1,
    val languages: Set<String> = setOf("ru"),
    val quality: TtsVoiceQuality = TtsVoiceQuality.MEDIUM,
    val licence: String = "",
    val sha256: String = "",
) {
    fun speaks(language: VoiceLanguage): Boolean = language.code in languages
}

/** The 6 Russian voices offered in Settings: 3 single-speaker piper archives
 *  (dmitri, ruslan, irina), 1 speaker (alena) of the VITS multispeaker
 *  archive, and 2 speakers (mark, sofia) of the Supertonic archive. */
object TtsVoiceCatalog {
    private val SUPERTONIC_LANGUAGES: Set<String> =
        setOf("ru", "en", "es", "pl", "ro", "uk", "ar", "de", "tr")

    private const val VITS_MULTI_URL =
        "https://github.com/AndyShaman/BYDMate/releases/download/tts-voices-v1/vits-ru-multi.tar.bz2"
    /** Piper 1.5 Dmitri (rhasspy 2026-11-12), repacked for sherpa-onnx 1.13.3: its five
     *  multi-char vowel-cluster tokens are dropped, since 1.13.3 fails to read them. */
    private const val DMITRI_URL =
        "https://github.com/AndyShaman/BYDMate/releases/download/tts-voices-v2/vits-piper-ru_RU-dmitri-medium-int8.tar.bz2"
    private const val SUPERTONIC_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2"

    // Dutch Piper voices: single-speaker nl archives that ship their own espeak-ng-data/.
    // Provenance verified against the upstream rhasspy/piper-voices MODEL_CARDs (2026-12-14):
    // pim, alex and ronnie are CC0 voices finetuned from the CC0 rdh base; nathalie is
    // finetuned from the Hi-Fi TTS base (CC0 dataset, attribution noted); rdh itself is a
    // from-scratch CC0 voice whose int8 archive was never published (only the 67 MB fp32
    // medium), so it carries no sha256. dii (BY-NC-ND) and the NC-lineage MLS lows are
    // deliberately absent.
    private const val NL_PIM_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-nl_NL-pim-medium-int8.tar.bz2"
    private const val NL_NATHALIE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-nl_BE-nathalie-medium-int8.tar.bz2"
    private const val NL_ALEX_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-nl_NL-alex-medium-int8.tar.bz2"
    private const val NL_RONNIE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-nl_NL-ronnie-medium-int8.tar.bz2"
    private const val NL_RDH_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-nl_BE-rdh-medium.tar.bz2"

    private const val NL_PIM_SHA256 =
        "10433635e34020dced7067b84880c2c7b91c1b9b861e9be8b1a832ead891880e"
    private const val NL_NATHALIE_SHA256 =
        "f2cdeb555eacbdd053e5d63c4d0120464161a962f9fe3bf9aac47ecc57ac90ac"
    private const val NL_ALEX_SHA256 =
        "ea4f024bf5e113435d70d828586b9f7153100d8365eb8d93236ccaf069045bb9"
    private const val NL_RONNIE_SHA256 =
        "eb16022c9c8ee48b75dc833e8a8b04e08730929ea68cde9b67e2dc712f988978"

    val ALL: List<TtsVoice> = listOf(
        TtsVoice(
            id = "dmitri", labelRes = R.string.settings_tts_voice_dmitri, url = DMITRI_URL,
            gender = TtsGender.MALE, engine = TtsVoiceEngine.PIPER,
            modelDirId = "dmitri", speakerId = 0, sizeMb = 21, archiveRevision = 2,
        ),
        TtsVoice(
            id = "alena", labelRes = R.string.settings_tts_voice_alena, url = VITS_MULTI_URL,
            gender = TtsGender.FEMALE, engine = TtsVoiceEngine.VITS_MULTI,
            modelDirId = "vits-ru-multi", speakerId = 0, sizeMb = 18,
        ),
        TtsVoice(
            id = "ruslan", labelRes = R.string.settings_tts_voice_ruslan, url = urlFor("ruslan"),
            gender = TtsGender.MALE, engine = TtsVoiceEngine.PIPER,
            modelDirId = "ruslan", speakerId = 0, sizeMb = 21,
        ),
        TtsVoice(
            id = "irina", labelRes = R.string.settings_tts_voice_irina, url = urlFor("irina"),
            gender = TtsGender.FEMALE, engine = TtsVoiceEngine.PIPER,
            modelDirId = "irina", speakerId = 0, sizeMb = 21,
        ),
        TtsVoice(
            id = "mark", labelRes = R.string.settings_tts_voice_mark, url = SUPERTONIC_URL,
            gender = TtsGender.MALE, engine = TtsVoiceEngine.SUPERTONIC,
            modelDirId = "supertonic-ru", speakerId = 7, sizeMb = 145,
            languages = SUPERTONIC_LANGUAGES, licence = "OpenRAIL-M",
        ),
        TtsVoice(
            id = "sofia", labelRes = R.string.settings_tts_voice_sofia, url = SUPERTONIC_URL,
            gender = TtsGender.FEMALE, engine = TtsVoiceEngine.SUPERTONIC,
            modelDirId = "supertonic-ru", speakerId = 3, sizeMb = 145,
            languages = SUPERTONIC_LANGUAGES, licence = "OpenRAIL-M",
        ),
        TtsVoice(
            id = "pim", labelRes = R.string.settings_tts_voice_pim, url = NL_PIM_URL,
            gender = TtsGender.MALE, engine = TtsVoiceEngine.PIPER,
            modelDirId = "nl-pim", speakerId = 0, sizeMb = 21,
            languages = setOf("nl"), quality = TtsVoiceQuality.MEDIUM,
            licence = "CC0-1.0", sha256 = NL_PIM_SHA256,
        ),
        TtsVoice(
            id = "nathalie", labelRes = R.string.settings_tts_voice_nathalie, url = NL_NATHALIE_URL,
            gender = TtsGender.FEMALE, engine = TtsVoiceEngine.PIPER,
            modelDirId = "nl-nathalie", speakerId = 0, sizeMb = 21,
            languages = setOf("nl"), quality = TtsVoiceQuality.MEDIUM,
            licence = "CC0-1.0; attribution: Hi-Fi TTS", sha256 = NL_NATHALIE_SHA256,
        ),
        TtsVoice(
            id = "alex", labelRes = R.string.settings_tts_voice_alex, url = NL_ALEX_URL,
            gender = TtsGender.MALE, engine = TtsVoiceEngine.PIPER,
            modelDirId = "nl-alex", speakerId = 0, sizeMb = 21,
            languages = setOf("nl"), quality = TtsVoiceQuality.MEDIUM,
            licence = "CC0-1.0", sha256 = NL_ALEX_SHA256,
        ),
        TtsVoice(
            id = "ronnie", labelRes = R.string.settings_tts_voice_ronnie, url = NL_RONNIE_URL,
            gender = TtsGender.MALE, engine = TtsVoiceEngine.PIPER,
            modelDirId = "nl-ronnie", speakerId = 0, sizeMb = 21,
            languages = setOf("nl"), quality = TtsVoiceQuality.MEDIUM,
            licence = "CC0-1.0", sha256 = NL_RONNIE_SHA256,
        ),
        TtsVoice(
            id = "rdh", labelRes = R.string.settings_tts_voice_rdh, url = NL_RDH_URL,
            gender = TtsGender.MALE, engine = TtsVoiceEngine.PIPER,
            modelDirId = "nl-rdh", speakerId = 0, sizeMb = 67,
            languages = setOf("nl"), quality = TtsVoiceQuality.MEDIUM,
            licence = "CC0-1.0",
        ),
    )

    /** Unknown/corrupted pref value -- including the retired "artem"/"denis" ids --
     *  falls back to the new default voice. This IS the prefs migration. */
    fun byId(id: String): TtsVoice = ALL.firstOrNull { it.id == id } ?: ALL.first { it.id == "dmitri" }

    fun byGender(gender: TtsGender): List<TtsVoice> = ALL.filter { it.gender == gender }

    fun byGender(gender: TtsGender, language: VoiceLanguage): List<TtsVoice> =
        ALL.filter { it.gender == gender && it.speaks(language) }

    /** Russian-context counterpart of [voice]; callers with a language must use
     *  [counterpart(voice, language)] so a Dutch voice never swaps to a Russian speaker. */
    fun counterpart(voice: TtsVoice): TtsVoice = counterpart(voice, VoiceLanguage.RU)

    /** Other-gender speaker of the same engine that speaks [language], else the first
     *  other-gender speaker that speaks [language]. When no other-gender voice speaks the
     *  language at all (a single-gender language), [voice] itself is kept: swapping to an
     *  other-gender voice that cannot speak the language would silence the reply. */
    fun counterpart(voice: TtsVoice, language: VoiceLanguage): TtsVoice =
        ALL.firstOrNull { it.engine == voice.engine && it.gender != voice.gender && it.speaks(language) }
            ?: ALL.firstOrNull { it.gender != voice.gender && it.speaks(language) }
            ?: voice

    private fun urlFor(id: String) =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-ru_RU-$id-medium-int8.tar.bz2"
}
