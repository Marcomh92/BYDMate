package com.bydmate.app.voice

import com.bydmate.app.R

/** Offline ASR architecture; selects the sherpa-onnx model config branch and whether live
 *  interim decoding is possible (only [NEMO_CTC]). */
enum class AsrModelFamily { NEMO_CTC, NEMO_TRANSDUCER, CANARY, WHISPER }

/** File names inside a model's directory after its archive is unpacked and flattened. */
@Suppress("LongParameterList")
data class AsrModelFiles(
    /** Single-file CTC model; null for encoder/decoder families. */
    val model: String? = null,
    val encoder: String? = null,
    val decoder: String? = null,
    /** NeMo transducer joiner; null for the other families. */
    val joiner: String? = null,
    val tokens: String,
) {
    /** Every file a complete model directory must contain, non-empty. */
    fun required(): List<String> = listOfNotNull(model, encoder, decoder, joiner, tokens)
}

/**
 * On-device speech-recognition model descriptor (sherpa-onnx nemo-ctc, nemo-transducer, Canary,
 * or Whisper archive). Each spec unpacks into `filesDir/asr/<dirName>` and shares
 * `filesDir/asr/silero_vad.onnx`.
 */
@Suppress("LongParameterList") // one descriptor per downloadable archive, mirrors its manifest
data class AsrModelSpec(
    val id: String,
    /** Display-name string resource shown in settings and setup; part of the model catalog entry. */
    val labelRes: Int,
    val dirName: String,
    val url: String,
    val archiveBytes: Long,
    val archiveSha256: String?,
    val sizeMb: Int,
    val requiredFreeBytes: Long,
    val family: AsrModelFamily = AsrModelFamily.NEMO_CTC,
    val files: AsrModelFiles = AsrModelFiles(
        model = GigaAmModelManager.MODEL_FILE,
        tokens = GigaAmModelManager.TOKENS_FILE,
    ),
    /** ISO 639-1 codes ([VoiceLanguage.code]) this model can transcribe. */
    val languages: Set<String> = emptySet(),
    /** Language the engine decodes into: Whisper's `language` and Canary's src/tgt (kept equal,
     *  so Canary transcribes instead of translating). Unused by the CTC/transducer families. */
    val decodeLanguage: String? = null,
    /** sherpa-onnx `modelType` for transducer archives (e.g. `nemo_transducer`). */
    val modelType: String? = null,
    /** SPDX-style licence identifier of the model weights, shown as attribution in the UI. */
    val licence: String = "",
) {
    val isCanary: Boolean get() = family == AsrModelFamily.CANARY
    val isWhisper: Boolean get() = family == AsrModelFamily.WHISPER
    val isTransducer: Boolean get() = family == AsrModelFamily.NEMO_TRANSDUCER

    /** ISO 639-1 language a Whisper archive decodes into; null for the other families. */
    val whisperLang: String? get() = decodeLanguage.takeIf { isWhisper }

    /** Live interim decoding needs the local CTC re-decode path; the other families have none. */
    val partialsCapable: Boolean get() = family == AsrModelFamily.NEMO_CTC

    companion object {
        val GIGAAM_V3_RU = AsrModelSpec(
            id = "gigaam-v3-ru",
            labelRes = R.string.settings_stt_model_gigaam_v3,
            dirName = "gigaam-v3-ru",
            url = GigaAmModelManager.MODEL_URL,
            archiveBytes = GigaAmModelManager.MODEL_ARCHIVE_BYTES,
            archiveSha256 = null,
            sizeMb = 226,
            requiredFreeBytes = GigaAmModelManager.REQUIRED_FREE_BYTES,
            languages = setOf("ru"),
            licence = "MIT",
        )

        val GIGAAM_V4_RU_EN = AsrModelSpec(
            id = "gigaam-v4-ru-en",
            labelRes = R.string.settings_stt_model_gigaam_v4,
            dirName = "gigaam-v4-ru-en",
            url = "https://github.com/AndyShaman/BYDMate/releases/download/asr-gigaam-v4/" +
                "sherpa-onnx-nemo-ctc-gigaam-v4-ru-en-int8.tar.bz2",
            archiveBytes = 160_261_337L,
            archiveSha256 = "6191bd6a3f666b4cdeb449d7629b08875de0aaf40afd512426fc27a31b3d064e",
            sizeMb = 153,
            requiredFreeBytes = 450L * 1024 * 1024,
            languages = setOf("ru", "en"),
            licence = "MIT",
        )

        val CANARY_ES = AsrModelSpec(
            id = "canary-es",
            labelRes = R.string.settings_stt_model_canary,
            dirName = "canary-es",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8.tar.bz2",
            archiveBytes = 153_692_328L,
            archiveSha256 = "7a38ed8b13f014ad632b09ff8d22e0c6f1359dd046af9235d281dfae841b9ab9",
            sizeMb = 147,
            requiredFreeBytes = 380L * 1024 * 1024,
            family = AsrModelFamily.CANARY,
            files = AsrModelFiles(
                encoder = GigaAmModelManager.ENCODER_FILE,
                decoder = GigaAmModelManager.DECODER_FILE,
                tokens = GigaAmModelManager.TOKENS_FILE,
            ),
            languages = setOf("es"),
            decodeLanguage = "es",
            licence = "CC-BY-4.0",
        )

        // Multilingual Whisper tiny: legacy Dutch stopgap (high WER); kept for installs that
        // already downloaded it. The release ships fp32 and int8 pairs; the engine loads int8.
        val WHISPER_TINY = AsrModelSpec(
            id = "whisper-tiny",
            labelRes = R.string.settings_stt_model_whisper_tiny,
            dirName = "whisper-tiny",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-whisper-tiny.tar.bz2",
            archiveBytes = 116_204_861L,
            archiveSha256 = "c46116994e539aa165266d96b325252728429c12535eb9d8b6a2b10f129e66b1",
            sizeMb = 111,
            requiredFreeBytes = 400L * 1024 * 1024,
            family = AsrModelFamily.WHISPER,
            files = AsrModelFiles(
                encoder = "tiny-encoder.int8.onnx",
                decoder = "tiny-decoder.int8.onnx",
                tokens = "tiny-tokens.txt",
            ),
            languages = setOf("nl"),
            decodeLanguage = "nl",
            licence = "MIT",
        )

        // NeMo Parakeet TDT 0.6B v3 int8: 25 European languages incl. Russian, English, Spanish
        // and Dutch. Language is auto-detected (the model has no language field).
        val PARAKEET_TDT_V3 = AsrModelSpec(
            id = "parakeet-tdt-v3",
            labelRes = R.string.settings_stt_model_parakeet,
            dirName = "parakeet-tdt-v3",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.tar.bz2",
            archiveBytes = 488_251_891L,
            archiveSha256 = "a2bc508667e1016024d4a335627c1f3d866a0b9e70a2279fed299b18e756e3d1",
            sizeMb = 466,
            requiredFreeBytes = 1_400_000_000L,
            family = AsrModelFamily.NEMO_TRANSDUCER,
            files = AsrModelFiles(
                encoder = GigaAmModelManager.ENCODER_FILE,
                decoder = GigaAmModelManager.DECODER_FILE,
                joiner = GigaAmModelManager.JOINER_FILE,
                tokens = GigaAmModelManager.TOKENS_FILE,
            ),
            languages = setOf("ru", "en", "es", "pl", "ro", "uk", "de", "nl"),
            modelType = "nemo_transducer",
            licence = "CC-BY-4.0",
        )

        // Whisper large-v3-turbo int8 (Dutch accuracy tier): 99 languages, language can be forced.
        // The archive ships the int8 encoder/decoder pair only.
        val WHISPER_LARGE_V3_TURBO = AsrModelSpec(
            id = "whisper-turbo",
            labelRes = R.string.settings_stt_model_whisper_turbo,
            dirName = "whisper-turbo",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-whisper-turbo.tar.bz2",
            archiveBytes = 563_790_207L,
            archiveSha256 = "b11acbbcd660b44a8e0df33724feb5aaa709cf65668f2823d59f656312544f22",
            sizeMb = 538,
            requiredFreeBytes = 1_930_000_000L,
            family = AsrModelFamily.WHISPER,
            files = AsrModelFiles(
                encoder = "turbo-encoder.int8.onnx",
                decoder = "turbo-decoder.int8.onnx",
                tokens = "turbo-tokens.txt",
            ),
            languages = setOf("nl"),
            decodeLanguage = "nl",
            licence = "MIT",
        )

        val ALL: List<AsrModelSpec> = listOf(
            GIGAAM_V3_RU,
            GIGAAM_V4_RU_EN,
            CANARY_ES,
            PARAKEET_TDT_V3,
            WHISPER_LARGE_V3_TURBO,
            WHISPER_TINY,
        )

        fun byId(id: String?): AsrModelSpec? = ALL.firstOrNull { it.id == id }

        /** Target recognition model for [language], or null when [language] uses cloud transcription. */
        fun forLanguage(language: VoiceLanguage): AsrModelSpec? = when (language) {
            VoiceLanguage.RU, VoiceLanguage.EN -> GIGAAM_V4_RU_EN
            VoiceLanguage.ES -> CANARY_ES
            // Parakeet covers Dutch; Whisper tiny remains a fallback for legacy installs.
            VoiceLanguage.NL -> PARAKEET_TDT_V3
            else -> null
        }

        /**
         * Recognition model to run for [language] given what is ready on disk:
         * Dutch prefers Parakeet v3 and falls back to an existing Whisper tiny install before
         * going to cloud, so a fresh install talks instead of finding no recognizer at all.
         * Russian runs v4 once ready, keeps running an existing v3 install until v4 arrives,
         * and otherwise targets v4. Every other language runs [forLanguage].
         */
        fun runnableForLanguage(
            language: VoiceLanguage,
            isReady: (AsrModelSpec) -> Boolean,
        ): AsrModelSpec? {
            if (language == VoiceLanguage.NL) {
                return listOf(PARAKEET_TDT_V3, WHISPER_TINY).firstOrNull(isReady)
            }
            val target = forLanguage(language) ?: return null
            if (language == VoiceLanguage.RU && !isReady(target) && isReady(GIGAAM_V3_RU)) {
                return GIGAAM_V3_RU
            }
            return target
        }

        /**
         * Selectable offline models for [language], the automatic baseline first. The legacy
         * Russian v3 spec stays installed-but-unselectable (it is migration-only; v4 is the
         * target), so it is never offered here.
         */
        fun candidatesFor(language: VoiceLanguage): List<AsrModelSpec> =
            ALL.filter { it.id != GIGAAM_V3_RU.id && language.code in it.languages }
                .sortedByDescending { it == forLanguage(language) }
    }
}
