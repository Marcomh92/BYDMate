package com.bydmate.app.voice

import com.bydmate.app.assistant.core.AssistantFailure

/**
 * Localized overlay banners and built-in refusal/error messages for the voice assistant,
 * covering every [VoiceLanguage]. Pure Kotlin, zero Android dependencies.
 */
@Suppress("TooManyFunctions") // one small formatter per overlay banner and built-in reason
object VoiceOverlayText {

    /**
     * Canonical spoken-outcome keys of the voice controller's announcements: [VoiceLanguage.outcome]
     * and [AgentPersona.spokenPhrase] map these exact Russian keys to each language's terse phrase.
     */
    const val OUTCOME_DONE = "Готово"
    const val OUTCOME_RUNNING = "Выполняю"
    const val OUTCOME_FAILED = "Не получилось"
    const val OUTCOME_NOT_UNDERSTOOD = "Не понял"
    const val OUTCOME_ERROR = "Ошибка"

    fun done(language: VoiceLanguage, transcript: String): String {
        val s = strings(language)
        val label = s.doneLabel ?: language.done
        return "${s.heard}: ${s.quote(transcript)}. $label"
    }

    fun running(language: VoiceLanguage, transcript: String): String {
        val s = strings(language)
        return "${s.heard}: ${s.quote(transcript)}. ${s.running}"
    }

    fun refused(language: VoiceLanguage, transcript: String, reason: String): String {
        val s = strings(language)
        val label = s.failedLabel ?: language.failed
        return "${s.heard}: ${s.quote(transcript)}. $label: $reason"
    }

    fun error(language: VoiceLanguage, reason: String): String {
        val label = strings(language).failedLabel ?: language.failed
        return "$label: $reason"
    }

    fun notUnderstood(language: VoiceLanguage, transcript: String): String {
        val s = strings(language)
        return "${language.notUnderstood}: ${s.quote(transcript)}"
    }

    fun notUnderstoodBlank(language: VoiceLanguage): String = language.notUnderstood

    /**
     * The spoken acknowledgement for a dismissed option list.
     *
     * Deliberately not a resource string: the overlay banner follows the app locale while this is
     * *spoken* on the assistant-language axis ([VoiceLanguage]), and the two differ — a Dutch
     * assistant with a Russian app locale must still hear Dutch.
     */
    fun cancelled(language: VoiceLanguage): String = when (language) {
        VoiceLanguage.RU -> "Отменено"
        VoiceLanguage.EN -> "Cancelled"
        VoiceLanguage.ES -> "Cancelado"
        VoiceLanguage.PL -> "Anulowano"
        VoiceLanguage.RO -> "Anulat"
        VoiceLanguage.UK -> "Скасовано"
        VoiceLanguage.KK -> "Бас тартылды"
        VoiceLanguage.UZ -> "Bekor qilindi"
        VoiceLanguage.AR -> "تم الإلغاء"
        VoiceLanguage.DE -> "Abgebrochen"
        VoiceLanguage.TR -> "İptal edildi"
        VoiceLanguage.NL -> "Geannuleerd"
    }

    /** The numbered phrase [OutputCheck] speaks for each method, on the assistant-language axis. */
    fun outputCheckNumber(language: VoiceLanguage, number: Int): String = when (language) {
        VoiceLanguage.RU -> "Проверка, номер $number."
        VoiceLanguage.NL -> "Test nummer $number."
        else -> "Test number $number."
    }

    fun internalError(language: VoiceLanguage): String = strings(language).internalError

    fun tempUnknown(language: VoiceLanguage): String = strings(language).tempUnknown

    fun noNavigator(language: VoiceLanguage): String = strings(language).noNavigator

    fun routeFailed(language: VoiceLanguage): String = strings(language).routeFailed

    fun addressNotFound(language: VoiceLanguage, name: String): String =
        strings(language).addressNotFound(name)

    fun homeWorkPlaceName(language: VoiceLanguage, shortcut: String): String? = when (shortcut) {
        "home" -> strings(language).homePlace
        "work" -> strings(language).workPlace
        else -> null
    }

    fun agentNotConfigured(language: VoiceLanguage): String = strings(language).agentNotConfigured

