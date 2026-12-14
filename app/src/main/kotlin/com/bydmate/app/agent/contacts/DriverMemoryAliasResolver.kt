package com.bydmate.app.agent.contacts

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves a spoken relationship ("жена", "мама") to a stored contact name.
 *
 * There is deliberately no alias concept: [com.bydmate.app.agent.DriverMemory] keeps pinned slots
 * and free-form facts with no relationship-to-name mapping, and inventing one here (a new storage
 * format or a new settings key) would be a write path this task must not add. So this resolver
 * always returns null and the caller treats the query as a name. The class stays as the seam: when
 * driver memory grows a real alias concept, only this file changes. It takes no lookup key because
 * there is nothing to look up yet — the parameter returns with the alias map.
 */
@Singleton
class DriverMemoryAliasResolver @Inject constructor() {

    /**
     * Returns the stored name for the spoken relationship, or null when driver memory holds no
     * such alias. Today that is always null — see the class comment. The constant return is the
     * point, not a smell: the function is the seam a future alias map plugs into.
     */
    @Suppress("FunctionOnlyReturningConstant")
    fun resolve(): String? = null
}
