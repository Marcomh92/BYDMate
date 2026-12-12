package com.bydmate.app.voice

/**
 * Per-language agent copy: confirmation, denial, screen-off, and dangerous-action names.
 * Split out of [VoiceOverlayText] so that overlay string table stays a readable size.
 */
internal object AgentOverlayText {

    /** Copy for [language]; every catalog language has an entry. */
    fun pack(language: VoiceLanguage): AgentPack = AGENT_TEXT.getValue(language)

    private val AGENT_TEXT: Map<VoiceLanguage, AgentPack> = mapOf(
        VoiceLanguage.RU to AgentPack(
            forgotAllDone = "Хорошо, я всё забыл.", confirmTitle = "Голосовой агент",
            confirmedStatus = "ожидает подтверждения на экране",
            deniedError = "нужно подтверждение на экране, но нет разрешения на оверлей",
            failedFallback = "не выполнено",
            screenOffSpeedUnknown = "скорость неизвестна, экран не выключаю",
            screenOffMovingBlocked = "нельзя выключить экран в движении",
            dangerousActions = mapOf(
                "front_trunk_open" to "Открыть передний багажник", "rear_trunk_open" to "Открыть багажник",
                "doors_unlock" to "Разблокировать двери", "sentry_off" to "Выключить охрану", "call" to "Позвонить",
                "toggle_locks" to "Переключить замки дверей", "toggle_trunk" to "Переключить багажник",
                "toggle_front_trunk" to "Переключить передний багажник", "toggle_sentry" to "Переключить режим охраны",
            ),
        ),
        VoiceLanguage.EN to AgentPack(
            forgotAllDone = "Done, I've cleared everything I remembered.", confirmTitle = "Voice assistant",
            confirmedStatus = "awaiting confirmation on screen",
            deniedError = "screen confirmation is required, but overlay permission is not granted",
            failedFallback = "action failed",
            screenOffSpeedUnknown = "speed is unknown, cannot turn off the screen",
            screenOffMovingBlocked = "cannot turn off the screen while moving",
            dangerousActions = mapOf(
                "front_trunk_open" to "Open front trunk", "rear_trunk_open" to "Open rear trunk",
                "doors_unlock" to "Unlock doors", "sentry_off" to "Turn off sentry mode", "call" to "Place a call",
                "toggle_locks" to "Toggle door locks", "toggle_trunk" to "Toggle rear trunk",
                "toggle_front_trunk" to "Toggle front trunk", "toggle_sentry" to "Toggle sentry mode",
            ),
        ),
        VoiceLanguage.ES to AgentPack(
            forgotAllDone = "Listo, borré todo lo que recordaba.", confirmTitle = "Asistente de voz",
            confirmedStatus = "esperando confirmación en pantalla",
            deniedError = "se requiere confirmación en pantalla, pero falta el permiso de superposición",
            failedFallback = "no se pudo completar",
            screenOffSpeedUnknown = "velocidad desconocida, no puedo apagar la pantalla",
            screenOffMovingBlocked = "no se puede apagar la pantalla en movimiento",
            dangerousActions = mapOf(
                "front_trunk_open" to "Abrir el maletero delantero", "rear_trunk_open" to "Abrir el maletero",
                "doors_unlock" to "Desbloquear las puertas", "sentry_off" to "Desactivar el modo centinela",
                "call" to "Realizar una llamada", "toggle_locks" to "Alternar bloqueos de puertas",
                "toggle_trunk" to "Alternar maletero", "toggle_front_trunk" to "Alternar maletero delantero",
                "toggle_sentry" to "Alternar modo centinela",
            ),
        ),
        VoiceLanguage.PL to AgentPack(
            forgotAllDone = "Gotowe, usunąłem wszystko, co pamiętałem.", confirmTitle = "Asystent głosowy",
            confirmedStatus = "oczekuje na potwierdzenie na ekranie",
            deniedError = "wymagane jest potwierdzenie na ekranie, ale brak uprawnienia nakładki",
            failedFallback = "nie udało się wykonać",
            screenOffSpeedUnknown = "prędkość nieznana, nie wyłączam ekranu",
            screenOffMovingBlocked = "nie można wyłączyć ekranu podczas jazdy",
            dangerousActions = mapOf(
                "front_trunk_open" to "Otwórz przedni bagażnik", "rear_trunk_open" to "Otwórz bagażnik",
                "doors_unlock" to "Odblokuj drzwi", "sentry_off" to "Wyłącz tryb wartownika",
                "call" to "Wykonaj połączenie", "toggle_locks" to "Przełącz zamki drzwi",
                "toggle_trunk" to "Przełącz bagażnik", "toggle_front_trunk" to "Przełącz przedni bagażnik",
                "toggle_sentry" to "Przełącz tryb wartownika",
            ),
        ),
        VoiceLanguage.RO to AgentPack(
            forgotAllDone = "Gata, am șters tot ce reținusem.", confirmTitle = "Asistent vocal",
            confirmedStatus = "așteaptă confirmarea pe ecran",
            deniedError = "este necesară confirmarea pe ecran, dar lipsește permisiunea de suprapunere",
            failedFallback = "acțiunea a eșuat",
            screenOffSpeedUnknown = "viteza este necunoscută, nu opresc ecranul",
            screenOffMovingBlocked = "nu se poate opri ecranul în mers",
            dangerousActions = mapOf(
                "front_trunk_open" to "Deschide portbagajul față", "rear_trunk_open" to "Deschide portbagajul",
                "doors_unlock" to "Deblochează ușile", "sentry_off" to "Oprește modul santinelă",
                "call" to "Inițiază apel", "toggle_locks" to "Comută încuietorile ușilor",
                "toggle_trunk" to "Comută portbagajul", "toggle_front_trunk" to "Comută portbagajul față",
                "toggle_sentry" to "Comută modul santinelă",
            ),
        ),
        VoiceLanguage.UK to AgentPack(
            forgotAllDone = "Добре, я все забув.", confirmTitle = "Голосовий помічник",
            confirmedStatus = "очікує підтвердження на екрані",
            deniedError = "потрібне підтвердження на екрані, але немає дозволу на оверлей",
            failedFallback = "не виконано",
            screenOffSpeedUnknown = "швидкість невідома, екран не вимикаю",
            screenOffMovingBlocked = "не можна вимикати екран під час руху",
            dangerousActions = mapOf(
                "front_trunk_open" to "Відкрити передній багажник", "rear_trunk_open" to "Відкрити багажник",
                "doors_unlock" to "Розблокувати двері", "sentry_off" to "Вимкнути охорону", "call" to "Подзвонити",
                "toggle_locks" to "Перемкнути замки дверей", "toggle_trunk" to "Перемкнути багажник",
                "toggle_front_trunk" to "Перемкнути передній багажник", "toggle_sentry" to "Перемкнути режим охорони",
            ),
        ),
        VoiceLanguage.KK to AgentPack(
            forgotAllDone = "Жақсы, есімдегінің бәрін өшірдім.", confirmTitle = "Дауыстық көмекші",
            confirmedStatus = "экранда растауды күтуде",
            deniedError = "экранда растау қажет, бірақ үстіңгі қабат рұқсаты жоқ",
            failedFallback = "орындалмады",
            screenOffSpeedUnknown = "жылдамдық белгісіз, экранды өшірмеймін",
            screenOffMovingBlocked = "қозғалыс кезінде экранды өшіруге болмайды",
            dangerousActions = mapOf(
                "front_trunk_open" to "Алдыңғы жүксалғышты ашу", "rear_trunk_open" to "Жүксалғышты ашу",
                "doors_unlock" to "Есіктерді ашу", "sentry_off" to "Күзет режимін өшіру", "call" to "Қоңырау шалу",
                "toggle_locks" to "Есік құлыптарын ауыстыру", "toggle_trunk" to "Жүксалғышты ауыстыру",
                "toggle_front_trunk" to "Алдыңғы жүксалғышты ауыстыру", "toggle_sentry" to "Күзет режимін ауыстыру",
            ),
        ),
        VoiceLanguage.UZ to AgentPack(
            forgotAllDone = "Tayyor, eslab qolgan hamma narsani oʻchirdim.", confirmTitle = "Ovozli yordamchi",
            confirmedStatus = "ekranda tasdiqlash kutilmoqda",
            deniedError = "ekranda tasdiqlash kerak, lekin ustki oyna ruxsati berilmagan",
            failedFallback = "bajarilmadi",
            screenOffSpeedUnknown = "tezlik nomaʼlum, ekranni oʻchirmayman",
            screenOffMovingBlocked = "harakat paytida ekranni oʻchirib boʻlmaydi",
            dangerousActions = mapOf(
                "front_trunk_open" to "Old yukxonani ochish", "rear_trunk_open" to "Yukxonani ochish",
                "doors_unlock" to "Eshiklarni qulfdan chiqarish", "sentry_off" to "Qoʻriqlash rejimini oʻchirish",
                "call" to "Qoʻngʻiroq qilish", "toggle_locks" to "Eshik qulflarini almashtirish",
                "toggle_trunk" to "Yukxonani almashtirish", "toggle_front_trunk" to "Old yukxonani almashtirish",
                "toggle_sentry" to "Qoʻriqlash rejimini almashtirish",
            ),
        ),
        VoiceLanguage.AR to AgentPack(
            forgotAllDone = "تم، مسحت كل ما كنت أتذكره.", confirmTitle = "المساعد الصوتي",
            confirmedStatus = "بانتظار التأكيد على الشاشة",
            deniedError = "يلزم التأكيد على الشاشة، لكن إذن العرض فوق التطبيقات غير ممنوح",
            failedFallback = "تعذر التنفيذ",
            screenOffSpeedUnknown = "السرعة غير معروفة، لن أطفئ الشاشة",
            screenOffMovingBlocked = "لا يمكن إطفاء الشاشة أثناء القيادة",
            dangerousActions = mapOf(
                "front_trunk_open" to "فتح الصندوق الأمامي", "rear_trunk_open" to "فتح الصندوق الخلفي",
                "doors_unlock" to "فتح أقفال الأبواب", "sentry_off" to "إيقاف وضع الحراسة", "call" to "إجراء مكالمة",
                "toggle_locks" to "تبديل أقفال الأبواب", "toggle_trunk" to "تبديل الصندوق الخلفي",
                "toggle_front_trunk" to "تبديل الصندوق الأمامي", "toggle_sentry" to "تبديل وضع الحراسة",
            ),
        ),
        VoiceLanguage.DE to AgentPack(
            forgotAllDone = "Erledigt, ich habe alles vergessen.", confirmTitle = "Sprachassistent",
            confirmedStatus = "wartet auf Bestätigung am Bildschirm",
            deniedError = "Bestätigung am Bildschirm erforderlich, aber Overlay-Berechtigung fehlt",
            failedFallback = "nicht ausgeführt",
            screenOffSpeedUnknown = "Geschwindigkeit unbekannt, Bildschirm bleibt an",
            screenOffMovingBlocked = "Bildschirm kann während der Fahrt nicht ausgeschaltet werden",
            dangerousActions = mapOf(
                "front_trunk_open" to "Vorderen Kofferraum öffnen", "rear_trunk_open" to "Kofferraum öffnen",
                "doors_unlock" to "Türen entriegeln", "sentry_off" to "Wächtermodus ausschalten",
                "call" to "Anruf starten", "toggle_locks" to "Türverriegelung umschalten",
                "toggle_trunk" to "Kofferraum umschalten", "toggle_front_trunk" to "Vorderen Kofferraum umschalten",
                "toggle_sentry" to "Wächtermodus umschalten",
            ),
        ),
        VoiceLanguage.TR to AgentPack(
            forgotAllDone = "Tamam, hatırladığım her şeyi sildim.", confirmTitle = "Sesli asistan",
            confirmedStatus = "ekranda onay bekleniyor",
            deniedError = "ekranda onay gerekiyor ancak üst pencere izni verilmemiş",
            failedFallback = "gerçekleştirilemedi",
            screenOffSpeedUnknown = "hız bilinmiyor, ekranı kapatmıyorum",
            screenOffMovingBlocked = "hareket halindeyken ekran kapatılamaz",
            dangerousActions = mapOf(
                "front_trunk_open" to "Ön bagajı aç", "rear_trunk_open" to "Bagajı aç",
                "doors_unlock" to "Kapı kilitlerini aç", "sentry_off" to "Nöbetçi modunu kapat",
                "call" to "Arama yap", "toggle_locks" to "Kapı kilitlerini değiştir",
                "toggle_trunk" to "Bagajı değiştir", "toggle_front_trunk" to "Ön bagajı değiştir",
                "toggle_sentry" to "Nöbetçi modunu değiştir",
            ),
        ),
        VoiceLanguage.NL to AgentPack(
            forgotAllDone = "Oké, ik ben alles vergeten.", confirmTitle = "Spraakassistent",
            confirmedStatus = "wacht op bevestiging op het scherm",
            deniedError = "bevestiging op het scherm nodig, maar overlay-rechten ontbreken",
            failedFallback = "niet uitgevoerd",
            screenOffSpeedUnknown = "snelheid onbekend, ik laat het scherm aan",
            screenOffMovingBlocked = "scherm kan niet uit tijdens het rijden",
            dangerousActions = mapOf(
                "front_trunk_open" to "Voorste kofferbak openen", "rear_trunk_open" to "Kofferbak openen",
                "doors_unlock" to "Deuren ontgrendelen", "sentry_off" to "Bewakingsmodus uitschakelen",
                "call" to "Bellen", "toggle_locks" to "Deurvergrendeling wisselen",
                "toggle_trunk" to "Kofferbak wisselen", "toggle_front_trunk" to "Voorste kofferbak wisselen",
                "toggle_sentry" to "Bewakingsmodus wisselen",
            ),
        ),
    )
}

/** Agent copy for one language: outcome lines plus the human names of dangerous actions. */
internal data class AgentPack(
    val forgotAllDone: String,
    val confirmTitle: String,
    val confirmedStatus: String,
    val deniedError: String,
    val failedFallback: String,
    val screenOffSpeedUnknown: String,
    val screenOffMovingBlocked: String,
    val dangerousActions: Map<String, String>,
)