    /** The short wait cue the Stage plays when nothing is audible after 2.5 s (Section 4.10). */
    fun stageWaitCue(language: VoiceLanguage): String = stagePack(language).waitCue

    /**
     * The call announcement the app speaks before dialing (Section 4.9): `Calling {name}`, or
     * `Calling {name}, {label}` when [numberLabel] names one of several numbers.
     */
    fun stageCallAnnouncement(language: VoiceLanguage, name: String, numberLabel: String? = null): String {
        val pack = stagePack(language)
        val trimmedName = name.trim()
        val trimmedLabel = numberLabel?.trim().orEmpty()
        if (trimmedLabel.isEmpty()) return pack.calling.replace(NAME_PLACEHOLDER, trimmedName)
        return pack.callingWithLabel
            .replace(NAME_PLACEHOLDER, trimmedName)
            .replace(LABEL_PLACEHOLDER, trimmedLabel)
    }

    /** The canned confirmation of an entity-card Navigate button: `Route started, {minutes} min.` when the estimate is known. */
    fun stageRouteStarted(language: VoiceLanguage, minutes: Int?): String {
        val pack = stagePack(language)
        if (minutes == null || minutes < 0) return pack.routeStarted
        return pack.routeStartedMinutes.replace(MINUTES_PLACEHOLDER, minutes.toString())
    }

    /** The canned confirmation of an entity-card Add stop button. */
    fun stageStopAdded(language: VoiceLanguage): String = stagePack(language).stopAdded

    /** The canned feedback of an entity-card Navigate button whose result was `multiple`: several destinations matched. */
    fun stageMultipleMatches(language: VoiceLanguage): String = stagePack(language).multipleMatches

    /** The canned feedback of an entity-card Navigate button whose result was `preview_shown`: the route is on the map only. */
    fun stagePreviewShown(language: VoiceLanguage): String = stagePack(language).previewShown

    /**
     * The sample line the TTS voice preview speaks in [language]: [VoiceLanguage.previewPhrase],
     * except Russian, which previews with a short route-guidance sentence.
     */
    fun voicePreviewSample(language: VoiceLanguage): String = when (language) {
        VoiceLanguage.RU -> RU_VOICE_PREVIEW_SAMPLE
        else -> language.previewPhrase
    }

    private const val RU_VOICE_PREVIEW_SAMPLE =
        "Маршрут построен. Через двести метров поверните направо."

    /**
     * The spoken form of a list card: the question [title] followed by at most three [options]
     * joined with the language's "or". Used when cards are off to speak a list card's question and
     * options; no list card speaks itself.
     */
    fun stageListOptions(language: VoiceLanguage, title: String, options: List<String>): String {
        val pack = stagePack(language)
        val labels = options.map { it.trim() }.filter { it.isNotEmpty() }.take(STAGE_MAX_OPTIONS)
        if (labels.isEmpty()) return title.trim()
        val joined = joinOptions(labels, pack.optionOr)
        val heading = title.trim()
        if (heading.isEmpty()) return "$joined."
        return pack.listOptions
            .replace(TITLE_PLACEHOLDER, heading)
            .replace(OPTIONS_PLACEHOLDER, joined)
    }

    /**
     * The localized failure phrase for a typed [AssistantFailure] (Section 4.10). The message-side
     * failures reuse the existing wording, [AssistantFailure.DISABLED] has its own phrase (the
     * smart-assistant switch), and TIMEOUT and HARD_DEADLINE use the Stage catalog.
     */
    fun failurePhrase(language: VoiceLanguage, failure: AssistantFailure): String {
        STAGE_FAILURE_TEXT[failure]?.let { return it(strings(language)) }
        val pack = stagePack(language)
        return if (failure == AssistantFailure.HARD_DEADLINE) pack.hardDeadline else pack.timeout
    }

    private fun joinOptions(labels: List<String>, optionOr: String): String = when (labels.size) {
        1 -> labels[0]
        2 -> "${labels[0]} $optionOr ${labels[1]}"
        else -> "${labels.dropLast(1).joinToString(", ")} $optionOr ${labels.last()}"
    }

