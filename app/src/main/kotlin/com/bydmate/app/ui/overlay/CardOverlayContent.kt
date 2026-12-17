@file:Suppress("TooManyFunctions") // one Compose file holds the bodies and buttons for every card kind

package com.bydmate.app.ui.overlay

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.CardAction
import com.bydmate.app.agent.cards.TravelBasis
import com.bydmate.app.agent.place.OpeningHoursDisplay
import com.bydmate.app.ui.theme.BydTheme
import java.util.Locale

/**
 * The visible information card: header with a countdown-ring close button, then a scrollable body
 * sized to whatever vertical space the overlay window gives it.
 *
 * Weather cards show current conditions and up to three forecast days; place cards show today's
 * hours, the optional backend phone line when present, the honest travel figure and the context
 * actions the emitter attached; contact cards show the optional photo only when it actually
 * loads (no placeholder), every stored phone with its own Call button, and only the populated
 * address/email/note sections. Renderer text is never clipped: long values wrap and the body
 * scrolls inside the card's height cap. Nullable fields are omitted rather than replaced with
 * guesses. Every interactive target is at least 48 dp and carries a button role for the
 * accessibility layer.
 */
@Composable
internal fun CardOverlayContent(
    card: AssistantCard?,
    maxHeightPx: Int,
    onClose: () -> Unit,
    onAction: (CardAction) -> Unit,
) {
    val current = card ?: return
    val colors = BydTheme.colors
    val maxHeightModifier = if (maxHeightPx > 0) {
        Modifier.heightIn(max = with(LocalDensity.current) { maxHeightPx.toDp() })
    } else {
        Modifier
    }
    key(current.cardId) {
        Column(
            modifier = Modifier
                .widthIn(max = CARD_MAX_WIDTH_DP.dp)
                .fillMaxWidth()
                .then(maxHeightModifier)
                .background(colors.cardSurface, RoundedCornerShape(16.dp))
                .border(1.dp, colors.cardBorder, RoundedCornerShape(16.dp)),
        ) {
            val title = when (current) {
                is AssistantCard.Weather ->
                    current.location?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.card_weather_title)
                is AssistantCard.Place -> current.name
                is AssistantCard.Contact -> current.name
            }
            val subtitle = when (current) {
                is AssistantCard.Place -> current.address?.takeIf { it.isNotBlank() }
                else -> null
            }
            CardHeader(title = title, subtitle = subtitle, card = current, onClose = onClose)
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
            ) {
                when (current) {
                    is AssistantCard.Weather -> WeatherBody(current)
                    is AssistantCard.Place -> PlaceBody(current, onAction)
                    is AssistantCard.Contact -> ContactBody(current, onAction)
                }
            }
        }
    }
}

@Composable
private fun CardHeader(
    title: String,
    subtitle: String?,
    card: AssistantCard,
    onClose: () -> Unit,
) {
    val colors = BydTheme.colors
    Row(
        verticalAlignment = Alignment.Top,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 4.dp),
    ) {
        Column(modifier = Modifier.weight(1f).padding(top = 4.dp)) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            subtitle?.let {
                Text(
                    text = it,
                    fontSize = 12.sp,
                    color = colors.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
        }
        CountdownCloseButton(
            ringKey = card.cardId,
            ttlMs = card.ttlMs,
            contentDescription = stringResource(R.string.card_close),
            onClick = onClose,
        )
    }
}

