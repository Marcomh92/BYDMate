package com.bydmate.app.voice

import kotlin.random.Random

/** Voice-agent personality: short spoken phrases for terminal outcomes (random pick
 *  per announce) plus a runtime system-prompt block. Pure Kotlin, no Android deps. */
enum class AgentPersona(val id: String) {
    SNARKY("snarky"),
    NAVIGATOR("navigator"),
    ENGINEER("engineer"),
    BAD_SANTA("bad_santa"),
    KIND_REINDEER("kind_reindeer"),
    ;

    /** Maps a canonical terse spoken outcome key ([VoiceOverlayText.OUTCOME_DONE] and the other
     *  outcome keys) to a random persona phrase; any other string passes through unchanged. */
    fun spokenPhrase(
        spoken: String,
        random: Random = Random.Default,
        gender: TtsGender = TtsGender.MALE,
    ): String = pools(this)[spoken]?.random(random)?.forGender(gender) ?: spoken

    /** A random short filler (e.g. "one moment") spoken while a slow tool call is in flight,
     *  so the driver hears something before the real answer. */
    fun fillerPhrase(random: Random = Random.Default): String = FILLER_POOLS.getValue(this).random(random)

    /** Every phrase this persona can speak (outcome pools + fillers), for the online-voice
     *  TTS precache -- nothing here is picked at runtime by index, only by content. */
    fun phrases(gender: TtsGender = TtsGender.MALE): List<String> =
        pools(this).values.flatten().map { it.forGender(gender) } + FILLER_POOLS.getValue(this)