    private const val STAGE_MAX_OPTIONS = 3
    private const val NAME_PLACEHOLDER = "{name}"
    private const val LABEL_PLACEHOLDER = "{label}"
    private const val MINUTES_PLACEHOLDER = "{minutes}"
    private const val TITLE_PLACEHOLDER = "{title}"
    private const val OPTIONS_PLACEHOLDER = "{options}"

    private val STAGE_FAILURE_TEXT: Map<AssistantFailure, (Strings) -> String> = mapOf(
        AssistantFailure.NOT_CONFIGURED to { it.agentNotConfigured },
        AssistantFailure.NO_CONNECTION to { it.noConnection },
        AssistantFailure.EMPTY_REPLY to { it.emptyReply },
        AssistantFailure.LOOP_DETECTED to { it.loopDetected },
        AssistantFailure.TOO_MANY_TOOL_ROUNDS to { it.tooManyToolRounds },
        AssistantFailure.BAD_KEY to { it.badKey },
        AssistantFailure.RATE_LIMIT to { it.rateLimit },
        AssistantFailure.SERVER_UNAVAILABLE to { it.serverUnavailable },
        AssistantFailure.NO_FUNDS to { it.noFunds },
        AssistantFailure.MODEL_NOT_FOUND to { it.modelNotFound },
        AssistantFailure.BAD_REQUEST to { it.badRequest },
        AssistantFailure.INTERRUPTED to { it.interrupted },
        AssistantFailure.DISABLED to { it.agentDisabled },
        AssistantFailure.INTERNAL_ERROR to { it.internalError },
    )

    /**
     * Localizes a known failure to [language]: a typed [AssistantFailure] wire key maps to its
     * phrase; any other text is returned unchanged.
     */
    fun localizeKnownError(language: VoiceLanguage, raw: String): String {
        val failure = AssistantFailure.fromKey(raw) ?: return raw
        return failurePhrase(language, failure)
    }

    private fun strings(language: VoiceLanguage): Strings = when (language) {
        VoiceLanguage.RU -> RU
        VoiceLanguage.EN -> EN
        VoiceLanguage.ES -> ES
        VoiceLanguage.PL -> PL
        VoiceLanguage.RO -> RO
        VoiceLanguage.UK -> UK
        VoiceLanguage.KK -> KK
        VoiceLanguage.UZ -> UZ
        VoiceLanguage.AR -> AR
        VoiceLanguage.DE -> DE
        VoiceLanguage.TR -> TR
        VoiceLanguage.NL -> NL
    }

    @Suppress("LongParameterList")
    private data class Strings(
        val heard: String,
        val running: String,
        val openQuote: String = "«",
        val closeQuote: String = "»",
        val doneLabel: String? = null,
        val failedLabel: String? = null,
        val internalError: String,
        val tempUnknown: String,
        val noNavigator: String,
        val routeFailed: String,
        val addressNotFound: (String) -> String,
        val homePlace: String,
        val workPlace: String,
        val agentNotConfigured: String,
        val agentDisabled: String,
        val noConnection: String,
        val emptyReply: String,
        val loopDetected: String,
        val tooManyToolRounds: String,
        val badKey: String,
        val rateLimit: String,
        val serverUnavailable: String,
        val noFunds: String,
        val modelNotFound: String,
        val badRequest: String,
        val interrupted: String,
    ) {
        fun quote(text: String): String = "$openQuote$text$closeQuote"
    }

    private val RU = Strings(
        heard = "Услышал",
        running = "Выполняю",
        doneLabel = "Выполнено",
        failedLabel = "Отказ",
        internalError = "внутренняя ошибка",
        tempUnknown = "Не знаю текущую температуру",
        noNavigator = "Навигатор не установлен",
        routeFailed = "Не получилось построить маршрут",
        addressNotFound = { name ->
            "Адрес «$name» не найден. Добавь Место «$name» в BYDMate или сохрани точку «$name» в навигаторе"
        },
        homePlace = "Дом",
        workPlace = "Работа",
        agentNotConfigured = "Помощник не настроен: введите ключ в Настройки → Помощник → Подключение",
        agentDisabled = "Помощник выключен: включите умного помощника в Настройки → Помощник → Подключение",
        noConnection = "Нет связи с сервером, скажи простую команду",
        emptyReply = "Пустой ответ модели",
        loopDetected = "Модель зациклилась, попробуй переформулировать",
        tooManyToolRounds = "Слишком длинная цепочка инструментов",
        badKey = "Ключ подключения не подходит, проверь настройки",
        rateLimit = "Лимит запросов исчерпан, попробуй позже",
        serverUnavailable = "Сервер модели недоступен, попробуй позже",
        noFunds = "У провайдера модели закончились средства: пополни баланс или лимит ключа",
        modelNotFound = "Провайдер не нашёл модель или она не работает с инструментами, выбери другую в настройках",
        badRequest = "Провайдер отклонил запрос: проверь название модели в настройках или выбери другую",
        interrupted = "Ответ оборвался, попробуй ещё раз",
    )

