package com.bydmate.app.assistant.tools

/** Validation rules that the provider-safe schema cannot express (Section 4.6, Appendix A). */
internal sealed class ToolValidationRule {

    /** One field or `field:true` flag in an exactly-one rule. */
    data class Alternative(val field: String, val mustBeTrue: Boolean)

    /** Exactly one of [alternatives] must be provided. */
    data class ExactlyOneOf(val alternatives: List<Alternative>) : ToolValidationRule()

    /** At most one of [fields] may be provided. */
    data class AtMostOneOf(val fields: List<String>) : ToolValidationRule()

    /** [field] may only be provided together with [other]. */
    data class OnlyWith(val field: String, val other: String) : ToolValidationRule()
}
