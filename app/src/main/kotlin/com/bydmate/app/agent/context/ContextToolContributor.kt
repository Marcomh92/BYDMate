package com.bydmate.app.agent.context

import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.AgentToolContributor
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.voice.VoiceGate
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONObject

/**
 * Read-only context tools: ADAS/cruise state and the navigation the app is running.
 *
 * Both read the same sources the prompt's live context does, so the model can ask for a detail
 * instead of guessing from the last tag. Neither touches the car: no write path, no gate to pass.
 */
@Singleton
class ContextToolContributor @Inject constructor(
    private val gate: VoiceGate,
    private val navigation: NavigationStateStore,
) : AgentToolContributor {

    override val key: String = "context"

    override fun schemas(): List<JSONObject> = listOf(adasStateSchema(), navigationContextSchema())

    override fun supports(name: String): Boolean = name == TOOL_ADAS || name == TOOL_NAVIGATION

    override suspend fun execute(call: AgentToolCall, args: JSONObject): String? = when (call.name) {
        TOOL_ADAS -> ContextSnapshotFormatter.adas(gate.vehicleSnapshot(), gate.snapshotAgeMs())
        TOOL_NAVIGATION -> {
            val now = System.currentTimeMillis()
            ContextSnapshotFormatter.navigation(
                navigation.current(),
                NavGuidanceHub.snapshot(now),
                now,
                NavGuidanceHub.activeFamily(),
            )
        }
        else -> null
    }

    companion object {
        const val TOOL_ADAS = "get_adas_state"
        const val TOOL_NAVIGATION = "get_navigation_context"
    }
}