    private val EN = Strings(
        heard = "Heard",
        running = "Running",
        openQuote = "\"",
        closeQuote = "\"",
        internalError = "internal error",
        tempUnknown = "Current temperature is unknown",
        noNavigator = "No navigator installed",
        routeFailed = "Could not build a route",
        addressNotFound = { name ->
            "Address \"$name\" not found. Add Place \"$name\" in BYDMate or save \"$name\" in your navigator"
        },
        homePlace = "Home",
        workPlace = "Work",
        agentNotConfigured = "Assistant is not configured: enter a key in Settings → Assistant → Connection",
        agentDisabled = "The assistant is off: turn on the smart assistant in Settings → Assistant → Connection",
        noConnection = "No server connection, try a simple command",
        emptyReply = "Empty model reply",
        loopDetected = "The model got stuck in a loop, try rephrasing",
        tooManyToolRounds = "Too many tool steps",
        badKey = "Invalid connection key, check Settings",
        rateLimit = "Request limit reached, try again later",
        serverUnavailable = "Model server is unavailable, try again later",
        noFunds = "Provider account is out of credit: top up your balance or key limit",
        modelNotFound = "Provider did not find the model or it does not support tools, pick another in Settings",
        badRequest = "Provider rejected the request: check the model name in Settings or pick another",
        interrupted = "Reply was interrupted, try again",
    )

    private val ES = Strings(
        heard = "Escuché",
        running = "Ejecutando",
        internalError = "error interno",
        tempUnknown = "No sé la temperatura actual",
        noNavigator = "No hay navegador instalado",
        routeFailed = "No se pudo calcular la ruta",
        addressNotFound = { name ->
            "Dirección «$name» no encontrada. Añade el Lugar «$name» en BYDMate o guarda «$name» en el navegador"
        },
        homePlace = "Casa",
        workPlace = "Trabajo",
        agentNotConfigured = "El asistente no está configurado: introduce la clave en Ajustes → Asistente → Conexión",
        agentDisabled = "El asistente está desactivado: activa el asistente inteligente en Ajustes → Asistente → Conexión",
        noConnection = "Sin conexión con el servidor, di un comando sencillo",
        emptyReply = "Respuesta vacía del modelo",
        loopDetected = "El modelo entró en bucle, intenta reformular",
        tooManyToolRounds = "Cadena de herramientas demasiado larga",
        badKey = "La clave de conexión no es válida, revisa los ajustes",
        rateLimit = "Límite de solicitudes alcanzado, inténtalo más tarde",
        serverUnavailable = "El servidor del modelo no está disponible, inténtalo más tarde",
        noFunds = "El proveedor del modelo no tiene saldo: recarga la cuenta o el límite de la clave",
        modelNotFound = "El proveedor no encontró el modelo o no admite herramientas, elige otro en ajustes",
        badRequest = "El proveedor rechazó la solicitud: revisa el nombre del modelo en ajustes o elige otro",
        interrupted = "La respuesta se interrumpió, inténtalo de nuevo",
    )

