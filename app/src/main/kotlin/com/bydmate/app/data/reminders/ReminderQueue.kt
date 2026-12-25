package com.bydmate.app.data.reminders

import com.bydmate.app.assistant.signals.CarLocation

/**
 * Shared naming of reminder initiatives and queued-delivery cancellation (REM-07).
 *
 * A fired reminder is queued in `InitiativeEngine` under [ReminderInitiativeKeys.forRow], derived
 * from the row id and the `firedCount` the fire produced. Any change that ends or re-arms the row
 * cancels that queued item by the same key.
 */
fun interface ReminderCanceller {
    /** Cancels the queued initiative stored under [key] with the diagnostics [reason]. */
    fun cancel(key: String, reason: String)
}

/** Initiative keys of fired reminders; the engine submits and the service cancels by the same key. */
object ReminderInitiativeKeys {
    const val PREFIX = "reminder-"

    /** Diagnostics reason when the driver cancels the reminder. */
    const val DROP_CANCELLED = "cancelled"

    /** Diagnostics reason when the driver marks the reminder done. */
    const val DROP_DONE = "done"

    /** Diagnostics reason when the driver postpones the reminder ("Later"). */
    const val DROP_POSTPONED = "postponed"

    /** The initiative id of the [firedCount] fire of row [rowId]. */
    fun forRow(rowId: Long, firedCount: Int): String = "$PREFIX$rowId-$firedCount"
}

/**
 * The GPS-fix quality gate shared by reminder arming, disarming and firing (REM-05):
 * only a live fix of at most [MAX_ACCURACY_M] metres and at most [MAX_AGE_MS] milliseconds old
 * may change trigger state. Unknown accuracy or age is rejected.
 */
object ReminderFixes {
    /** Maximum accepted horizontal accuracy in metres. */
    const val MAX_ACCURACY_M = 50f

    /** Maximum accepted age of a fix in milliseconds. */
    const val MAX_AGE_MS = 10_000L

    /** True when [location] is present, accurate enough and recent enough at [nowWallMs]. */
    fun isGoodFix(location: CarLocation?, nowWallMs: Long): Boolean {
        if (location == null) return false
        val accuracy = location.accuracyMeters ?: return false
        if (accuracy <= 0f || accuracy > MAX_ACCURACY_M) return false
        if (location.atWallMs <= 0L) return false
        val age = nowWallMs - location.atWallMs
        return age in 0L..MAX_AGE_MS
    }
}
