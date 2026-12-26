@file:Suppress("MatchingDeclarationName") // FakePhoneInjectorViewModel paired with the FakePhoneInjectorSection composable

package com.bydmate.app.ui.debug

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.bydmate.app.BuildConfig
import com.bydmate.app.R
import com.bydmate.app.phonelink.FakePhoneSource
import com.bydmate.app.phonelink.LinkBackendRouter
import com.bydmate.app.phonelink.LinkDebugOptions
import com.bydmate.app.phonelink.LinkTrace
import com.bydmate.app.phonelink.LinkTraceEntry
import com.bydmate.app.phonelink.PhoneCallState
import com.bydmate.app.phonelink.PhoneMediaKind
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.voice.online.WavCodec
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Debug-only state behind the fake-phone injector in the debug chat (plan section 4.3.5).
 *
 * The injector sits at the link source level: injected messages, call states, missed calls and
 * calendar events are published on the same push flows a paired phone uses, and the fake backend
 * answers the link operations while fake mode is on. Nothing here is reachable in release builds:
 * [fakeAvailable] is false there and [LinkBackendRouter] ignores fake mode.
 */
@HiltViewModel
class FakePhoneInjectorViewModel @Inject constructor(
    private val router: LinkBackendRouter,
    private val fake: FakePhoneSource?,
    private val trace: LinkTrace,
    private val debugOptions: LinkDebugOptions,
) : ViewModel() {

    /** Whether operations go to the fake phone; always false in release builds. */
    val fakeActive: StateFlow<Boolean> = router.fakeActive

    /** Whether the debug TCP transport is on; always false in release builds. */
    val useTcp: StateFlow<Boolean> = debugOptions.useTcp

    /** Whether the fake phone can be used in this build. */
    val fakeAvailable: Boolean = router.fakeAvailable

    private val _traceEntries = MutableStateFlow<List<LinkTraceEntry>>(emptyList())

    /** The latest content-free [LinkTrace] entries, newest first. */
    val traceEntries: StateFlow<List<LinkTraceEntry>> = _traceEntries.asStateFlow()

    /** Switches operations between the real phone and the fake phone. */
    fun setFakeActive(enabled: Boolean) {
        router.setFakeActive(enabled)
    }

    /** Switches the debug-only TCP transport on or off (takes effect on the next connect). */
    fun setUseTcp(enabled: Boolean) {
        debugOptions.setUseTcp(enabled)
    }

    /** Injects a message from the fake contact as a `messages.posted` push. */
    fun injectMessage(text: String) {
        val fakePhone = fake ?: return
        if (text.isBlank()) return
        fakePhone.injectMessage(title = FAKE_CONTACT_NAME, text = text, senderName = FAKE_CONTACT_NAME, senderNumber = FAKE_NUMBER)
    }

    /** Injects a message of the fake contact with a generated picture, recording or long text. */
    fun injectSample(sample: FakeSample) {
        val (bytes, kind, mime) = when (sample) {
            FakeSample.IMAGE -> Triple(testPicture(), PhoneMediaKind.IMAGE, "image/png")
            FakeSample.VOICE_MESSAGE -> Triple(testRecording(), PhoneMediaKind.AUDIO, "audio/wav")
            FakeSample.LONG_TEXT -> return injectMessage(longTestText())
        }
        fake?.injectMediaMessage(
            title = FAKE_CONTACT_NAME,
            bytes = bytes,
            kind = kind,
            mime = mime,
            senderName = FAKE_CONTACT_NAME,
            senderNumber = FAKE_NUMBER,
        )
    }

    /** Injects a ringing call state. */
    fun injectRinging() {
        fake?.injectCallState(PhoneCallState.RINGING, number = FAKE_NUMBER, name = FAKE_CONTACT_NAME)
    }

    /** Injects an idle call state. */
    fun injectIdle() {
        fake?.injectCallState(PhoneCallState.IDLE)
    }

    /** Injects a missed call push. */
    fun injectMissed() {
        fake?.injectMissedCall(number = FAKE_NUMBER, name = FAKE_CONTACT_NAME)
    }

    /** Injects a calendar event starting in one hour and publishes `calendar.changed`. */
    fun injectCalendarEvent() {
        val begin = System.currentTimeMillis() + EVENT_OFFSET_MS
        fake?.injectCalendarEvent(title = FAKE_EVENT_TITLE, beginMs = begin, endMs = begin + EVENT_LENGTH_MS)
    }

    /** Drops all injected fake-phone data. */
    fun clearInjected() {
        fake?.clearInjected()
    }

    /** Reads the latest [LinkTrace] entries. */
    fun refreshTrace() {
        viewModelScope.launch {
            _traceEntries.value = trace.snapshot().takeLast(TRACE_SHOWN).reversed()
        }
    }

    companion object {
        private const val FAKE_CONTACT_NAME = "Test Contact"
        private const val FAKE_NUMBER = "+1002003000"
        private const val FAKE_EVENT_TITLE = "Test event"
        private const val EVENT_OFFSET_MS = 60 * 60_000L
        private const val EVENT_LENGTH_MS = 30 * 60_000L
        private const val TRACE_SHOWN = 20
    }
}

