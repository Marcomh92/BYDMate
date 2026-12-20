package com.bydmate.app.voice

import java.util.Locale

/**
 * Recognizes the driver's Home and Work slots in every supported [VoiceLanguage].
 *
 * Single source for Home/Work word matching, in two tiers:
 * - **Slot labels** ([slotLabel], [canonicalSlot]): the canonical `home`/`work` label and the
 *   localized name the assistant speaks ([VoiceOverlayText.homeWorkPlaceName]) for every
 *   [VoiceLanguage]. Slot labels, saved Place names and the slot memory normalize with this tier.
 * - **Spoken forms** ([keywordSlot]): the slot labels plus the common words a driver says or a
 *   model passes (e.g. Russian "homeward", English "office", German "nach Hause"), both limited
 *   to the current voice language plus English. Navigation matches spoken destinations with this
 *   tier after saved places, so a saved place named like a localized keyword resolves as that
 *   place, and only the canonical `home`/`work` words always address the slot.
 *
 * Matching trims and lowercases with [Locale.ROOT].
 */
object HomeWorkPlaceKeywords {
    /** Canonical label of the Home place slot. */
    const val HOME_KEYWORD = "home"

    /** Canonical label of the Work place slot. */
    const val WORK_KEYWORD = "work"

    /**
     * The canonical slot label when [raw] is literally [HOME_KEYWORD] or [WORK_KEYWORD] (trimmed,
     * case-insensitive); null for localized keywords and other text.
     */
    fun canonicalSlot(raw: String): String? =
        normalize(raw).takeIf { it == HOME_KEYWORD || it == WORK_KEYWORD }

    /**
     * The canonical slot label when [raw] is a Home or Work slot label: the canonical label or a
     * localized Home/Work place name in any [VoiceLanguage]; null otherwise.
     */
    fun slotLabel(raw: String): String? = labelSlot(normalize(raw))

    /**
     * The canonical slot label when [raw] is a Home or Work keyword for a driver speaking
     * [language]: the canonical label, or a slot label or common spoken form in [language] or
     * English; null otherwise.
     *
     * Both tiers are limited to those two languages because a bare destination such as the
     * Spanish "casa", the German "dom" or the Turkish "eve" must not route home for a driver
     * speaking another language.
     */
    fun keywordSlot(raw: String, language: VoiceLanguage): String? {
        val normalized = normalize(raw)
        return when {
            isKeyword(HOME_LABELS_BY_LANGUAGE, HOME_SPOKEN_FORMS, language, normalized) -> HOME_KEYWORD
            isKeyword(WORK_LABELS_BY_LANGUAGE, WORK_SPOKEN_FORMS, language, normalized) -> WORK_KEYWORD
            else -> null
        }
    }

    private fun isKeyword(
        labels: Map<VoiceLanguage, Set<String>>,
        spokenForms: Map<VoiceLanguage, Set<String>>,
        language: VoiceLanguage,
        normalized: String,
    ): Boolean = listOf(language, VoiceLanguage.EN).any { candidate ->
        normalized in labels[candidate].orEmpty() || normalized in spokenForms[candidate].orEmpty()
    }

    private fun normalize(raw: String): String = raw.trim().lowercase(Locale.ROOT)

    private fun labelSlot(normalized: String): String? = when (normalized) {
        in HOME_LABELS -> HOME_KEYWORD
        in WORK_LABELS -> WORK_KEYWORD
        else -> null
    }

    /** The canonical label plus the localized Home/Work place name in every [VoiceLanguage]. */
    private fun labels(shortcut: String): Set<String> = buildSet {
        add(normalize(shortcut))
        VoiceLanguage.entries.forEach { language ->
            VoiceOverlayText.homeWorkPlaceName(language, shortcut)?.let { add(normalize(it)) }
        }
    }

    private val HOME_LABELS: Set<String> = labels(HOME_KEYWORD)

    private val WORK_LABELS: Set<String> = labels(WORK_KEYWORD)

    /** The canonical label plus the localized place name of each [VoiceLanguage] separately. */
    private fun labelsByLanguage(shortcut: String): Map<VoiceLanguage, Set<String>> =
        VoiceLanguage.entries.associateWith { language ->
            setOfNotNull(
                normalize(shortcut),
                VoiceOverlayText.homeWorkPlaceName(language, shortcut)?.let(::normalize),
            )
        }

    private val HOME_LABELS_BY_LANGUAGE: Map<VoiceLanguage, Set<String>> = labelsByLanguage(HOME_KEYWORD)

    private val WORK_LABELS_BY_LANGUAGE: Map<VoiceLanguage, Set<String>> = labelsByLanguage(WORK_KEYWORD)

    private fun spokenForms(vararg forms: Pair<VoiceLanguage, List<String>>): Map<VoiceLanguage, Set<String>> =
        forms.associate { (language, words) -> language to words.mapTo(HashSet(), ::normalize) }

    private val HOME_SPOKEN_FORMS: Map<VoiceLanguage, Set<String>> = spokenForms(
        VoiceLanguage.RU to listOf("дом", "дома", "домой", "дому"),
        VoiceLanguage.EN to listOf("my home"),
        VoiceLanguage.ES to listOf("mi casa", "a casa", "en casa"),
        VoiceLanguage.PL to listOf("do domu", "w domu", "mój dom"),
        VoiceLanguage.RO to listOf("casă", "acasa"),
        VoiceLanguage.UK to listOf("додому", "вдома", "дома"),
        VoiceLanguage.KK to listOf("үйге", "үйім", "үйде"),
        VoiceLanguage.UZ to listOf("uyga", "uyim", "uyda"),
        VoiceLanguage.AR to listOf("بيت", "إلى البيت"),
        VoiceLanguage.DE to listOf("nach hause", "zu hause", "heim", "daheim"),
        VoiceLanguage.TR to listOf("eve", "evim", "evde"),
        VoiceLanguage.NL to listOf("naar huis"),
    )

    private val WORK_SPOKEN_FORMS: Map<VoiceLanguage, Set<String>> = spokenForms(
        VoiceLanguage.RU to listOf("работа", "работу", "работы", "работе", "на работу", "на работе", "с работы"),
        VoiceLanguage.EN to listOf("my work", "office", "the office"),
        VoiceLanguage.ES to listOf("mi trabajo", "al trabajo", "en el trabajo"),
        VoiceLanguage.PL to listOf("pracę", "do pracy", "w pracy", "moja praca"),
        VoiceLanguage.RO to listOf("serviciu", "la serviciu", "serviciul"),
        VoiceLanguage.UK to listOf("роботу", "роботі", "на роботу", "на роботі", "з роботи"),
        VoiceLanguage.KK to listOf("жұмысқа", "жұмыста", "жұмысым"),
        VoiceLanguage.UZ to listOf("ishga", "ishda", "ishim"),
        VoiceLanguage.AR to listOf("عمل", "إلى العمل"),
        VoiceLanguage.DE to listOf("zur arbeit", "bei der arbeit", "auf der arbeit"),
        // The dotted iş/ış forms and the localized İş (which Locale.ROOT lowercases to "i" plus a
        // combining dot above) are all accepted.
        VoiceLanguage.TR to listOf("iş", "işe", "işim", "ış", "ışe", "ışım"),
        VoiceLanguage.NL to listOf("naar werk", "op werk", "mijn werk"),
    )
}
