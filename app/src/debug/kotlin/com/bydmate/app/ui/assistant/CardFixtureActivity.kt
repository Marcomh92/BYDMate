package com.bydmate.app.ui.assistant

import android.content.res.Resources
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.assistant.cards.CallNumber
import com.bydmate.app.assistant.cards.CardAction
import com.bydmate.app.assistant.cards.CardSpec
import com.bydmate.app.assistant.cards.CardTextProvider
import com.bydmate.app.assistant.cards.CardValidation
import com.bydmate.app.assistant.cards.CardValidator
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.cards.ConfirmationCardFactory
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardButton
import com.bydmate.app.assistant.cards.EntityCardSubject
import com.bydmate.app.assistant.cards.ImageRefStore
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.InfoCardButton
import com.bydmate.app.assistant.cards.InfoMetric
import com.bydmate.app.assistant.cards.InfoRow
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.cards.MetricTone
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.CardTextSize
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.Proposal
import com.bydmate.app.assistant.safety.SensitiveActionKind
import com.bydmate.app.assistant.stage.CardCountdown
import com.bydmate.app.assistant.stage.CardTapListener
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.ui.overlay.OverlayGeometry
import com.bydmate.app.ui.theme.BYDMateOverlayTheme
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.ThemeMode
import com.bydmate.app.ui.theme.ThemeModeController
import com.bydmate.app.util.appLocalizedContext
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlin.math.roundToInt
import org.json.JSONObject

/**
 * Debug-only QA harness for the P2-U3 card window and templates. It exists only in debug builds.
 *
 * Launch with `am start -n com.bydmate.app/.ui.assistant.CardFixtureActivity --es fixture <id>
 * --es lang ru|en --es size standard|large --es theme day|night --es ring half|counting|paused
 * --es font 1.0|1.3` (the last two being the app font scale and the in-app "Card text size").
 * `ring=counting` starts the close ring full and drains it in real time, `ring=paused` holds it
 * at half as a paused countdown, and the default `ring=half` starts at half and keeps counting.
 * The activity applies the in-app language, the "Card text size" setting and the theme, shows one
 * fixture card through the real [CardWindow] below the anchor a voice overlay would use, and logs
 * `P2U3 FIXTURE ...` with the measured window and content sizes. Fixtures are validator-limit
 * cards, except `info_long` (unvalidated, long enough to scroll); `info_short` is a one-button
 * card and `info_image` carries a picture, taken from `--es image <https url>` when given.
 */
@AndroidEntryPoint
class CardFixtureActivity : ComponentActivity() {
    @Inject
    lateinit var themeModeController: ThemeModeController

    @Inject
    lateinit var assistantSettings: AssistantSettings

    @Inject
    lateinit var localePreferences: LocalePreferences

    @Inject
    lateinit var imageRefStore: ImageRefStore

