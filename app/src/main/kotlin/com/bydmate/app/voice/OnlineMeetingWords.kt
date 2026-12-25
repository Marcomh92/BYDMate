package com.bydmate.app.voice

/**
 * Product names, meeting words and join lead-ins of online meetings, in the languages calendars
 * write them in. A calendar location made only of these is not a place.
 */
object OnlineMeetingWords {
    val MARKERS: List<String> = listOf(
        "microsoft teams meeting", "microsoft teams", "teams meeting", "teams",
        "teams.microsoft.com", "teams.live.com", "google meet", "meet.google.com",
        "zoom meeting", "zoom.us", "zoom", "webex", "skype meeting", "skype",
        "online meeting", "online", "video call", "video meeting",
        "join the meeting now", "join the meeting", "join meeting", "join with", "join via",
        "join now", "join link", "meeting link", "join",
        // Teams and Zoom lead-ins written without the word "meeting"
        "click here to join the meeting", "click here to join",
        // Dutch
        "microsoft teams-vergadering", "microsoft teams vergadering", "teams-vergadering",
        "teams vergadering", "online vergadering", "onlinevergadering", "videovergadering",
        "microsoft teams-meeting", "teams-meeting", "zoom-meeting", "skype-meeting",
        "online-meeting", "video-meeting", "google meet-vergadering", "zoom-vergadering",
        "zoom vergadering", "skype-vergadering", "online-vergadering",
        "videogesprek", "via microsoft teams", "via teams", "via zoom", "deelnemen",
        // German, French, Spanish, Italian, Portuguese, Russian
        "microsoft teams-besprechung", "teams-besprechung", "online-besprechung",
        "onlinebesprechung", "videokonferenz", "réunion microsoft teams", "réunion teams",
        "réunion en ligne", "visioconférence", "reunión de microsoft teams", "reunión en línea",
        "videollamada", "riunione di microsoft teams", "riunione online", "videochiamata",
        "reunião do microsoft teams", "reunião online", "videochamada",
        "собрание microsoft teams", "онлайн-встреча", "онлайн", "видеовстреча",
    )
}
