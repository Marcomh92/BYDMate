package com.bydmate.app.assistant.tools

/**
 * Status codes produced by the framework itself. Tools define their own status enums; every
 * status enum serializes its constants to snake_case through [ToolJson.wireName].
 */
enum class ToolFrameworkStatus {
    /** Arguments failed schema validation or a rule check; the hint names the problem. */
    INVALID_ARGS,

    /** The model called a tool name that is not registered. */
    UNKNOWN_TOOL,

    /** The tool exists but its policy, availability or the cards setting excludes it this turn. */
    NOT_ALLOWED,

    /** The tool did not finish within its policy budget. */
    TIMEOUT,

    /** The tool (or a check) threw an unexpected exception; the cause is logged, not returned. */
    INTERNAL_ERROR,

    /** Not run because an earlier call in the same response failed. */
    SKIPPED,

    /** Third or later identical call in one turn (loop guard). */
    REPEATED_CALL,
}
