package com.bydmate.app.agent.choice

import com.bydmate.app.agent.AgentToolCall
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ChoiceToolContributorTest {

    private var nowMs = 0L
    private lateinit var presenter: FakeChoicePresenter
    private lateinit var sessions: ChoiceSessionManager
    private lateinit var contributor: ChoiceToolContributor

    @Before
    fun setup() {
        nowMs = 0L
        presenter = FakeChoicePresenter()
        val clock = ChoiceClock { nowMs }
        sessions = ChoiceSessionManager(presenter, clock, ChoiceSelectionBridge(clock))
        contributor = ChoiceToolContributor(sessions)
    }

    @Test
    fun `schema advertises exactly the tool this pack executes`() {
        val function = contributor.schemas().single().getJSONObject("function")

        assertEquals("present_options", function.getString("name"))
        // U5: the 60-second choice TTL is part of the model-facing description.
        assertEquals(
            "Show the choice options as a list on the screen. Call it and immediately ask which option. " +
                "Returns the number of options, not text. The list stays valid for about 60 seconds.",
            function.getString("description"),
        )
        assertTrue(contributor.supports(function.getString("name")))
        val optionsSchema = function.getJSONObject("parameters")
            .getJSONObject("properties").getJSONObject("options")
        assertEquals(5, optionsSchema.getInt("maxItems"))
        val required = function.getJSONObject("parameters").getJSONArray("required")
        assertEquals(listOf("options"), (0 until required.length()).map(required::getString))
    }

    @Test
    fun `attached presenter returns awaiting selection with the choice id`() = runTest {
        presenter.showResult = true

        val result = JSONObject(contributor.execute(call(), args("North", "South"))!!)

        assertEquals("awaiting_selection", result.getString("status"))
        assertEquals("c1", result.getString("choice_id"))
        assertEquals(2, result.getInt("count"))
        assertEquals(sessions.current(), presenter.shown.single())
    }

    @Test
    fun `detached presenter returns spoken only with the options`() = runTest {
        presenter.showResult = false

        val result = JSONObject(contributor.execute(call(), args("North", "South"))!!)

        assertEquals("spoken_only", result.getString("status"))
        assertEquals("c1", result.getString("choice_id"))
        assertEquals(2, result.getInt("count"))
        val spoken = result.getJSONArray("options")
        assertEquals("North", spoken.getString(0))
        assertEquals("South", spoken.getString(1))
    }

    @Test
    fun `one more than the advertised maximum is rejected and nothing is presented`() = runTest {
        val labels = (1..maxOptions() + 1).map { "O$it" }

        val result = JSONObject(contributor.execute(call(), args(*labels.toTypedArray()))!!)

        assertEquals("максимум 5 вариантов", result.getString("error"))
        assertNull(sessions.current())
    }

    @Test
    fun `exactly the advertised maximum is accepted`() = runTest {
        presenter.showResult = true
        val labels = (1..maxOptions()).map { "O$it" }

        val result = JSONObject(contributor.execute(call(), args(*labels.toTypedArray()))!!)

        assertEquals("awaiting_selection", result.getString("status"))
        assertEquals(maxOptions(), result.getInt("count"))
    }

    @Test
    fun `duplicate option ids are rejected`() = runTest {
        val options = JSONArray()
        options.put(JSONObject().put("id", "same").put("label", "First"))
        options.put(JSONObject().put("id", "same").put("label", "Second"))

        val result = JSONObject(contributor.execute(call(), JSONObject().put("options", options))!!)

        assertEquals("id вариантов должны различаться", result.getString("error"))
        assertNull(sessions.current())
    }

    @Test
    fun `missing options are rejected`() = runTest {
        val result = JSONObject(contributor.execute(call(), JSONObject())!!)

        assertEquals("нужен непустой список options с label", result.getString("error"))
        assertNull(sessions.current())
    }

    @Test
    fun `empty options are rejected`() = runTest {
        val result = JSONObject(
            contributor.execute(call(), JSONObject().put("options", JSONArray()))!!,
        )

        assertEquals("нужен непустой список options с label", result.getString("error"))
        assertNull(sessions.current())
    }

    @Test
    fun `blank labels are skipped so a labelless list is rejected`() = runTest {
        val options = JSONArray().put(JSONObject().put("id", "o1").put("label", "   "))

        val result = JSONObject(contributor.execute(call(), JSONObject().put("options", options))!!)

        assertEquals("нужен непустой список options с label", result.getString("error"))
        assertNull(sessions.current())
    }

    @Test
    fun `blank option id is synthesised from its position`() = runTest {
        val options = arrayOf(
            JSONObject().put("label", "A"),
            JSONObject().put("id", "o9").put("label", "B"),
        )

        contributor.execute(call(), rawArgs(*options))

        assertEquals("o1", sessions.current()?.options?.get(0)?.id)
        assertEquals("o9", sessions.current()?.options?.get(1)?.id)
    }

    @Test
    fun `synthesised id colliding with an explicit id is rejected`() = runTest {
        val options = arrayOf(
            JSONObject().put("label", "A"),
            JSONObject().put("id", "o1").put("label", "B"),
        )

        val result = JSONObject(contributor.execute(call(), rawArgs(*options))!!)

        assertEquals("id вариантов должны различаться", result.getString("error"))
        assertNull(sessions.current())
    }

    @Test
    fun `long title is preserved in full`() = runTest {
        val title = "T".repeat(60)
        contributor.execute(call(), rawArgs(JSONObject().put("label", "A"), title = title))

        assertEquals(title, sessions.current()?.title)
    }

    @Test
    fun `blank title becomes null`() = runTest {
        contributor.execute(call(), rawArgs(JSONObject().put("label", "A"), title = "   "))

        assertNull(sessions.current()?.title)
    }

    @Test
    fun `long detail is preserved in full`() = runTest {
        val detail = "D".repeat(60)
        val options = arrayOf(JSONObject().put("label", "A").put("detail", detail))

        contributor.execute(call(), rawArgs(*options))

        assertEquals(detail, sessions.current()?.options?.single()?.detail)
    }

    @Test
    fun `blank detail becomes null`() = runTest {
        val options = arrayOf(JSONObject().put("label", "A").put("detail", "  "))

        contributor.execute(call(), rawArgs(*options))

        assertNull(sessions.current()?.options?.single()?.detail)
    }

    @Test
    fun `long kind id and label are preserved in full`() = runTest {
        val kind = "K".repeat(30)
        val id = "I".repeat(30)
        val label = "L".repeat(100)
        val options = arrayOf(JSONObject().put("id", id).put("label", label))

        contributor.execute(call(), rawArgs(*options, kind = kind))

        assertEquals(kind, sessions.current()?.kind)
        val option = sessions.current()?.options?.single()
        assertEquals(id, option?.id)
        assertEquals(label, option?.label)
    }

    @Test
    fun `offeredInAutomation is false`() {
        assertFalse(contributor.offeredInAutomation)
    }

    @Test
    fun `supports only present_options`() {
        assertTrue(contributor.supports("present_options"))
        assertFalse(contributor.supports("other_tool"))
    }

    @Test
    fun `execute with another name returns null`() = runTest {
        assertNull(contributor.execute(AgentToolCall("1", "other_tool", "{}"), args("A")))
    }

    @Test
    fun `spoken labels are preserved in full for the voice fallback`() = runTest {
        presenter.showResult = false
        val long = "L".repeat(120)

        val result = JSONObject(contributor.execute(call(), args(long))!!)

        assertEquals(long, result.getJSONArray("options").getString(0))
        assertEquals(long, sessions.current()?.options?.single()?.label)
    }

    @Test
    fun `blank kind becomes generic`() = runTest {
        contributor.execute(call(), args("A", kind = "   "))

        assertEquals("generic", sessions.current()?.kind)
    }

    private fun call(): AgentToolCall = AgentToolCall("call-1", "present_options", "{}")

    private fun args(vararg labels: String, kind: String = "poi"): JSONObject {
        val options = JSONArray()
        labels.forEachIndexed { index, label ->
            options.put(JSONObject().put("id", "o${index + 1}").put("label", label))
        }
        return JSONObject().put("kind", kind).put("options", options)
    }

    private fun rawArgs(vararg options: JSONObject, kind: String = "poi", title: String? = null): JSONObject {
        val result = JSONObject().put("kind", kind).put("options", JSONArray(options.toList()))
        if (title != null) result.put("title", title)
        return result
    }

    private fun maxOptions(): Int = contributor.schemas().single()
        .getJSONObject("function").getJSONObject("parameters")
        .getJSONObject("properties").getJSONObject("options").getInt("maxItems")

    private class FakeChoicePresenter(var showResult: Boolean = true) : ChoicePresenter {
        val shown = mutableListOf<ChoiceSession>()

        override fun isAvailable(): Boolean = true

        override fun show(session: ChoiceSession): Boolean {
            shown += session
            return showResult
        }

        override fun hide(choiceId: String) = Unit
    }
}
