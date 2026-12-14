package com.bydmate.app.voice

import com.bydmate.app.agent.AgentOrchestrator
import com.bydmate.app.agent.LlmAgentBackend

/**
 * Localized overlay banners and built-in refusal/error messages for the voice assistant,
 * covering every [VoiceLanguage]. Pure Kotlin, zero Android dependencies.
 */
@Suppress("TooManyFunctions") // one small formatter per overlay banner and built-in reason
object VoiceOverlayText {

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

    fun filler(language: VoiceLanguage, toolName: String): String {
        val s = strings(language)
        return when (toolName) {
            "web_search", "find_chargers", "where_am_i" -> s.fillerSearch
            else -> s.fillerCheck
        }
    }

    fun forgotAllDone(language: VoiceLanguage): String = agent(language).forgotAllDone

    fun confirmTitle(language: VoiceLanguage): String = agent(language).confirmTitle

    fun dangerousActionSummary(language: VoiceLanguage, key: String): String? =
        agent(language).dangerousActions[key]

    fun actionConfirmedStatus(language: VoiceLanguage): String = agent(language).confirmedStatus

    fun actionDeniedError(language: VoiceLanguage): String = agent(language).deniedError

    fun actionFailedFallback(language: VoiceLanguage): String = agent(language).failedFallback

    fun screenOffSpeedUnknown(language: VoiceLanguage): String = agent(language).screenOffSpeedUnknown

    fun screenOffMovingBlocked(language: VoiceLanguage): String = agent(language).screenOffMovingBlocked

    private val KNOWN_ERRORS: Map<String, (Strings) -> String> = mapOf(
        AgentOrchestrator.NOT_CONFIGURED_TEXT to { it.agentNotConfigured },
        AgentOrchestrator.NO_CONNECTION_TEXT to { it.noConnection },
        AgentOrchestrator.EMPTY_REPLY_TEXT to { it.emptyReply },
        AgentOrchestrator.LOOP_TEXT to { it.loopDetected },
        AgentOrchestrator.TOO_MANY_TOOL_ROUNDS_TEXT to { it.tooManyToolRounds },
        LlmAgentBackend.ERR_BAD_KEY to { it.badKey },
        LlmAgentBackend.ERR_RATE_LIMIT to { it.rateLimit },
        LlmAgentBackend.ERR_SERVER_UNAVAILABLE to { it.serverUnavailable },
        LlmAgentBackend.ERR_NO_FUNDS to { it.noFunds },
        LlmAgentBackend.ERR_MODEL_NOT_FOUND to { it.modelNotFound },
        LlmAgentBackend.ERR_BAD_REQUEST to { it.badRequest },
        LlmAgentBackend.ERR_INTERRUPTED to { it.interrupted },
    )

    fun localizeKnownError(language: VoiceLanguage, raw: String): String =
        KNOWN_ERRORS[raw]?.invoke(strings(language)) ?: raw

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
        val fillerSearch: String,
        val fillerCheck: String,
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
        agentNotConfigured = AgentOrchestrator.NOT_CONFIGURED_TEXT,
        noConnection = AgentOrchestrator.NO_CONNECTION_TEXT,
        emptyReply = AgentOrchestrator.EMPTY_REPLY_TEXT,
        loopDetected = AgentOrchestrator.LOOP_TEXT,
        tooManyToolRounds = AgentOrchestrator.TOO_MANY_TOOL_ROUNDS_TEXT,
        badKey = LlmAgentBackend.ERR_BAD_KEY,
        rateLimit = LlmAgentBackend.ERR_RATE_LIMIT,
        serverUnavailable = LlmAgentBackend.ERR_SERVER_UNAVAILABLE,
        noFunds = LlmAgentBackend.ERR_NO_FUNDS,
        modelNotFound = LlmAgentBackend.ERR_MODEL_NOT_FOUND,
        badRequest = LlmAgentBackend.ERR_BAD_REQUEST,
        interrupted = LlmAgentBackend.ERR_INTERRUPTED,
        fillerSearch = "Сейчас посмотрю.",
        fillerCheck = "Секунду, проверяю.",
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
        fillerSearch = "Let me look that up.",
        fillerCheck = "One moment, checking.",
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
        fillerSearch = "Un momento, lo busco.",
        fillerCheck = "Un segundo, compruebo.",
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
        fillerSearch = "Chwileczkę, sprawdzam.",
        fillerCheck = "Sekundę, już patrzę.",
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
        fillerSearch = "Un moment, caut acum.",
        fillerCheck = "O secundă, verific.",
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
        fillerSearch = "Зараз подивлюсь.",
        fillerCheck = "Секунду, перевіряю.",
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
        fillerSearch = "Қазір қараймын.",
        fillerCheck = "Бір секунд, тексеремін.",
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
        fillerSearch = "Hozir qarab chiqaman.",
        fillerCheck = "Bir soniya, tekshiraman.",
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
        fillerSearch = "لحظة واحدة، أبحث الآن.",
        fillerCheck = "ثانية، أتحقق الآن.",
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
        fillerSearch = "Einen Moment, ich schaue nach.",
        fillerCheck = "Sekunde, ich prüfe das.",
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
        fillerSearch = "Bir saniye, bakıyorum.",
        fillerCheck = "Hemen kontrol ediyorum.",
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
        fillerSearch = "Een moment, ik kijk even.",
        fillerCheck = "Ik controleer het direct.",
    )

    private fun agent(language: VoiceLanguage): AgentPack = AgentOverlayText.pack(language)
}
