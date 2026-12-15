package com.bydmate.app.agent

import android.util.Log
import com.bydmate.app.agent.poi.BravePlace
import com.bydmate.app.agent.poi.BravePlacePoiClient
import com.bydmate.app.agent.poi.BravePlaceQuery
import com.bydmate.app.data.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Key-gated Brave Search tool pack: local, news, video, image and place search.
 *
 * The pack is advertised only while [SettingsRepository.KEY_BRAVE_API_KEY] is configured
 * ([available]); [execute] reads the key live again so a key removed mid-session fails closed.
 * `offeredInAutomation` is false because these calls spend the driver's paid Brave quota and an
 * automation has no user watching the bill. Every failure collapses to a fixed Russian JSON error;
 * raw Throwable messages and the API key never reach the model or the log.
 */
@Singleton
@Suppress("TooManyFunctions") // five tool branches plus their schema and argument helpers
class BraveToolContributor @Inject constructor(
    private val search: BraveSearchClient,
    private val places: BravePlacePoiClient,
    private val settings: SettingsRepository,
) : AgentToolContributor {

    override val key: String = "brave"

    override val offeredInAutomation: Boolean = false

    override suspend fun available(): Boolean = readKey() != null

    override fun schemas(): List<JSONObject> = toolSchemas

    override fun supports(name: String): Boolean = name in TOOL_NAMES

    override suspend fun execute(call: AgentToolCall, args: JSONObject): String? = when (call.name) {
        TOOL_LOCAL -> localSearch(args)
        TOOL_NEWS -> newsSearch(args)
        TOOL_VIDEO -> videoSearch(args)
        TOOL_IMAGE -> imageSearch(args)
        TOOL_PLACE -> placeSearch(args)
        else -> null
    }

    private suspend fun readKey(): String? = try {
        settings.getString(SettingsRepository.KEY_BRAVE_API_KEY, "").trim().takeIf { it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun localSearch(args: JSONObject): String {
        val query = args.optTrimmed("query") ?: return ERROR_NO_QUERY
        val apiKey = readKey() ?: return ERROR_NO_KEY
        val options = optionsFrom(args, BraveSearchClient.MAX_LOCAL_COUNT)
        return search.localSearch(apiKey, query, options).getOrElse { failureJson(it) }
    }

    private suspend fun newsSearch(args: JSONObject): String {
        val query = args.optTrimmed("query") ?: return ERROR_NO_QUERY
        val apiKey = readKey() ?: return ERROR_NO_KEY
        val options = optionsFrom(args, BraveSearchClient.MAX_NEWS_COUNT)
        return search.newsSearch(apiKey, query, options).getOrElse { failureJson(it) }
    }

    private suspend fun videoSearch(args: JSONObject): String {
        val query = args.optTrimmed("query") ?: return ERROR_NO_QUERY
        val apiKey = readKey() ?: return ERROR_NO_KEY
        val options = optionsFrom(args, BraveSearchClient.MAX_VIDEO_COUNT)
        return search.videoSearch(apiKey, query, options).getOrElse { failureJson(it) }
    }

    private suspend fun imageSearch(args: JSONObject): String {
        val query = args.optTrimmed("query") ?: return ERROR_NO_QUERY
        val apiKey = readKey() ?: return ERROR_NO_KEY
        val options = optionsFrom(args, BraveSearchClient.MAX_IMAGE_COUNT)
        return search.imageSearch(apiKey, query, options).getOrElse { failureJson(it) }
    }

    private suspend fun placeSearch(args: JSONObject): String {
        val query = args.optTrimmed("query")
        val location = args.optTrimmed("location")
        val lat = args.optDouble("latitude", Double.NaN).takeIf { it.isFinite() }
        val lon = args.optDouble("longitude", Double.NaN).takeIf { it.isFinite() }
        val hasCoords = lat != null && lon != null
        if (query == null && location == null && !hasCoords) return ERROR_NEED_ANCHOR
        val apiKey = readKey() ?: return ERROR_NO_KEY
        val radius = args.optDouble("radius", Double.NaN)
            .takeIf { it.isFinite() && it >= 0 }
            ?.coerceIn(0.0, MAX_RADIUS_METERS)
            ?.toInt()
        val queryParams = BravePlaceQuery(
            query = query,
            latitude = lat?.takeIf { lon != null },
            longitude = lon?.takeIf { lat != null },
            location = location,
            radiusMeters = radius,
            count = args.optInt("count", BravePlaceQuery.DEFAULT_TOOL_COUNT)
                .coerceIn(1, BraveSearchClient.MAX_PLACE_COUNT),
            country = args.optTrimmed("country"),
            searchLang = args.optTrimmed("search_lang"),
            uiLang = args.optTrimmed("ui_lang"),
            units = args.optTrimmed("units"),
            safeSearch = args.optTrimmed("safesearch"),
            spellcheck = if (args.has("spellcheck")) args.optBoolean("spellcheck") else null,
        )
        return places.placeSearch(apiKey, queryParams).fold(
            onSuccess = { list -> BraveSearchClient.compactResults(list.map { placeItem(it) }) },
            onFailure = { failureJson(it) },
        )
    }

    private fun optionsFrom(args: JSONObject, maxCount: Int): BraveSearchOptions = BraveSearchOptions(
        count = args.optInt("count", BraveSearchOptions.DEFAULT_RESULT_COUNT).coerceIn(1, maxCount),
        freshness = args.optTrimmed("freshness"),
        country = args.optTrimmed("country"),
        searchLang = args.optTrimmed("search_lang"),
        safeSearch = args.optTrimmed("safesearch"),
    )

    private fun placeItem(place: BravePlace): JSONObject {
        val item = JSONObject().put("title", BraveSearchClient.clip(place.name, BraveSearchClient.MAX_TITLE))
        place.address?.takeIf { it.isNotBlank() }?.let {
            item.put("address", BraveSearchClient.clip(it, BraveSearchClient.MAX_ADDRESS))
        }
        place.phone?.takeIf { it.isNotBlank() }?.let {
            item.put("phone", BraveSearchClient.clip(it, BraveSearchClient.MAX_PHONE))
        }
        place.todayHours?.let { item.put("hours", BraveSearchClient.clip(it, BraveSearchClient.MAX_HOURS)) }
        place.rating?.let { item.put("rating", BraveSearchClient.clip(it, BraveSearchClient.MAX_RATING)) }
        if (place.categories.isNotEmpty()) {
            val joined = place.categories.take(MAX_CATEGORIES).joinToString(", ")
            item.put("categories", BraveSearchClient.clip(joined, MAX_CATEGORIES_CHARS))
        }
        place.latitude?.let { item.put("lat", roundCoordinate(it)) }
        place.longitude?.let { item.put("lon", roundCoordinate(it)) }
        place.url?.takeIf { it.isNotBlank() }?.let {
            item.put("url", BraveSearchClient.clip(it, BraveSearchClient.MAX_URL))
        }
        return item
    }

    private fun roundCoordinate(value: Double): Double = Math.round(value * COORD_SCALE) / COORD_SCALE

    private fun failureJson(error: Throwable): String {
        if (error is CancellationException) throw error
        Log.w(TAG, "brave tool failed: ${error.javaClass.simpleName}")
        return ERROR_FAILED
    }

    private fun JSONObject.optTrimmed(name: String): String? =
        optString(name).trim().takeIf { it.isNotEmpty() }

    private fun functionSchema(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String> = emptyList(),
    ): JSONObject = JSONObject().put("type", "function").put(
        "function",
        JSONObject()
            .put("name", name)
            .put("description", description)
            .put(
                "parameters",
                JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray(required)),
            ),
    )

    private fun prop(description: String, type: String = "string"): JSONObject =
        JSONObject().put("type", type).put("description", description)

    private val toolSchemas: List<JSONObject> = listOf(
        functionSchema(
            TOOL_LOCAL,
            "Локальный поиск Brave: сайты и места рядом.",
            JSONObject()
                .put("query", prop("что искать"))
                .put("count", prop("результатов 1-20, по умолчанию 5", "integer"))
                .put("freshness", prop("свежесть: pd|pw|pm|py или даты"))
                .put("country", prop("код страны, напр. RU"))
                .put("search_lang", prop("код языка, напр. ru"))
                .put("safesearch", prop("off|moderate|strict")),
            listOf("query"),
        ),
        functionSchema(
            TOOL_NEWS,
            "Новости Brave по запросу.",
            JSONObject()
                .put("query", prop("что искать"))
                .put("count", prop("результатов 1-50, по умолчанию 5", "integer"))
                .put("freshness", prop("свежесть: pd|pw|pm|py или даты"))
                .put("country", prop("код страны, напр. RU"))
                .put("search_lang", prop("код языка, напр. ru"))
                .put("safesearch", prop("off|moderate|strict")),
            listOf("query"),
        ),
        functionSchema(
            TOOL_VIDEO,
            "Видео Brave по запросу.",
            JSONObject()
                .put("query", prop("что искать"))
                .put("count", prop("результатов 1-50, по умолчанию 5", "integer"))
                .put("freshness", prop("свежесть: pd|pw|pm|py или даты"))
                .put("country", prop("код страны, напр. RU"))
                .put("search_lang", prop("код языка, напр. ru"))
                .put("safesearch", prop("off|moderate|strict")),
            listOf("query"),
        ),
        functionSchema(
            TOOL_IMAGE,
            "Картинки Brave по запросу.",
            JSONObject()
                .put("query", prop("что искать"))
                .put("count", prop("результатов 1-200, по умолчанию 5", "integer"))
                .put("country", prop("код страны, напр. RU"))
                .put("search_lang", prop("код языка, напр. ru"))
                .put("safesearch", prop("off|strict")),
            listOf("query"),
        ),
        functionSchema(
            TOOL_PLACE,
            "Места Brave: адрес, телефон, часы, рейтинг. Нужен query, location или координаты.",
            JSONObject()
                .put("query", prop("название или категория места"))
                .put("latitude", prop("широта центра", "number"))
                .put("longitude", prop("долгота центра", "number"))
                .put("location", prop("город или адрес"))
                .put("radius", prop("радиус в метрах", "integer"))
                .put("count", prop("результатов 1-50, по умолчанию 5", "integer"))
                .put("country", prop("код страны, напр. RU"))
                .put("search_lang", prop("код языка, напр. ru"))
                .put("ui_lang", prop("язык интерфейса, напр. ru-RU"))
                .put("units", prop("metric или imperial"))
                .put("safesearch", prop("off|moderate|strict"))
                .put("spellcheck", prop("исправлять опечатки", "boolean")),
        ),
    )

    private companion object {
        const val TAG = "BraveTools"
        const val TOOL_LOCAL = "brave_local_search"
        const val TOOL_NEWS = "brave_news_search"
        const val TOOL_VIDEO = "brave_video_search"
        const val TOOL_IMAGE = "brave_image_search"
        const val TOOL_PLACE = "brave_place_search"
        val TOOL_NAMES = setOf(TOOL_LOCAL, TOOL_NEWS, TOOL_VIDEO, TOOL_IMAGE, TOOL_PLACE)
        const val MAX_CATEGORIES = 3
        const val MAX_CATEGORIES_CHARS = 100
        const val MAX_RADIUS_METERS = 1_000_000.0
        const val COORD_SCALE = 100_000.0
        const val ERROR_NO_KEY = """{"error":"Brave Search недоступен: нет ключа"}"""
        const val ERROR_NO_QUERY = """{"error":"не указан запрос"}"""
        const val ERROR_NEED_ANCHOR = """{"error":"не указан запрос или место"}"""
        const val ERROR_FAILED = """{"error":"поиск Brave не удался"}"""
    }
}