    private val cardWindow by lazy { CardWindow(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val fixture = intent.getStringExtra(EXTRA_FIXTURE) ?: FIXTURE_ENTITY_PLACE
        val lang = intent.getStringExtra(EXTRA_LANG) ?: "ru"
        val size = intent.getStringExtra(EXTRA_SIZE) ?: "standard"
        val theme = intent.getStringExtra(EXTRA_THEME) ?: "day"
        val ring = intent.getStringExtra(EXTRA_RING) ?: "half"
        val appFont = intent.getStringExtra(EXTRA_FONT) ?: "1.0"

        localePreferences.setLanguage(lang)
        localePreferences.setFontScale(appFont.toFloatOrNull() ?: 1.0f)
        assistantSettings.setCardTextSize(if (size == "large") CardTextSize.LARGE else CardTextSize.STANDARD)
        themeModeController.setMode(if (theme == "night") ThemeMode.DARK else ThemeMode.LIGHT)

        val caption = "P2U3 fixture=$fixture lang=$lang size=$size appFont=$appFont theme=$theme ring=$ring"
        setContent {
            BYDMateOverlayTheme(context = applicationContext, applyFontScale = false) {
                Box(modifier = Modifier.fillMaxSize().background(BydTheme.colors.navyDark)) {
                    Text(
                        text = caption,
                        color = BydTheme.colors.textSecondary,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }

        val appContext = applicationContext
        val card = validatedFixtureCard(fixture) ?: return
        val countdown = fixtureCountdown(ring)
        cardWindow.listener = loggingListener(countdown) { id, next -> cardWindow.updateCountdown(id, next) }
        val metrics = appContext.resources.displayMetrics
        val density = metrics.density
        cardWindow.onAnchor(
            OverlayGeometry(
                x = (FIXTURE_X_DP * density).roundToInt(),
                pillBottomY = (FIXTURE_PILL_BOTTOM_DP * density).roundToInt(),
                dialogBottomY = (FIXTURE_DIALOG_BOTTOM_DP * density).roundToInt(),
                screenHeightPx = metrics.heightPixels,
            ),
        )
        cardWindow.showCard(card, countdown) {}
        if (ring == RING_PAUSED) {
            cardWindow.updateCountdown(card.id, countdown)
        }
        Handler(Looper.getMainLooper()).postDelayed({ logMetrics(fixture, lang, size, theme, appFont) }, METRICS_DELAY_MS)
    }

    override fun onDestroy() {
        cardWindow.onAnchor(null)
        super.onDestroy()
    }

    /**
     * The card of [fixture] after validation, or null (logged) when the validator rejects it. The
     * long fixture skips validation: the limits keep every validated card too short to scroll.
     */
    private fun validatedFixtureCard(fixture: String): CardSpec? {
        val appContext = applicationContext
        val text = AndroidCardTextProvider(appContext)
        val res = appContext.appLocalizedContext().resources
        if (fixture == FIXTURE_INFO_LONG) return infoLongCard(res)
        val spec = if (fixture == FIXTURE_INFO_IMAGE) {
            val imageUrl = intent.getStringExtra(EXTRA_IMAGE) ?: DEFAULT_IMAGE_URL
            infoRowsCard(res).copy(imageRef = imageRefStore.register(imageUrl))
        } else {
            buildFixtureCard(fixture, text, res)
        }
        return when (val validation = CardValidator.validate(spec, imageRefStore)) {
            is CardValidation.Valid -> {
                if (validation.warnings.isNotEmpty()) {
                    Log.w(TAG, "P2U3 FIXTURE $fixture validator warnings: ${validation.warnings}")
                }
                validation.card
            }
            is CardValidation.Invalid -> {
                Log.e(TAG, "P2U3 FIXTURE $fixture invalid: ${validation.hint}")
                null
            }
        }
    }

    private fun logMetrics(fixture: String, lang: String, size: String, theme: String, appFont: String) {
        val measured = cardWindow.lastMetrics()
        if (measured == null) {
            Log.w(TAG, "P2U3 FIXTURE $fixture lang=$lang size=$size theme=$theme metrics unavailable")
            return
        }
        Log.i(
            TAG,
            "P2U3 FIXTURE $fixture lang=$lang size=$size theme=$theme appFont=$appFont sysFont=${measured.fontScale} " +
                "screen=${measured.screenWidthPx}x${measured.screenHeightPx} density=${measured.density} " +
                "cardX=${measured.xPx} cardY=${measured.yPx} cardW=${measured.widthPx} maxH=${measured.maxHeightPx} " +
                "contentW=${measured.contentWidthPx} contentH=${measured.contentHeightPx} " +
                "titleLines=${measured.titleMaxLines} fits=${measured.fits}",
        )
    }
}

private const val TAG = "P2U3"
private const val CARD_ID = "k1"
private const val EXTRA_FIXTURE = "fixture"
private const val EXTRA_LANG = "lang"
private const val EXTRA_SIZE = "size"
private const val EXTRA_THEME = "theme"
private const val EXTRA_RING = "ring"
private const val EXTRA_FONT = "font"
private const val RING_PAUSED = "paused"
private const val FIXTURE_ENTITY_PLACE = "entity_place"
private const val FIXTURE_ENTITY_CONTACT = "entity_contact"
private const val FIXTURE_ENTITY_WEATHER = "entity_weather"
private const val FIXTURE_LIST_REFS = "list_4refs"
private const val FIXTURE_LIST_OPTIONS = "list_4options"
private const val FIXTURE_INFO_METRICS = "info_3metrics"
private const val FIXTURE_INFO_ROWS = "info_2rows"
private const val FIXTURE_CONFIRM_CALL = "confirm_call"
private const val FIXTURE_CONFIRM_NUMBERS = "confirm_numbers"
private const val FIXTURE_INFO_LONG = "info_long"
private const val FIXTURE_INFO_SHORT = "info_short"
private const val FIXTURE_INFO_IMAGE = "info_image"
private const val EXTRA_IMAGE = "image"
private const val DEFAULT_IMAGE_URL = "https://www.gstatic.com/webp/gallery/1.jpg"
private const val LONG_ROW_COUNT = 10
private const val FIXTURE_X_DP = 48f
private const val FIXTURE_PILL_BOTTOM_DP = 92f
private const val FIXTURE_DIALOG_BOTTOM_DP = 108f
private const val FIXTURE_TTL_MS = 20_000L
private const val METRICS_DELAY_MS = 700L

private fun fixtureCountdown(ring: String): CardCountdown {
    val half = FIXTURE_TTL_MS / 2
    return when (ring) {
        "counting" -> CardCountdown(totalMs = FIXTURE_TTL_MS, remainingMs = FIXTURE_TTL_MS, paused = false, counting = true)
        RING_PAUSED -> CardCountdown(totalMs = FIXTURE_TTL_MS, remainingMs = half, paused = true, counting = true)
        else -> CardCountdown(totalMs = FIXTURE_TTL_MS, remainingMs = half, paused = false, counting = true)
    }
}

/**
 * Logs every tap; a pause toggle is also fed back through [updateCountdown] the way the Stage
 * would, so the header button and ring follow.
 */
private fun loggingListener(
    countdown: CardCountdown,
    updateCountdown: (String, CardCountdown) -> Unit,
): CardTapListener = object : CardTapListener {
    override fun onPauseToggled(card: CardSpec, paused: Boolean) {
        Log.i(TAG, "P2U3 TAP pause card=${card.id} paused=$paused")
        updateCountdown(card.id, countdown.copy(paused = paused, pausedByDriver = paused))
    }

    override fun onImageViewerChanged(card: CardSpec, open: Boolean) {
        Log.i(TAG, "P2U3 TAP imageViewer card=${card.id} open=$open")
    }

    override fun onListRowTapped(card: ListCard, row: ListCardRow) {
        Log.i(TAG, "P2U3 TAP listRow card=${card.id} ordinal=${row.ordinal}")
    }

    override fun onInfoButtonTapped(card: InfoCard, button: InfoCardButton) {
        Log.i(TAG, "P2U3 TAP infoButton card=${card.id} label=${button.label}")
    }

    override fun onEntityButtonTapped(card: EntityCard, button: EntityCardButton) {
        Log.i(TAG, "P2U3 TAP entityButton card=${card.id} label=${button.label}")
    }

    override fun onConfirmationButtonTapped(card: ConfirmationCard, button: ConfirmationCardButton) {
        Log.i(TAG, "P2U3 TAP confirmationButton card=${card.id} label=${button.label} action=${button.action}")
    }

    override fun onCloseTapped(card: CardSpec) {
        Log.i(TAG, "P2U3 TAP close card=${card.id}")
    }
}

private fun buildFixtureCard(fixture: String, text: CardTextProvider, res: Resources): CardSpec = when (fixture) {
    FIXTURE_ENTITY_CONTACT -> entityContactCard(text, res)
    FIXTURE_ENTITY_WEATHER -> entityWeatherCard(text, res)
    FIXTURE_LIST_REFS -> listRefsCard(res)
    FIXTURE_LIST_OPTIONS -> listOptionsCard(res)
    FIXTURE_INFO_METRICS -> infoMetricsCard(res)
    FIXTURE_INFO_ROWS -> infoRowsCard(res)
    FIXTURE_INFO_SHORT -> infoShortCard(res)
    FIXTURE_CONFIRM_CALL -> confirmCallCard(res)
    FIXTURE_CONFIRM_NUMBERS -> confirmNumbersCard(text, res)
    in WRITE_FIXTURES -> writeCard(text, WRITE_FIXTURES.getValue(fixture))
    else -> entityPlaceCard(text, res)
}

/** A proposed phone write with invented content: the action, its target and the normalized arguments. */
private class WriteFixture(val action: SensitiveActionKind, val target: ActionTarget, val arguments: String)

private val WRITE_FIXTURES: Map<String, WriteFixture> = mapOf(
    "event_add" to eventFixture(
        """{"action":"create","title":"Lunch with Jan","start_ms":1798282800000,"end_ms":1798286400000,""" +
            """"location":"Stationsplein 1, Utrecht","calendar":"Personal"}""",
    ),
    "event_series" to eventFixture(
        """{"action":"update","title":"Team meeting","previous_title":"Team meeting","start_ms":1798282800000,""" +
            """"end_ms":1798286400000,"previous_start_ms":1798282800000,"previous_end_ms":1798286400000,""" +
            """"repeat":"monthly","previous_repeat":"weekly","scope":"all","may_change_past_days":true,""" +
            """"calendar":"Personal"}""",
    ),
    "event_delete" to eventFixture(
        """{"action":"delete","title":"Dentist appointment","start_ms":1798282800000,"end_ms":1798286400000,""" +
            """"repeat":"weekly","scope":"one","calendar":"Personal"}""",
    ),
    "reminder_save" to WriteFixture(
        SensitiveActionKind.REMINDER_WRITE,
        ActionTarget.ReminderWrite(CARD_ID),
        """{"text":"Take the laptop inside","trigger":"arriving home","where":"car only"}""",
    ),
    "message_send" to WriteFixture(
        SensitiveActionKind.MESSAGE_WRITE,
        ActionTarget.MessageWrite(CARD_ID),
        """{"recipient":"Anna de Vries","app":"WhatsApp","text":"I am stuck in traffic and will be there """ +
            """around ten past six. Could you put the oven on already?"}""",
    ),
)

private fun eventFixture(arguments: String) =
    WriteFixture(SensitiveActionKind.CALENDAR_WRITE, ActionTarget.CalendarWrite(CARD_ID), arguments)

/** Builds the card the way a real proposal does, so the picture shows the production lines. */
private fun writeCard(text: CardTextProvider, fixture: WriteFixture): ConfirmationCard = requireNotNull(
    ConfirmationCardFactory(text).card(
        CARD_ID,
        Proposal(
            id = CARD_ID,
            action = fixture.action,
            target = fixture.target,
            turnId = 1L,
            stagedAtMs = 0L,
            normalizedArguments = JSONObject(fixture.arguments).toString(),
        ),
        EntityStore(),
    ),
)

private fun entityPlaceCard(text: CardTextProvider, res: Resources): EntityCard {
    val place = EntityRef.of(EntityKind.PLACE, 1)
    return EntityCard(
        id = CARD_ID,
        subject = EntityCardSubject.PLACE,
        ref = place,
        title = res.getString(R.string.assistant_fixture_place_title),
        primaryLine = res.getString(R.string.assistant_fixture_place_primary),
        secondaryLines = listOf(
            res.getString(R.string.assistant_fixture_place_sec1),
            res.getString(R.string.assistant_fixture_place_sec2),
        ),
        buttons = listOf(
            EntityCardButton(text.navigateButton(), CardAction.Navigate(place), primary = true),
            EntityCardButton(text.callButton(null), CardAction.Call(place)),
            EntityCardButton(text.addStopButton(), CardAction.Navigate(place, addStop = true)),
        ),
    )
}

private fun entityContactCard(text: CardTextProvider, res: Resources): EntityCard {
    val contact = EntityRef.of(EntityKind.CONTACT, 1)
    val mobile = res.getString(R.string.assistant_fixture_number_mobile)
    val home = res.getString(R.string.assistant_fixture_number_home)
    val work = res.getString(R.string.assistant_fixture_number_work)
    return EntityCard(
        id = CARD_ID,
        subject = EntityCardSubject.CONTACT,
        ref = contact,
        title = res.getString(R.string.assistant_fixture_contact_title),
        primaryLine = res.getString(R.string.assistant_fixture_place_primary),
        secondaryLines = listOf(
            res.getString(R.string.assistant_fixture_contact_sec1),
            res.getString(R.string.assistant_fixture_contact_sec2),
        ),
        buttons = listOf(
            EntityCardButton(text.callButton(mobile), CardAction.Call(contact, CallNumber(1, mobile))),
            EntityCardButton(text.callButton(home), CardAction.Call(contact, CallNumber(2, home))),
            EntityCardButton(text.callButton(work), CardAction.Call(contact, CallNumber(3, work))),
            EntityCardButton(text.navigateButton(), CardAction.Navigate(contact)),
        ),
    )
}

private fun entityWeatherCard(text: CardTextProvider, res: Resources): EntityCard = EntityCard(
    id = CARD_ID,
    subject = EntityCardSubject.WEATHER,
    ref = EntityRef.of(EntityKind.WEATHER, 1),
    title = text.weatherTitle(res.getString(R.string.assistant_fixture_weather_location)),
    primaryLine = text.weatherPrimary(
        res.getString(R.string.assistant_fixture_weather_temp),
        res.getString(R.string.assistant_fixture_weather_condition),
    ),
    secondaryLines = listOf(
        text.feelsLike(res.getString(R.string.assistant_fixture_weather_feels)),
        text.wind(res.getString(R.string.assistant_fixture_weather_wind)),
    ),
)

private fun listRefsCard(res: Resources): ListCard {
    val names = intArrayOf(
        R.string.assistant_fixture_list_name1,
        R.string.assistant_fixture_list_name2,
        R.string.assistant_fixture_list_name3,
        R.string.assistant_fixture_list_name4,
    )
    val secondaries = intArrayOf(
        R.string.assistant_fixture_list_sec1,
        R.string.assistant_fixture_list_sec2,
        R.string.assistant_fixture_list_sec3,
        R.string.assistant_fixture_list_sec4,
    )
    return ListCard(
        id = CARD_ID,
        title = res.getString(R.string.assistant_fixture_list_refs_title),
        rows = names.indices.map { i ->
            ListCardRow.Ref(
                ordinal = i + 1,
                ref = EntityRef.of(EntityKind.PLACE, i + 1),
                name = res.getString(names[i]),
                secondary = res.getString(secondaries[i]),
            )
        },
    )
}

private fun listOptionsCard(res: Resources): ListCard {
    val options = intArrayOf(
        R.string.assistant_fixture_list_opt1,
        R.string.assistant_fixture_list_opt2,
        R.string.assistant_fixture_list_opt3,
        R.string.assistant_fixture_list_opt4,
    )
    return ListCard(
        id = CARD_ID,
        title = res.getString(R.string.assistant_fixture_list_opts_title),
        rows = options.mapIndexed { i, option -> ListCardRow.Option(ordinal = i + 1, text = res.getString(option)) },
    )
}

private fun infoMetricsCard(res: Resources): InfoCard {
    val showChargers = res.getString(R.string.assistant_fixture_button_show_chargers)
    val climate = res.getString(R.string.assistant_fixture_button_climate)
    val findCharger = res.getString(R.string.assistant_fixture_button_find_charger)
    return InfoCard(
        id = CARD_ID,
        title = res.getString(R.string.assistant_fixture_metrics_title),
        metrics = listOf(
            InfoMetric(
                label = res.getString(R.string.assistant_fixture_metric_label1),
                value = res.getString(R.string.assistant_fixture_metric_value1),
                unit = res.getString(R.string.assistant_fixture_metric_unit1),
                tone = MetricTone.GOOD,
            ),
            InfoMetric(
                label = res.getString(R.string.assistant_fixture_metric_label2),
                value = res.getString(R.string.assistant_fixture_metric_value2),
                unit = res.getString(R.string.assistant_fixture_metric_unit2),
                tone = MetricTone.WARN,
            ),
            InfoMetric(
                label = res.getString(R.string.assistant_fixture_metric_label3),
                value = res.getString(R.string.assistant_fixture_metric_value3),
                unit = res.getString(R.string.assistant_fixture_metric_unit3),
                tone = MetricTone.BAD,
            ),
        ),
        buttons = listOf(
            InfoCardButton(showChargers, showChargers),
            InfoCardButton(climate, climate),
            InfoCardButton(findCharger, findCharger),
        ),
    )
}

private fun infoRowsCard(res: Resources): InfoCard {
    val showChargers = res.getString(R.string.assistant_fixture_button_show_chargers)
    val climate = res.getString(R.string.assistant_fixture_button_climate)
    val findCharger = res.getString(R.string.assistant_fixture_button_find_charger)
    return InfoCard(
        id = CARD_ID,
        title = res.getString(R.string.assistant_fixture_rows_title),
        rows = listOf(
            InfoRow(
                label = res.getString(R.string.assistant_fixture_row_label1),
                value = res.getString(R.string.assistant_fixture_row_value1),
            ),
            InfoRow(
                label = res.getString(R.string.assistant_fixture_row_label2),
                value = res.getString(R.string.assistant_fixture_row_value2),
            ),
        ),
        buttons = listOf(
            InfoCardButton(showChargers, showChargers),
            InfoCardButton(climate, climate),
            InfoCardButton(findCharger, findCharger),
        ),
    )
}

private fun infoShortCard(res: Resources): InfoCard {
    val climate = res.getString(R.string.assistant_fixture_button_climate)
    return InfoCard(
        id = CARD_ID,
        title = res.getString(R.string.assistant_fixture_rows_title),
        buttons = listOf(InfoCardButton(climate, climate)),
    )
}

/** Many numbered rows with long values: taller than any screen, so the body scrolls. */
private fun infoLongCard(res: Resources): InfoCard {
    val base = infoRowsCard(res)
    val value = List(3) { res.getString(R.string.assistant_fixture_row_value1) }.joinToString(" ")
    return base.copy(
        rows = List(LONG_ROW_COUNT) { index ->
            InfoRow(label = "${index + 1}. ${res.getString(R.string.assistant_fixture_row_label1)}", value = value)
        },
    )
}

private fun confirmCallCard(res: Resources): ConfirmationCard {
    val contact = EntityRef.of(EntityKind.CONTACT, 1)
    return ConfirmationCard(
        id = CARD_ID,
        title = res.getString(R.string.assistant_fixture_confirm_call_title),
        targetLine = res.getString(R.string.assistant_fixture_confirm_call_target),
        buttons = listOf(
            ConfirmationCardButton(res.getString(R.string.assistant_fixture_confirm_label), ConfirmationAction.Confirm()),
            ConfirmationCardButton(res.getString(R.string.assistant_fixture_cancel), ConfirmationAction.Cancel),
        ),
        action = SensitiveActionKind.CALL,
        target = ActionTarget.Entity(contact),
    )
}

private fun confirmNumbersCard(text: CardTextProvider, res: Resources): ConfirmationCard {
    val contact = EntityRef.of(EntityKind.CONTACT, 1)
    val mobile = res.getString(R.string.assistant_fixture_number_mobile)
    val home = res.getString(R.string.assistant_fixture_number_home)
    val work = res.getString(R.string.assistant_fixture_number_work)
    return ConfirmationCard(
        id = CARD_ID,
        title = res.getString(R.string.assistant_fixture_confirm_numbers_title),
        targetLine = res.getString(R.string.assistant_fixture_confirm_numbers_target),
        buttons = listOf(
            ConfirmationCardButton(text.callButton(mobile), ConfirmationAction.Confirm(1)),
            ConfirmationCardButton(text.callButton(home), ConfirmationAction.Confirm(2)),
            ConfirmationCardButton(text.callButton(work), ConfirmationAction.Confirm(3)),
            ConfirmationCardButton(res.getString(R.string.assistant_fixture_cancel), ConfirmationAction.Cancel),
        ),
        action = SensitiveActionKind.CALL,
        target = ActionTarget.Entity(contact),
    )
}