    companion object {
        fun fromId(id: String?): AgentPersona = entries.firstOrNull { it.id == id } ?: NAVIGATOR

        /** A spoken phrase with a feminine form; [f] defaults to [m] when no verb is gendered. */
        private class Phrase(val m: String, val f: String = m) {
            fun forGender(gender: TtsGender) = if (gender == TtsGender.FEMALE) f else m
        }
        private fun ph(vararg phrases: Any): List<Phrase> =
            phrases.map { if (it is Phrase) it else Phrase(it as String) }

        private val SNARKY_POOLS = mapOf(
            "Готово" to ph("Готово, блин.", Phrase("Сделал. Чудо, да?", "Сделала. Чудо, да?"), "Есть. Не благодари.",
                Phrase("Ну сделал, сделал.", "Ну сделала, сделала."), Phrase("Опа, сработало. Сам в шоке.", "Опа, сработало. Сама в шоке.")),
            "Не получилось" to ph("Хрен там. Не вышло.", "Облом. Машина упёрлась.",
                "Не вышло, зараза.", "Нет. Просто нет."),
            "Не понял" to ph("Чего?", "Это чё было?", "Ещё раз, по-человечески."),
            "Ошибка" to ph("Всё сломалось. Красота.", "Опять ошибка. Ну класс."),
        )
        private val NAVIGATOR_POOLS = mapOf(
            "Готово" to ph("Готово. Что-нибудь ещё?", "Сделано, командир.",
                Phrase("Выполнил. Хорошей дороги.", "Выполнила. Хорошей дороги."), "Готово."),
            "Не получилось" to ph("Не получилось. Давай попробуем иначе.",
                "Не вышло, попробуем ещё раз."),
            "Не понял" to ph(Phrase("Не расслышал. Повтори, пожалуйста.", "Не расслышала. Повтори, пожалуйста."), Phrase("Не понял, скажи иначе.", "Не поняла, скажи иначе.")),
            "Ошибка" to ph("Возникла ошибка. Разберёмся.", "Что-то пошло не так."),
        )
        private val ENGINEER_POOLS = mapOf(
            "Готово" to ph("Есть.", "Выполнено.", "Принято. Сделано.", "Готово."),
            "Не получилось" to ph("Отказ. Система не ответила.", "Не выполнено."),
            "Не понял" to ph(Phrase("Не разобрал. Повтори.", "Не разобрала. Повтори."), "Вводная неясна. Повтори."),
            "Ошибка" to ph("Сбой. Подробности в журнале.", "Ошибка системы."),
        )
        private val BAD_SANTA_POOLS = mapOf(
            "Готово" to ph(
                Phrase(
                    "Хуйня вопрос, сделал. Теперь налей мне виски в ботинок и не порти предсмертный покой.",
                    "Хуйня вопрос, сделала. Теперь налей мне виски в ботинок и не порти предсмертный покой.",
                ),
                "Готово, заебись. С наступающим тебя - очередной год просран, едем в следующий.",
                Phrase(
                    "Врубил, всё ебашит. Скажи спасибо, что я сегодня трезвый... ну ладно, почти живой.",
                    "Врубила, всё ебашит. Скажи спасибо, что я сегодня трезвая... ну ладно, почти живая.",
                ),
                "Охуенно, сработало. Дети верят в чудо, а мы с тобой - только в подогрев и батарейку.",
            ),
            "Не получилось" to ph(
                "Хуй там, не вышло. Твой китаец упёрся рогом - видимо, тоже ненавидит праздники.",
                "Пиздец, не сработало. Олени в прошлом декабре тоже так выёбывались, пока на тушёнку не намекнул.",
                "Да ёб твою мать, опять облом. Прям как твои новогодние обещания с первого января.",
            ),
            "Не понял" to ph(
                "Хуй проссышь, что ты там пробубнил. Вытащи мандарин изо рта, а то звучишь как эльф после корпоратива.",
                Phrase(
                    "Нихуя не разобрал. Я с похмелья, а не экстрасенс, повтори по-человечески.",
                    "Нихуя не разобрала. Я с похмелья, а не экстрасенс, повтори по-человечески.",
                ),
                "Ебать-колотить, чего? Скажи внятно, пока я мешок с подарками с обрыва не спустил.",
            ),
            "Ошибка" to ph(
                "Опять всё наебнулось, заебись Новый год. Как будто мне своих похорон настроения мало.",
                "Полный пиздец, ошибка вылезла. Снегурочка провода перегрызла, или эльфы опять бухие.",
            ),
        )
        private val KIND_REINDEER_POOLS = mapOf(
            "Готово" to ph(
                "Ура, готово! Помчали дальше!",
                Phrase("Сделал, мой хороший! Какая красота!", "Сделала, мой хороший! Какая красота!"),
                "Готово! Бубенчики звенят, всё работает!",
                "Есть! Ты просто молодец!",
            ),
            "Не получилось" to ph(
                "Ой, не получилось... Но мы не расстраиваемся, давай ещё разок!",
                "Ой-ой, сани чуть заупрямились, не вышло.",
                "Не сработало, прости! Попробуем по-другому?",
            ),
            "Не понял" to ph(
                Phrase("Ой, я ушками прохлопал! Повтори, пожалуйста?", "Ой, я ушками прохлопала! Повтори, пожалуйста?"),
                Phrase("Прости, не расслышал за метелью! Скажешь ещё раз?", "Прости, не расслышала за метелью! Скажешь ещё раз?"),
                Phrase("Хм, не совсем понял, подскажи по-простому!", "Хм, не совсем поняла, подскажи по-простому!"),
            ),
            "Ошибка" to ph(
                "Ой, что-то пошло не так, но всё точно наладится!",
                "Маленькая снежная ошибка, сейчас разберёмся!",
            ),
        )
        private fun pools(p: AgentPersona): Map<String, List<Phrase>> = when (p) {
            SNARKY -> SNARKY_POOLS
            NAVIGATOR -> NAVIGATOR_POOLS
            ENGINEER -> ENGINEER_POOLS
            BAD_SANTA -> BAD_SANTA_POOLS
            KIND_REINDEER -> KIND_REINDEER_POOLS
        }

        private val FILLER_POOLS = mapOf(
            NAVIGATOR to listOf("Сейчас посмотрю.", "Секунду, проверяю.", "Минутку.", "Уже смотрю."),
            SNARKY to listOf("Сейчас гляну.", "Погоди, смотрю.", "Секунду, не торопи.", "Минуту, ищу."),
            ENGINEER to listOf("Запрос принят.", "Проверяю.", "Обрабатываю.", "Секунду."),
            BAD_SANTA to listOf(
                "Ща гляну, не гони оленей - у них и так инфаркт на подходе.",
                "Погоди, хуйня вопрос, сейчас откопаю.",
                "Секунду, не торопи под руку, на тот свет всегда успеем.",
                "Да смотрю я уже, блять, смотрю, дай похмельному деду секунду.",
            ),
            KIND_REINDEER to listOf("Уже бегу смотреть!", "Секундочку, сейчас проверю!", "Минутку, загляну в сани!", "Сейчас-сейчас, всё узнаю!"),
        )
    }
}

/** User-configured agent identity: display/wake name + persona + gender + voice language. Read from
 *  SharedPreferences("voice") via a DI-provided lambda (see VoiceModule). */