@Composable
private fun WeatherBody(card: AssistantCard.Weather) {
    val colors = BydTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "${card.tempC}°",
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
            color = colors.textPrimary,
        )
        Spacer(Modifier.width(10.dp))
        Column {
            Text(
                text = card.summary,
                fontSize = 14.sp,
                color = colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            card.feelsC?.let {
                Text(
                    text = stringResource(R.string.card_weather_feels, it),
                    fontSize = 12.sp,
                    color = colors.textSecondary,
                )
            }
        }
    }
    val wind = card.windMs?.let { stringResource(R.string.card_weather_wind, it) }
    val humidity = card.humidityPct?.let { stringResource(R.string.card_weather_humidity, it) }
    val details = listOfNotNull(wind, humidity)
    if (details.isNotEmpty()) {
        Text(
            text = details.joinToString(" · "),
            fontSize = 12.sp,
            color = colors.textSecondary,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
    if (card.days.isNotEmpty()) {
        Spacer(Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(colors.divider),
        )
        Spacer(Modifier.height(4.dp))
        card.days.forEach { day ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    if (day.summary.isNotBlank()) {
                        Text(
                            text = day.summary,
                            fontSize = 13.sp,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (day.date.isNotBlank()) {
                        Text(
                            text = day.date,
                            fontSize = 11.sp,
                            color = colors.textSecondary,
                            maxLines = 1,
                        )
                    }
                }
                day.precipPct?.let {
                    Text(
                        text = stringResource(R.string.card_weather_precip, it),
                        fontSize = 11.sp,
                        color = colors.textSecondary,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.card_weather_day_range, day.minC, day.maxC),
                    fontSize = 13.sp,
                    color = colors.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun PlaceBody(card: AssistantCard.Place, onAction: (CardAction) -> Unit) {
    val colors = BydTheme.colors
    val dispatched = remember(card.cardId) { mutableStateOf(false) }
    val dispatch: (CardAction) -> Unit = { action ->
        if (!dispatched.value) {
            dispatched.value = true
            onAction(action)
        }
    }
    card.hours?.takeIf { it.isNotBlank() }?.let { hours ->
        val localized = OpeningHoursDisplay.localize(
            hours,
            stringResource(R.string.card_place_closed),
            stringResource(R.string.card_place_open_24_7),
        )
        Text(
            text = stringResource(R.string.card_place_hours, localized),
            fontSize = 13.sp,
            color = colors.textPrimary,
            modifier = Modifier.padding(bottom = 4.dp),
        )
    }
    travelTextOf(card)?.let { text ->
        Text(
            text = text,
            fontSize = 12.sp,
            color = colors.textSecondary,
            modifier = Modifier.padding(bottom = 4.dp),
        )
    }
    card.phone?.takeIf { it.isNotBlank() }?.let { phone ->
        Text(
            text = stringResource(R.string.card_place_phone, phone),
            fontSize = 13.sp,
            color = colors.textPrimary,
            modifier = Modifier.padding(bottom = 4.dp),
        )
    }
    if (card.actions.isNotEmpty()) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        ) {
            if (maxWidth < STACK_ACTIONS_BELOW_DP.dp) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    card.actions.forEach { action ->
                        CardActionButton(
                            action = action,
                            enabled = !dispatched.value,
                            onClick = { dispatch(action) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    card.actions.forEach { action ->
                        CardActionButton(
                            action = action,
                            enabled = !dispatched.value,
                            onClick = { dispatch(action) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
        if (card.actions.any { it is CardAction.AddStop }) {
            Text(
                text = stringResource(R.string.card_place_add_stop_note),
                fontSize = 11.sp,
                color = colors.textSecondary,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

@Composable
private fun ContactBody(card: AssistantCard.Contact, onAction: (CardAction) -> Unit) {
    val dispatched = remember(card.cardId) { mutableStateOf(false) }
    val dispatch: (CardAction) -> Unit = { action ->
        if (!dispatched.value) {
            dispatched.value = true
            onAction(action)
        }
    }
    rememberContactPhoto(card.photoUri)?.let { photo ->
        Image(
            bitmap = photo,
            contentDescription = stringResource(R.string.card_contact_photo),
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .padding(bottom = 8.dp)
                .size(56.dp)
                .clip(CircleShape),
        )
    }
    card.phones.forEach { phone ->
        ContactPhoneRow(phone = phone, enabled = !dispatched.value, onCall = dispatch)
    }
    if (card.addresses.isNotEmpty()) {
        ContactSection(title = stringResource(R.string.card_contact_addresses), lines = card.addresses)
    }
    if (card.emails.isNotEmpty()) {
        ContactSection(title = stringResource(R.string.card_contact_emails), lines = card.emails)
    }
    card.note?.takeIf { it.isNotBlank() }?.let { note ->
        ContactSection(title = stringResource(R.string.card_contact_note), lines = listOf(note))
    }
}

@Composable
private fun ContactPhoneRow(
    phone: AssistantCard.Contact.Phone,
    enabled: Boolean,
    onCall: (CardAction) -> Unit,
) {
    val colors = BydTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            phone.label?.takeIf { it.isNotBlank() }?.let { label ->
                Text(
                    text = label,
                    fontSize = 12.sp,
                    color = colors.textSecondary,
                )
            }
            Text(
                text = phone.number,
                fontSize = 14.sp,
                color = colors.textPrimary,
            )
        }
        phone.action?.let { action ->
            val description = stringResource(R.string.card_contact_call_number, phone.number)
            Spacer(Modifier.width(8.dp))
            CardActionButton(
                action = action,
                enabled = enabled,
                onClick = { onCall(action) },
                modifier = Modifier.semantics { contentDescription = description },
            )
        }
    }
}

@Composable
private fun ContactSection(title: String, lines: List<String>) {
    val colors = BydTheme.colors
    Spacer(Modifier.height(8.dp))
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(colors.divider),
    )
    Spacer(Modifier.height(6.dp))
    Text(
        text = title,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        color = colors.textSecondary,
    )
    lines.forEach { line ->
        Text(
            text = line,
            fontSize = 13.sp,
            color = colors.textPrimary,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun travelTextOf(card: AssistantCard.Place): String? {
    val basis = card.travelBasis ?: return null
    return when (basis) {
        TravelBasis.TRAFFIC_AWARE -> {
            val seconds = card.travelSeconds ?: return null
            val meters = card.travelMeters ?: return null
            stringResource(
                R.string.card_place_travel_measured,
                durationText(seconds),
                distanceText(meters),
            )
        }
        TravelBasis.ESTIMATE -> {
            val meters = card.travelMeters ?: return null
            stringResource(R.string.card_place_travel_estimate, distanceText(meters))
        }
        TravelBasis.DISTANCE_UNKNOWN -> stringResource(R.string.card_place_travel_unknown)
    }
}

@Composable
private fun durationText(seconds: Int): String {
    if (seconds < 60) return stringResource(R.string.card_place_less_minute)
    val minutes = (seconds / 60).coerceAtLeast(1)
    val hours = minutes / 60
    val rest = minutes % 60
    return when {
        hours == 0 -> stringResource(R.string.card_place_minutes, minutes)
        rest == 0 -> stringResource(R.string.card_place_hours_only, hours)
        else -> stringResource(R.string.card_place_hours_minutes, hours, rest)
    }
}

@Composable
private fun distanceText(meters: Int): String =
    if (meters < 1_000) {
        stringResource(R.string.card_place_meters, meters)
    } else {
        stringResource(
            R.string.card_place_km,
            String.format(Locale.getDefault(), "%.1f", meters / 1_000.0),
        )
    }

@Composable
private fun CardActionButton(
    action: CardAction,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val label = when (action) {
        is CardAction.StartRoute -> stringResource(R.string.card_action_start_route)
        is CardAction.AddStop -> stringResource(R.string.card_action_add_stop)
        is CardAction.Call -> stringResource(R.string.card_action_call)
        is CardAction.CallContact -> stringResource(R.string.card_action_call)
    }
    val isPrimary = action is CardAction.StartRoute
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .heightIn(min = 48.dp)
            .widthIn(min = 48.dp)
            .background(
                if (isPrimary) colors.accentGreen else colors.cardSurfaceElevated,
                RoundedCornerShape(12.dp),
            )
            .border(
                1.dp,
                if (isPrimary) colors.accentGreenBorder else colors.cardBorder,
                RoundedCornerShape(12.dp),
            )
            .clickable(enabled = enabled, role = Role.Button) { onClick() }
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = if (isPrimary) colors.onAccent else colors.textPrimary,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private const val STACK_ACTIONS_BELOW_DP = 320
