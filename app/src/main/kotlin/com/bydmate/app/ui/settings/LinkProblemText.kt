package com.bydmate.app.ui.settings

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.bydmate.app.R

/**
 * The Phone link page's plain-words sentence for a link [reason] code in the app language
 * (LNK-8), resolved from string resources; an unknown code gets a generic sentence.
 */
@Composable
internal fun linkProblemText(reason: String): String = stringResource(linkProblemTextRes(reason))

/**
 * String resource explaining [reason], or `R.string.settings_phonelink_problem_unknown` for a
 * code with no sentence; a `closing_` action prefix is ignored, matching the link log fallback.
 */
@StringRes
internal fun linkProblemTextRes(reason: String): Int =
    LINK_PROBLEM_TEXT_RES[reason]
        ?: LINK_PROBLEM_TEXT_RES[reason.removePrefix(CLOSING_PREFIX)]
        ?: R.string.settings_phonelink_problem_unknown

private const val CLOSING_PREFIX = "closing_"

// Every reason code LinkTrace and LinkErrorMapper records; a new code gets a sentence here and
// in strings_v3_phonelink.xml so the Phone link page never shows a bare code for a known problem.
private val LINK_PROBLEM_TEXT_RES: Map<String, Int> = mapOf(
    "keystore" to R.string.settings_phonelink_problem_keystore,
    "unknown_peer" to R.string.settings_phonelink_problem_unknown_peer,
    "bad_proof" to R.string.settings_phonelink_problem_bad_proof,
    "version" to R.string.settings_phonelink_problem_version,
    "commit_mismatch" to R.string.settings_phonelink_problem_commit_mismatch,
    "invalid_key" to R.string.settings_phonelink_problem_invalid_key,
    "user_rejected" to R.string.settings_phonelink_problem_user_rejected,
    "bad_confirm" to R.string.settings_phonelink_problem_bad_confirm,
    "not_in_pairing_mode" to R.string.settings_phonelink_problem_not_in_pairing_mode,
    "peer_refused" to R.string.settings_phonelink_problem_peer_refused,
    "protocol_error" to R.string.settings_phonelink_problem_protocol_error,
    "protocol_violation" to R.string.settings_phonelink_problem_protocol_violation,
    "timeout" to R.string.settings_phonelink_problem_timeout,
    "connect_failed" to R.string.settings_phonelink_problem_connect_failed,
    "pair_failed" to R.string.settings_phonelink_problem_pair_failed,
    "cancelled" to R.string.settings_phonelink_problem_cancelled,
    "transport" to R.string.settings_phonelink_problem_transport,
    "closed" to R.string.settings_phonelink_problem_closed,
    "transport_closed" to R.string.settings_phonelink_problem_transport_closed,
    "write_failed" to R.string.settings_phonelink_problem_write_failed,
    "write_timeout" to R.string.settings_phonelink_problem_write_timeout,
    "hello_failed" to R.string.settings_phonelink_problem_hello_failed,
    "liveness_timeout" to R.string.settings_phonelink_problem_liveness_timeout,
    "closed_locally" to R.string.settings_phonelink_problem_closed_locally,
    "old_phone" to R.string.settings_phonelink_problem_old_phone,
    "unpaired" to R.string.settings_phonelink_problem_unpaired,
    "replaced" to R.string.settings_phonelink_problem_replaced,
    "shutdown" to R.string.settings_phonelink_problem_shutdown,
    "no_session" to R.string.settings_phonelink_problem_no_session,
    "no_sim" to R.string.settings_phonelink_problem_no_sim,
    "radio_off" to R.string.settings_phonelink_problem_radio_off,
    "frame_error" to R.string.settings_phonelink_problem_frame_error,
    "io_error" to R.string.settings_phonelink_problem_io_error,
    "malformed_push" to R.string.settings_phonelink_problem_malformed_push,
    "bad_response" to R.string.settings_phonelink_problem_bad_response,
    "invalid_settings" to R.string.settings_phonelink_problem_invalid_settings,
    "notification_access" to R.string.settings_phonelink_problem_notification_access,
    "no_permission" to R.string.settings_phonelink_problem_no_permission,
)