    private val PL = Strings(
        heard = "Usłyszano",
        running = "Wykonuję",
        openQuote = "„",
        closeQuote = "”",
        internalError = "błąd wewnętrzny",
        tempUnknown = "Nie znam bieżącej temperatury",
        noNavigator = "Nawigacja nie jest zainstalowana",
        routeFailed = "Nie udało się wyznaczyć trasy",
        addressNotFound = { name ->
            "Nie znaleziono adresu „$name”. Dodaj Miejsce „$name” w BYDMate lub zapisz punkt „$name” w nawigacji"
        },
        homePlace = "Dom",
        workPlace = "Praca",
        agentNotConfigured = "Asystent nie jest skonfigurowany: wprowadź klucz w Ustawienia → Asystent → Połączenie",
        agentDisabled = "Asystent jest wyłączony: włącz inteligentnego asystenta w Ustawienia → Asystent → Połączenie",
        noConnection = "Brak połączenia z serwerem, powiedz prostą komendę",
        emptyReply = "Pusta odpowiedź modelu",
        loopDetected = "Model zapętlił się, spróbuj powiedzieć inaczej",
        tooManyToolRounds = "Zbyt długi łańcuch narzędzi",
        badKey = "Nieprawidłowy klucz połączenia, sprawdź ustawienia",
        rateLimit = "Wyczerpano limit zapytań, spróbuj później",
        serverUnavailable = "Serwer modelu jest niedostępny, spróbuj później",
        noFunds = "Brak środków u dostawcy modelu: doładuj saldo lub limit klucza",
        modelNotFound = "Dostawca nie znalazł modelu lub nie obsługuje on narzędzi, wybierz inny w ustawieniach",
        badRequest = "Dostawca odrzucił żądanie: sprawdź nazwę modelu w ustawieniach lub wybierz inny",
        interrupted = "Odpowiedź została przerwana, spróbuj jeszcze raz",
    )

    private val RO = Strings(
        heard = "Am auzit",
        running = "Execut",
        openQuote = "„",
        closeQuote = "”",
        internalError = "eroare internă",
        tempUnknown = "Nu cunosc temperatura curentă",
        noNavigator = "Nu există aplicație de navigație instalată",
        routeFailed = "Nu s-a putut calcula traseul",
        addressNotFound = { name ->
            "Adresa „$name” nu a fost găsită. Adaugă Locul „$name” în BYDMate sau salvează punctul „$name” în navigație"
        },
        homePlace = "Acasă",
        workPlace = "Serviciu",
        agentNotConfigured = "Asistentul nu este configurat: introdu cheia în Setări → Asistent → Conexiune",
        agentDisabled = "Asistentul este oprit: activează asistentul inteligent în Setări → Asistent → Conexiune",
        noConnection = "Fără conexiune la server, spune o comandă simplă",
        emptyReply = "Răspuns gol de la model",
        loopDetected = "Modelul a intrat în buclă, încearcă să reformulezi",
        tooManyToolRounds = "Lanț de instrumente prea lung",
        badKey = "Cheia de conectare nu este validă, verifică setările",
        rateLimit = "Limita de cereri a fost atinsă, încearcă mai târziu",
        serverUnavailable = "Serverul modelului nu este disponibil, încearcă mai târziu",
        noFunds = "Furnizorul modelului nu mai are fonduri: alimentează soldul sau limita cheii",
        modelNotFound = "Furnizorul nu a găsit modelul sau acesta nu suportă instrumente, alege altul în setări",
        badRequest = "Furnizorul a respins cererea: verifică numele modelului în setări sau alege altul",
        interrupted = "Răspunsul s-a întrerupt, încearcă din nou",
    )

    private val UK = Strings(
        heard = "Почув",
        running = "Виконую",
        internalError = "внутрішня помилка",
        tempUnknown = "Не знаю поточну температуру",
        noNavigator = "Навігатор не встановлено",
        routeFailed = "Не вдалося побудувати маршрут",
        addressNotFound = { name ->
            "Адресу «$name» не знайдено. Додай Місце «$name» у BYDMate або збережи точку «$name» у навігаторі"
        },
        homePlace = "Дім",
        workPlace = "Робота",
        agentNotConfigured = "Помічник не налаштований: введіть ключ у Налаштування → Помічник → Підключення",
        agentDisabled = "Помічник вимкнено: увімкніть розумного помічника в Налаштування → Помічник → Підключення",
        noConnection = "Немає зв'язку з сервером, скажи просту команду",
        emptyReply = "Порожня відповідь моделі",
        loopDetected = "Модель зациклилась, спробуй переформулювати",
        tooManyToolRounds = "Занадто довгий ланцюжок інструментів",
        badKey = "Ключ підключення не підходить, перевір налаштування",
        rateLimit = "Ліміт запитів вичерпано, спробуй пізніше",
        serverUnavailable = "Сервер моделі недоступний, спробуй пізніше",
        noFunds = "У провайдера моделі закінчилися кошти: поповни баланс або ліміт ключа",
        modelNotFound = "Провайдер не знайшов модель або вона не працює з інструментами, вибери іншу в налаштуваннях",
        badRequest = "Провайдер відхилив запит: перевір назву моделі в налаштуваннях або вибери іншу",
        interrupted = "Відповідь обірвалася, спробуй ще раз",
    )

