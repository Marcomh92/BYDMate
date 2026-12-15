package com.bydmate.app.ui.settings

import com.bydmate.app.agent.LlmConnectionResolver
import org.junit.Assert.assertEquals
import org.junit.Test

class SearchSourceTest {

    // SettingsUiState carries defaults for every field, so each test names only the inputs
    // its condition reads. (A private state(...) helper with one parameter per key tripped
    // detekt LongParameterList; inline construction keeps the same coverage.)

    @Test fun `brave key wins even when exa and native search are available`() {
        assertEquals(
            SearchSource.BRAVE,
            searchSourceOf(
                SettingsUiState(
                    braveApiKey = "brave-key",
                    exaApiKey = "exa-key",
                    openRouterApiKey = "or-key",
                    openRouterModel = "model",
                ),
            ),
        )
    }

    @Test fun `exa key wins over available native search when brave is absent`() {
        assertEquals(
            SearchSource.EXA,
            searchSourceOf(
                SettingsUiState(
                    exaApiKey = "exa-key",
                    openRouterApiKey = "or-key",
                    openRouterModel = "model",
                ),
            ),
        )
    }

    @Test fun `configured openrouter primary without keys is native search`() {
        assertEquals(
            SearchSource.NATIVE,
            searchSourceOf(
                SettingsUiState(openRouterApiKey = "or-key", openRouterModel = "model"),
            ),
        )
    }

    @Test fun `blank primary falls back to openrouter for native search`() {
        assertEquals(
            SearchSource.NATIVE,
            searchSourceOf(
                SettingsUiState(
                    primaryConn = "",
                    openRouterApiKey = "or-key",
                    openRouterModel = "model",
                ),
            ),
        )
    }

    @Test fun `non-openrouter primary without its key is no search`() {
        assertEquals(
            SearchSource.NONE,
            searchSourceOf(SettingsUiState(primaryConn = LlmConnectionResolver.ID_GOOGLE)),
        )
    }

    @Test fun `configured non-openrouter agent is still no native search`() {
        // Native search is OpenRouter-only: a fully configured Google primary reports NONE.
        assertEquals(
            SearchSource.NONE,
            searchSourceOf(
                SettingsUiState(
                    primaryConn = LlmConnectionResolver.ID_GOOGLE,
                    googleApiKey = "google-key",
                ),
            ),
        )
    }

    @Test fun `openrouter primary with only one of its keys is no search`() {
        // agentConnConfigured needs both the key and the model; half-configured is NONE.
        assertEquals(
            SearchSource.NONE,
            searchSourceOf(SettingsUiState(openRouterApiKey = "or-key")),
        )
    }

    @Test fun `exa key bypasses the native precondition`() {
        assertEquals(
            SearchSource.EXA,
            searchSourceOf(
                SettingsUiState(
                    exaApiKey = "exa-key",
                    primaryConn = LlmConnectionResolver.ID_GOOGLE,
                ),
            ),
        )
    }

    @Test fun `brave key bypasses an unconfigured agent connection`() {
        assertEquals(
            SearchSource.BRAVE,
            searchSourceOf(SettingsUiState(braveApiKey = "brave-key")),
        )
    }

    @Test fun `whitespace-only brave key does not shadow exa`() {
        assertEquals(
            SearchSource.EXA,
            searchSourceOf(SettingsUiState(braveApiKey = "   ", exaApiKey = "exa-key")),
        )
    }

    @Test fun `default state is no search`() {
        assertEquals(SearchSource.NONE, searchSourceOf(SettingsUiState()))
    }
}
