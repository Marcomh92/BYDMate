package com.bydmate.app.agent.poi

import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSession

/** Shared fake for the contributor tests: records the last shown session, only reports screen availability. */
class FakePoiPresenter(var showResult: Boolean = true) : ChoicePresenter {
    var lastSession: ChoiceSession? = null
        private set

    override fun isAvailable(): Boolean = true

    override fun show(session: ChoiceSession): Boolean {
        lastSession = session
        return showResult
    }

    override fun hide(choiceId: String) = Unit
}
