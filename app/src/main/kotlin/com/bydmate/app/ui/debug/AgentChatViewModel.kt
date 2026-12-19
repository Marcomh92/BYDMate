package com.bydmate.app.ui.debug

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.assistant.AssistantEngine
import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.TurnInput
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.safety.ActionOrigin
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Debug text chat with the voice assistant — runs a typed turn through the same
 *  [AssistantEngine] the PTT path uses, so on-car verification can bypass ASR. */
@HiltViewModel
class AgentChatViewModel @Inject constructor(
    private val engine: AssistantEngine,
) : ViewModel() {

    /** A chat line; [notice], when set, tells the screen to render a localized notice, with [text]
     *  carrying the failure key for [Notice.ERROR] and being unused otherwise. */
    data class ChatLine(val fromUser: Boolean, val text: String, val notice: Notice? = null)

    /** Why a line carries no reply text of its own: the screen maps each kind to a string resource. */
    enum class Notice {
        /** The engine cancelled the in-progress turn. */
        CANCELLED,
        /** The turn completed with no reply text. */
        NO_REPLY,
        /** The smart assistant is switched off in settings. */
        DISABLED,
        /** The turn failed; [ChatLine.text] carries the failure key for the error notice. */
        ERROR,
    }

    data class ChatUiState(
        val lines: List<ChatLine> = emptyList(),
        val busy: Boolean = false,
    )

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    fun send(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || _uiState.value.busy) return
        _uiState.update { it.copy(lines = it.lines + ChatLine(true, trimmed), busy = true) }
        viewModelScope.launch {
            val reply = replyLine(engine.startTurn(TurnInput.typed(trimmed)))
            _uiState.update { it.copy(lines = it.lines + reply, busy = false) }
        }
    }

    /** The debug line of [output]: its reply, or a notice the screen renders from resources. */
    private fun replyLine(output: TurnOutput): ChatLine = when (output.outcome) {
        TurnOutcome.COMPLETED -> output.finalReply?.takeIf { it.isNotBlank() }
            ?.let { ChatLine(fromUser = false, text = it) }
            ?: ChatLine(fromUser = false, text = "", notice = Notice.NO_REPLY)
        TurnOutcome.CANCELLED -> ChatLine(fromUser = false, text = "", notice = Notice.CANCELLED)
        TurnOutcome.FAILED -> {
            val failure = output.failure ?: AssistantFailure.INTERNAL_ERROR
            if (failure == AssistantFailure.DISABLED) {
                ChatLine(fromUser = false, text = "", notice = Notice.DISABLED)
            } else {
                ChatLine(fromUser = false, text = failure.key, notice = Notice.ERROR)
            }
        }
    }
}
