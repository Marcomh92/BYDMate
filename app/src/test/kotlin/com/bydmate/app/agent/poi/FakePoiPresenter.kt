package com.bydmate.app.agent.poi

import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSession

/** Shared fake for the contributor tests: records nothing, only reports screen availability. */
class FakePoiPresenter(var showResult: Boolean = true) : ChoicePresenter {
    override fun isAvailable(): Boolean = true

    override fun show(session: ChoiceSession): Boolean = showResult

    override fun hide(choiceId: String) = Unit
}