/** The media and long-text messages the injector can generate. */
enum class FakeSample { IMAGE, VOICE_MESSAGE, LONG_TEXT }

private const val PICTURE_WIDTH = 800
private const val PICTURE_HEIGHT = 600
private const val BEEP_COUNT = 4
private const val BEEP_HZ = 440
private const val BEEP_SAMPLE_RATE = 16_000
private const val BEEP_AMPLITUDE = 0.4f

// About 1800 characters, past the longest part read in one go.
private const val LONG_TEXT_SENTENCES = 40

private fun testPicture(): ByteArray {
    val bitmap = Bitmap.createBitmap(PICTURE_WIDTH, PICTURE_HEIGHT, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(Color.BLUE)
    val paint = Paint().apply { color = Color.YELLOW }
    canvas.drawCircle(PICTURE_WIDTH / 2f, PICTURE_HEIGHT / 2f, PICTURE_HEIGHT / 3f, paint)
    val output = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
    bitmap.recycle()
    return output.toByteArray()
}

/** One 440 Hz beep in each of [BEEP_COUNT] seconds, as WAV. */
private fun testRecording(): ByteArray {
    val samples = FloatArray(BEEP_COUNT * BEEP_SAMPLE_RATE) { index ->
        val isBeep = index % BEEP_SAMPLE_RATE < BEEP_SAMPLE_RATE / 2
        if (isBeep) BEEP_AMPLITUDE * sin(2 * PI * BEEP_HZ * index / BEEP_SAMPLE_RATE).toFloat() else 0f
    }
    return WavCodec.encodeWav(samples, BEEP_SAMPLE_RATE)
}

private fun longTestText(): String =
    List(LONG_TEXT_SENTENCES) { "This is sentence ${it + 1} of a long test message." }.joinToString(" ")

/**
 * Debug-only fake-phone injector shown inside the debug chat (plan section 4.3.5).
 *
 * Renders nothing in release builds or when the fake phone isn't available.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FakePhoneInjectorSection(viewModel: FakePhoneInjectorViewModel = hiltViewModel()) {
    if (!BuildConfig.DEBUG || !viewModel.fakeAvailable) return
    val colors = BydTheme.colors
    val fakeActive by viewModel.fakeActive.collectAsStateWithLifecycle()
    val useTcp by viewModel.useTcp.collectAsStateWithLifecycle()
    val traceEntries by viewModel.traceEntries.collectAsStateWithLifecycle()
    var expanded by remember { mutableStateOf(false) }
    var messageText by remember { mutableStateOf("") }

    LaunchedEffect(expanded) {
        if (expanded) viewModel.refreshTrace()
    }

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(text = stringResource(R.string.agent_chat_fake_phone), color = colors.textMuted, fontSize = 12.sp)
        Spacer(modifier = Modifier.weight(1f))
        TextButton(onClick = { expanded = !expanded }) {
            Text(stringResource(if (expanded) R.string.agent_chat_fake_hide else R.string.agent_chat_fake_show))
        }
    }
    if (!expanded) return

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FakeToggleRow(
            label = stringResource(R.string.settings_phonelink_debug_fake),
            checked = fakeActive,
            onCheckedChange = viewModel::setFakeActive,
        )
        FakeToggleRow(
            label = stringResource(R.string.settings_phonelink_debug_tcp),
            checked = useTcp,
            onCheckedChange = viewModel::setUseTcp,
        )
        OutlinedTextField(
            value = messageText,
            onValueChange = { messageText = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.agent_chat_fake_message_text)) },
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = colors.textPrimary,
                unfocusedTextColor = colors.textPrimary,
                focusedBorderColor = colors.accentGreen,
                unfocusedBorderColor = colors.cardBorder,
                cursorColor = colors.accentGreen,
            ),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FakeActionButton(stringResource(R.string.agent_chat_fake_message_send)) {
                viewModel.injectMessage(messageText)
                messageText = ""
                viewModel.refreshTrace()
            }
            FakeActionButton(stringResource(R.string.agent_chat_fake_image)) {
                viewModel.injectSample(FakeSample.IMAGE)
                viewModel.refreshTrace()
            }
            FakeActionButton(stringResource(R.string.agent_chat_fake_voice)) {
                viewModel.injectSample(FakeSample.VOICE_MESSAGE)
                viewModel.refreshTrace()
            }
            FakeActionButton(stringResource(R.string.agent_chat_fake_long_text)) {
                viewModel.injectSample(FakeSample.LONG_TEXT)
                viewModel.refreshTrace()
            }
            FakeActionButton(stringResource(R.string.agent_chat_fake_ring)) {
                viewModel.injectRinging()
                viewModel.refreshTrace()
            }
            FakeActionButton(stringResource(R.string.agent_chat_fake_idle)) {
                viewModel.injectIdle()
            }
            FakeActionButton(stringResource(R.string.agent_chat_fake_missed)) {
                viewModel.injectMissed()
                viewModel.refreshTrace()
            }
            FakeActionButton(stringResource(R.string.agent_chat_fake_event)) {
                viewModel.injectCalendarEvent()
                viewModel.refreshTrace()
            }
            FakeActionButton(stringResource(R.string.agent_chat_fake_clear)) {
                viewModel.clearInjected()
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.agent_chat_fake_trace),
                color = colors.textMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(modifier = Modifier.weight(1f))
            TextButton(onClick = viewModel::refreshTrace) {
                Text(stringResource(R.string.agent_chat_fake_trace_refresh))
            }
        }
        if (traceEntries.isEmpty()) {
            Text(text = stringResource(R.string.agent_chat_fake_trace_empty), color = colors.textMuted, fontSize = 12.sp)
        } else {
            traceEntries.forEach { entry ->
                Text(
                    text = traceEntryLabel(entry),
                    color = colors.textSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(vertical = 1.dp),
                )
            }
        }
    }
}

/** One content-free trace line: op, direction, size, latency and error code. */
@Composable
private fun traceEntryLabel(entry: LinkTraceEntry): String {
    val size = stringResource(R.string.agent_chat_fake_trace_entry, entry.op, entry.direction.wire, entry.bytes, entry.errorCode.orEmpty())
    val latency = entry.latencyMs?.let { " ${it}ms" }.orEmpty()
    return "$size$latency"
}

@Composable
private fun FakeToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val colors = BydTheme.colors
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(text = label, color = colors.textPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedTrackColor = colors.accentGreen),
        )
    }
}

@Composable
private fun FakeActionButton(label: String, onClick: () -> Unit) {
    val colors = BydTheme.colors
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 40.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = colors.textPrimary,
            containerColor = colors.cardSurface,
        ),
    ) {
        Text(text = label, color = colors.textPrimary, fontSize = 12.sp)
    }
}