    private val KK = Strings(
        heard = "Естідім",
        running = "Орындалуда",
        internalError = "ішкі қате",
        tempUnknown = "Ағымдағы температура белгісіз",
        noNavigator = "Навигатор орнатылмаған",
        routeFailed = "Бағыт құру мүмкін болмады",
        addressNotFound = { name ->
            "«$name» мекенжайы табылмады. BYDMate-ке «$name» орнын қосыңыз немесе навигаторда «$name» нүктесін сақтаңыз"
        },
        homePlace = "Үй",
        workPlace = "Жұмыс",
        agentNotConfigured = "Көмекші бапталмаған: кілтті Баптаулар → Көмекші → Қосылу бөлімінде енгізіңіз",
        agentDisabled = "Көмекші өшірілген: ақылды көмекшіні Баптаулар → Көмекші → Қосылу бөлімінде қосыңыз",
        noConnection = "Сервермен байланыс жоқ, қарапайым пәрмен айтыңыз",
        emptyReply = "Модель жауабы бос",
        loopDetected = "Модель қайталанып қалды, басқаша айтып көріңіз",
        tooManyToolRounds = "Құралдар тізбегі тым ұзын",
        badKey = "Қосылу кілті жарамайды, баптауларды тексеріңіз",
        rateLimit = "Сұраулар шегі таусылды, кейінірек қайталап көріңіз",
        serverUnavailable = "Модель сервері қолжетімсіз, кейінірек қайталап көріңіз",
        noFunds = "Модель провайдерінде қаражат таусылды: теңгерімді немесе кілт шегін толтырыңыз",
        modelNotFound = "Провайдер модельді таппады немесе ол құралдармен жұмыс істемейді, баптауларда басқасын таңдаңыз",
        badRequest = "Провайдер сұрауды қабылдамады: баптаулардағы модель атауын тексеріңіз немесе басқасын таңдаңыз",
        interrupted = "Жауап үзіліп қалды, тағы бір рет көріңіз",
    )

    private val UZ = Strings(
        heard = "Eshitdim",
        running = "Bajarilmoqda",
        openQuote = "\"",
        closeQuote = "\"",
        internalError = "ichki xato",
        tempUnknown = "Joriy harorat nomaʼlum",
        noNavigator = "Navigator oʻrnatilmagan",
        routeFailed = "Yoʻnalish tuzib boʻlmadi",
        addressNotFound = { name ->
            "\"$name\" manzili topilmadi. BYDMate ilovasida \"$name\" joyini qoʻshing yoki navigatorda \"$name\" nuqtasini saqlang"
        },
        homePlace = "Uy",
        workPlace = "Ish",
        agentNotConfigured = "Yordamchi sozlanmagan: kalitni Sozlamalar → Yordamchi → Ulanish boʻlimida kiriting",
        agentDisabled = "Yordamchi oʻchirilgan: aqlli yordamchini Sozlamalar → Yordamchi → Ulanish boʻlimida yoqing",
        noConnection = "Server bilan aloqa yoʻq, oddiy buyruq ayting",
        emptyReply = "Modeldan boʻsh javob",
        loopDetected = "Model takrorlanib qoldi, boshqacha ayting",
        tooManyToolRounds = "Asboblar zanjiri juda uzun",
        badKey = "Ulanish kaliti notoʻgʻri, sozlamalarni tekshiring",
        rateLimit = "Soʻrovlar limiti tugadi, keyinroq urinib koʻring",
        serverUnavailable = "Model serveri mavjud emas, keyinroq urinib koʻring",
        noFunds = "Model provayderida mablagʻ tugadi: balansni yoki kalit limitini toʻldiring",
        modelNotFound = "Provayder modelni topmadi yoki u asboblarni qoʻllab-quvvatlamaydi, sozlamalarda boshqasini tanlang",
        badRequest = "Provayder soʻrovni rad etdi: sozlamalarda model nomini tekshiring yoki boshqasini tanlang",
        interrupted = "Javob uzilib qoldi, yana urinib koʻring",
    )