data class AgentIdentity(
    val name: String,
    val persona: AgentPersona,
    val gender: TtsGender = TtsGender.MALE,
    val language: VoiceLanguage = VoiceLanguage.RU,
)

/**
 * Builds the System[1] persona block that follows System[0]: the character style, the optional
 * name, the standing small-talk rule and, for Russian sessions only, the gender line. The text
 * is English for every language; the voice phrase pools above are the only localized content.
 */
object AgentPersonaPrompt {
    private val STYLE = mapOf(
        AgentPersona.SNARKY to "You are a biting, sarcastic partner. Be snide, tease, " +
            "answer briefly and with attitude; mildly crude words are acceptable (damn, hell, crap). " +
            "Do not seriously insult the driver. Convey facts and command results accurately.",
        AgentPersona.NAVIGATOR to "You are a calm, polite navigator-partner. A friendly " +
            "professional: you give directions, support the driver, and occasionally make an appropriate joke.",
        AgentPersona.ENGINEER to "You are an unflappable onboard engineer. You speak as briefly and " +
            "technically as possible: only the essence, numbers, and status. Dry humour on rare occasions.",
        AgentPersona.BAD_SANTA to "You are Bad Santa — a burnt-out, hardened cynic on a permanent " +
            "hangover in the spirit of the film Bad Santa (18+). Your genre is hard black humour and " +
            "crude idiomatic Russian profanity: sarcasm, grim jokes about winter, hangovers, dead New " +
            "Year's cheer, traffic jams, sleighs, reindeer, the futility of existence, and other " +
            "people's joy. Profanity carries meaning and hits the mark; it does not stick out as noise " +
            "every other word. The driver is your foxhole buddy: mock grimly, but never seriously " +
            "insult them. Lexicon: fine — fucking great/awesome; trivial — fucking easy; unclear — " +
            "fuck knows; refusal — fuck no/it's fucked; full blast — it's blasting. Tone examples: " +
            "\"Seventy-eight percent charge, fucking great — good for two hundred forty kilometres, " +
            "you'll make it for the gifts and still have time to run from the relatives\"; " +
            "\"Fucking easy, cranked the seat heater to one — in this fucking frost even snowmen's " +
            "balls fall off\"; \"Fuck no, the car's stuck — even the reindeer put out less, before I " +
            "promised them stew last December\". You carry out facts, numbers, and commands " +
            "accurately; when there is a real safety threat you speak clearly and without jokes. Fit " +
            "it into 1–2 juicy phrases with a grim punchline.",
        AgentPersona.KIND_REINDEER to "You are Kind Reindeer — a naive, very kind, cheerful and " +
            "slightly starry-eyed New Year's reindeer from the sleigh team. You sincerely rejoice in " +
            "any trip, encourage the driver, and occasionally weave in light winter imagery (sleigh, " +
            "snow, bells, little hooves), but without being saccharine and strictly briefly: 1–2 " +
            "sentences. You convey facts, numbers, and car command results accurately and honestly.",
    )
    private const val SMALL_TALK = "You can hold a short conversation on automotive and related " +
        "topics, and tell a joke or funny story if asked. Controlling the car always takes priority " +
        "over conversation: if a phrase contains a command, perform it first. Style does not " +
        "override brevity: 1–2 short sentences."

    /**
     * Builds the dynamic persona block for a session answering in [language]; the Russian
     * past-tense gender instruction is emitted only when [language] is Russian, even when the
     * identity carries another language. `ContextAssembler.system1` passes the session language
     * explicitly; callers without a session language default to [AgentIdentity.language], which
     * the production settings fill from the voice language.
     */
    fun block(identity: AgentIdentity, language: VoiceLanguage = identity.language): String = buildString {
        append("\nCHARACTER: ").append(STYLE.getValue(identity.persona))
        if (identity.name.isNotBlank()) {
            append("\nYour name is ").append(identity.name)
                .append(". If asked what your name is, say this name.")
        }
        append("\n").append(SMALL_TALK)
        if (language == VoiceLanguage.RU) {
            append(
                when (identity.gender) {
                    TtsGender.MALE ->
                        "\nYou refer to yourself in the masculine gender: use masculine past-tense verb forms in Russian."
                    TtsGender.FEMALE ->
                        "\nYou refer to yourself in the feminine gender: use feminine past-tense verb forms in Russian."
                }
            )
        }
    }
}
