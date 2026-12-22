package com.bydmate.app.assistant.cards

import com.bydmate.app.assistant.tools.AvailabilityContext
import com.bydmate.app.assistant.tools.Tool
import com.bydmate.app.assistant.tools.ToolAutomation
import com.bydmate.app.assistant.tools.ToolConcurrency
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolPolicy
import com.bydmate.app.assistant.tools.ToolResult
import com.bydmate.app.assistant.tools.ToolRisk
import com.bydmate.app.assistant.tools.ToolSchema
import com.bydmate.app.assistant.tools.ValidatedArgs
import com.bydmate.app.assistant.tools.objectItem

/** Result statuses of `show_info` (Appendix A). */
enum class ShowInfoStatus {
    /** The info card is staged for the reply's anchor. */
    STAGED,
}

/**
 * `show_info{title, metrics | rows, buttons, image_ref?}`: stages a composed info card holding up
 * to 3 metric tiles or 2 label/value rows and up to 3 say-buttons (Sections 4.7 and 4.11;
 * Appendix A).
 *
 * The card's copy is model-composed (plus at most one image ref, below): a button carries a `say`
 * text that the Stage sends to the model as the driver's words ([InfoCardButton]); composed
 * cards cannot run tools directly, so they cannot bypass the sensitive-action gate. The optional
 * `image_ref` is an opaque ref returned by `web_search` with `kind:"image"`; it is attached to
 * [InfoCard.imageRef] and resolved through [ImageRefStore] during validation, so an unknown or
 * URL-shaped ref fails with `invalid_args` and the hint `image ref not found`. The store is read
 * from the [ToolContext] attachment [IMAGE_REFS_ATTACHMENT] when attached, else from the store
 * passed to the constructor — a fresh per-tool instance unless DI supplies the shared
 * `@Singleton` store. Structural problems fail with `invalid_args` and a hint: both
 * metrics and rows, too many items, or blank labels/values (the schema already rejects both
 * metrics and rows via `atMostOneOf`). Over-length text is shortened with an ellipsis and reported
 * in the result's `warnings`: the metric limits are label 14, value 8, unit 5; row label 14,
 * value 24; button label 16 and `say` 80. The card text (title plus tiles/rows, excluding buttons)
 * is at most 120 characters by these limits. Success is `{"ok":true,"status":"staged",
 * "card":"k<n>","warnings":[...]}` (`warnings` only when text was shortened).
 *
 * The card stager is read from the [ToolContext] attachment [CardAttachments.CARDS]. The tool is
 * unavailable while cards are off ([availability]).
 */
class ShowInfoTool(
    private val availability: CardAvailability = CardAvailability.AlwaysOn,
    private val imageRefs: ImageRefStore = ImageRefStore(),
) : Tool {
    override val name: String = "show_info"

    override val description: String =
        "Show a few facts at a glance: up to 3 figures (metrics) or 2 label-value rows, with up to 3 buttons. " +
            "Keep metric values to 4 characters plus the unit and labels to 10 characters so three tiles fit, " +
            "and start a button label with a verb. A button tap sends its say text to you as the driver's " +
            "words. For car stats, route details and similar. Optionally pass image_ref from web_search " +
            "kind image to add one image."

    override val schema: ToolSchema = ToolSchema {
        string("title", maxLength = 28, truncate = true)
        array(
            "metrics",
            objectItem {
                string("label", maxLength = 14, truncate = true)
                string("value", maxLength = 8, truncate = true)
                string("unit", maxLength = 5, truncate = true)
                enumString("tone", MetricTone.wireValues)
                required("label", "value")
            },
            maxItems = 3,
        )
        array(
            "rows",
            objectItem {
                string("label", maxLength = 14, truncate = true)
                string("value", maxLength = 24, truncate = true)
                required("label", "value")
            },
            maxItems = 2,
        )
        array(
            "buttons",
            objectItem {
                string("label", maxLength = 16, truncate = true)
                string("say", maxLength = 80, truncate = true)
                required("label", "say")
            },
            maxItems = 3,
        )
        string(
            "image_ref",
            description = "Image ref from web_search kind image",
            maxLength = 16,
            truncate = true,
        )
        required("title")
        atMostOneOf("metrics", "rows")
    }

    override val policy: ToolPolicy = ToolPolicy(
        risk = ToolRisk.UI,
        concurrency = ToolConcurrency.EXCLUSIVE,
        automation = ToolAutomation.DENIED,
        finalWhenOk = true,
    )

    override suspend fun available(ctx: AvailabilityContext): Boolean = availability.isEnabled()

    override suspend fun execute(args: ValidatedArgs, ctx: ToolContext): ToolResult {
        val stager = ctx.cardStager() ?: return ToolResult.internalError()
        stager.recordCardToolCall()
        val rawTitle = args.string("title") ?: return ToolResult.invalidArgs(MISSING_TITLE_HINT)
        val warnings = linkedSetOf<String>()
        val card = InfoCard(
            id = stager.nextCardId(),
            title = restoreTruncated(rawTitle, args.wasTruncated("title"), warnings, CardValidator.WARNING_TITLE),
            metrics = args.objects("metrics").orEmpty().map { metricOf(it, warnings) },
            rows = args.objects("rows").orEmpty().map { rowOf(it, warnings) },
            buttons = args.objects("buttons").orEmpty().map { buttonOf(it, warnings) },
            imageRef = args.string("image_ref")?.trim()?.takeIf { it.isNotEmpty() },
        )
        return stageCardWithImageRefs(
            card = card,
            stager = stager,
            status = ShowInfoStatus.STAGED,
            imageRefs = ctx.imageRefStore() ?: imageRefs,
            extraWarnings = warnings.toList(),
        )
    }
}

private fun metricOf(metric: ValidatedArgs, warnings: MutableCollection<String>): InfoMetric = InfoMetric(
    label = restoreTruncated(
        metric.string("label").orEmpty(),
        metric.wasTruncated("label"),
        warnings,
        CardValidator.WARNING_METRIC,
    ),
    value = restoreTruncated(
        metric.string("value").orEmpty(),
        metric.wasTruncated("value"),
        warnings,
        CardValidator.WARNING_METRIC,
    ),
    unit = metric.string("unit")?.let { unit ->
        restoreTruncated(unit, metric.wasTruncated("unit"), warnings, CardValidator.WARNING_METRIC)
    },
    tone = MetricTone.fromWire(metric.enumValue("tone")),
)

private fun rowOf(row: ValidatedArgs, warnings: MutableCollection<String>): InfoRow = InfoRow(
    label = restoreTruncated(
        row.string("label").orEmpty(),
        row.wasTruncated("label"),
        warnings,
        CardValidator.WARNING_ROW,
    ),
    value = restoreTruncated(
        row.string("value").orEmpty(),
        row.wasTruncated("value"),
        warnings,
        CardValidator.WARNING_ROW,
    ),
)

private fun buttonOf(button: ValidatedArgs, warnings: MutableCollection<String>): InfoCardButton = InfoCardButton(
    label = restoreTruncated(
        button.string("label").orEmpty(),
        button.wasTruncated("label"),
        warnings,
        CardValidator.WARNING_BUTTON_LABEL,
    ),
    say = restoreTruncated(
        button.string("say").orEmpty(),
        button.wasTruncated("say"),
        warnings,
        CardValidator.WARNING_BUTTON_SAY,
    ),
)

private const val MISSING_TITLE_HINT = "Missing required parameter \"title\"."