    private val AR = Strings(
        heard = "سمعت",
        running = "جارٍ التنفيذ",
        internalError = "خطأ داخلي",
        tempUnknown = "درجة الحرارة الحالية غير معروفة",
        noNavigator = "لم يتم تثبيت تطبيق ملاحة",
        routeFailed = "تعذر إنشاء المسار",
        addressNotFound = { name ->
            "لم يتم العثور على العنوان «$name». أضف المكان «$name» في BYDMate أو احفظ النقطة «$name» في تطبيق الملاحة"
        },
        homePlace = "البيت",
        workPlace = "العمل",
        agentNotConfigured = "المساعد غير مُعد: أدخل المفتاح في الإعدادات ← المساعد ← الاتصال",
        agentDisabled = "المساعد متوقف: شغّل المساعد الذكي من الإعدادات ← المساعد ← الاتصال",
        noConnection = "لا يوجد اتصال بالخادم، قل أمراً بسيطاً",
        emptyReply = "رد فارغ من النموذج",
        loopDetected = "دخل النموذج في حلقة متكررة، حاول إعادة الصياغة",
        tooManyToolRounds = "سلسلة الأدوات طويلة جداً",
        badKey = "مفتاح الاتصال غير صالح، تحقق من الإعدادات",
        rateLimit = "تم استنفاد حد الطلبات، حاول لاحقاً",
        serverUnavailable = "خادم النموذج غير متاح، حاول لاحقاً",
        noFunds = "نفد الرصيد لدى مزود النموذج: اشحن الرصيد أو عدّل حد المفتاح",
        modelNotFound = "لم يعثر المزود على النموذج أو أنه لا يدعم الأدوات، اختر نموذجاً آخر من الإعدادات",
        badRequest = "رفض المزود الطلب: تحقق من اسم النموذج في الإعدادات أو اختر نموذجاً آخر",
        interrupted = "انقطع الرد، حاول مرة أخرى",
    )

    private val DE = Strings(
        heard = "Gehört",
        running = "Wird ausgeführt",
        openQuote = "„",
        closeQuote = "“",
        internalError = "interner Fehler",
        tempUnknown = "Aktuelle Temperatur unbekannt",
        noNavigator = "Kein Navigationsprogramm installiert",
        routeFailed = "Route konnte nicht erstellt werden",
        addressNotFound = { name ->
            "Adresse „$name“ nicht gefunden. Füge den Ort „$name“ in BYDMate hinzu oder speichere „$name“ in der Navigation"
        },
        homePlace = "Zuhause",
        workPlace = "Arbeit",
        agentNotConfigured = "Assistent nicht eingerichtet: Schlüssel unter Einstellungen → Assistent → Verbindung eingeben",
        agentDisabled = "Assistent ist aus: Aktiviere den smarten Assistenten unter Einstellungen → Assistent → Verbindung",
        noConnection = "Keine Serververbindung, sag einen einfachen Befehl",
        emptyReply = "Leere Antwort vom Modell",
        loopDetected = "Das Modell hängt in einer Schleife, bitte anders formulieren",
        tooManyToolRounds = "Zu viele Werkzeugschritte",
        badKey = "Verbindungsschlüssel ungültig, prüfe die Einstellungen",
        rateLimit = "Anfragelimit erreicht, versuch es später nochmal",
        serverUnavailable = "Modellserver nicht erreichbar, versuch es später nochmal",
        noFunds = "Guthaben beim Modellanbieter aufgebraucht: lade das Konto oder das Schlüssellimit auf",
        modelNotFound = "Anbieter findet das Modell nicht oder es unterstützt keine Werkzeuge, wähle ein anderes in den Einstellungen",
        badRequest = "Anbieter hat die Anfrage abgelehnt: prüfe den Modellnamen in den Einstellungen oder wähle ein anderes",
        interrupted = "Antwort wurde unterbrochen, versuch es nochmal",
    )

    private val TR = Strings(
        heard = "Duyuldu",
        running = "Yapılıyor",
        openQuote = "\"",
        closeQuote = "\"",
        internalError = "dahili hata",
        tempUnknown = "Mevcut sıcaklık bilinmiyor",
        noNavigator = "Navigasyon uygulaması yüklü değil",
        routeFailed = "Rota oluşturulamadı",
        addressNotFound = { name ->
            "\"$name\" adresi bulunamadı. BYDMate'te \"$name\" yerini ekleyin veya navigasyonda \"$name\" noktasını kaydedin"
        },
        homePlace = "Ev",
        workPlace = "İş",
        agentNotConfigured = "Asistan yapılandırılmadı: anahtarı Ayarlar → Asistan → Bağlantı bölümüne girin",
        agentDisabled = "Asistan kapalı: akıllı asistanı Ayarlar → Asistan → Bağlantı bölümünden açın",
        noConnection = "Sunucu bağlantısı yok, basit bir komut söyleyin",
        emptyReply = "Modelden boş yanıt",
        loopDetected = "Model döngüye girdi, farklı ifade etmeyi deneyin",
        tooManyToolRounds = "Araç zinciri çok uzun",
        badKey = "Bağlantı anahtarı geçersiz, ayarları kontrol edin",
        rateLimit = "İstek limiti doldu, daha sonra tekrar deneyin",
        serverUnavailable = "Model sunucusu kullanılamıyor, daha sonra tekrar deneyin",
        noFunds = "Model sağlayıcısında bakiye bitti: bakiyeyi veya anahtar limitini yenileyin",
        modelNotFound = "Sağlayıcı modeli bulamadı veya araçları desteklemiyor, ayarlardan başka bir model seçin",
        badRequest = "Sağlayıcı isteği reddetti: ayarlardan model adını kontrol edin veya başka bir model seçin",
        interrupted = "Yanıt kesildi, tekrar deneyin",
    )

    private val NL = Strings(
        heard = "Gehoord",
        running = "Bezig",
        openQuote = "\"",
        closeQuote = "\"",
        internalError = "interne fout",
        tempUnknown = "Huidige temperatuur onbekend",
        noNavigator = "Navigatie-app is niet geïnstalleerd",
        routeFailed = "Kon de route niet aanmaken",
        addressNotFound = { name ->
            "Adres \"$name\" niet gevonden. Voeg de plaats \"$name\" toe in BYDMate of sla \"$name\" op in de navigatie"
        },
        homePlace = "Thuis",
        workPlace = "Werk",
        agentNotConfigured = "Assistent is niet ingesteld: voer de sleutel in bij Instellingen → Assistent → Verbinding",
        agentDisabled = "Assistent staat uit: schakel de slimme assistent in via Instellingen → Assistent → Verbinding",
        noConnection = "Geen verbinding met de server, zeg een eenvoudig commando",
        emptyReply = "Leeg antwoord van het model",
        loopDetected = "Model raakte in een lus, probeer het anders te zeggen",
        tooManyToolRounds = "Tool-keten te lang",
        badKey = "Verbindingssleutel ongeldig, controleer de instellingen",
        rateLimit = "Verzoeklimiet bereikt, probeer het later opnieuw",
        serverUnavailable = "Modelserver niet beschikbaar, probeer het later opnieuw",
        noFunds = "Saldo op bij de modelprovider: vul saldo of sleutellimiet aan",
        modelNotFound = "Provider kon het model niet vinden of ondersteunt geen tools, kies een ander model in de instellingen",
        badRequest = "Provider weigerde het verzoek: controleer de modelnaam in de instellingen of kies een ander model",
        interrupted = "Antwoord onderbroken, probeer opnieuw",
    )

    private fun stagePack(language: VoiceLanguage): StagePack = AgentOverlayText.stage(language)
}
