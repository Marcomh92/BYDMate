package com.bydmate.app.ui.assistant

import com.bydmate.app.assistant.cards.CardAction
import com.bydmate.app.assistant.cards.ConfirmationAction
import com.bydmate.app.assistant.cards.ConfirmationCard
import com.bydmate.app.assistant.cards.ConfirmationCardButton
import com.bydmate.app.assistant.cards.EntityCard
import com.bydmate.app.assistant.cards.EntityCardButton
import com.bydmate.app.assistant.cards.EntityCardSubject
import com.bydmate.app.assistant.cards.InfoCard
import com.bydmate.app.assistant.cards.InfoCardButton
import com.bydmate.app.assistant.cards.InfoMetric
import com.bydmate.app.assistant.cards.InfoRow
import com.bydmate.app.assistant.cards.ListCard
import com.bydmate.app.assistant.cards.ListCardRow
import com.bydmate.app.assistant.core.CardTextSize
import com.bydmate.app.assistant.entities.EntityKind
import com.bydmate.app.assistant.entities.EntityRef
import com.bydmate.app.assistant.safety.ActionTarget
import com.bydmate.app.assistant.safety.SensitiveActionKind
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Show-time image-slot budget of [CardImageBudget]: the tier is 120 dp when the worst-case
 * card height without an image plus 120 dp plus the 12 dp section gap fits the placed height,
 * else 72 dp when that fits, else 0. All expected heights below are hand-derived from
 * CardTokens (title 34 sp/line, header top 12 dp, title top 8 dp, 64 dp close ring dominating
 * a 1-line title, bottom padding 14 dp, metric tile max(96, 24+42s+2+28s), row panel
 * 16+28s+2+34s, button row max(76, 20+56s)) at scale s.
 */
class CardImageBudgetTest {

    private fun info(
        imageRef: String? = "i1",
        metrics: List<InfoMetric> = emptyList(),
        rows: List<InfoRow> = emptyList(),
        buttons: List<InfoCardButton> = emptyList(),
    ): InfoCard = InfoCard(
        id = "k1",
        title = "Title",
        metrics = metrics,
        rows = rows,
        buttons = buttons,
        imageRef = imageRef,
    )

    private fun entity(
        imageRef: String? = "i1",
        primaryLine: String? = null,
        secondaryLines: List<String> = emptyList(),
        buttons: List<EntityCardButton> = emptyList(),
    ): EntityCard = EntityCard(
        id = "k1",
        subject = EntityCardSubject.PLACE,
        ref = EntityRef.of(EntityKind.PLACE, 1),
        title = "Title",
        primaryLine = primaryLine,
        secondaryLines = secondaryLines,
        buttons = buttons,
        imageRef = imageRef,
    )

    @Test
    fun `effectiveTextScale multiplies only for large and falls back to 1 for degenerate font scales`() {
        val cases = listOf(
            Triple(1f, CardTextSize.STANDARD, 1f),
            Triple(1f, CardTextSize.LARGE, 1.15f),
            Triple(1.3f, CardTextSize.STANDARD, 1.3f),
            Triple(1.3f, CardTextSize.LARGE, 1.495f),
            Triple(0f, CardTextSize.STANDARD, 1f),
            Triple(0f, CardTextSize.LARGE, 1.15f),
            Triple(-2f, CardTextSize.STANDARD, 1f),
            Triple(Float.NaN, CardTextSize.STANDARD, 1f),
            Triple(Float.POSITIVE_INFINITY, CardTextSize.STANDARD, 1f),
        )
        for ((fontScale, textSize, expected) in cases) {
            assertEquals(
                "scale for fontScale=$fontScale size=$textSize",
                expected,
                CardImageBudget.effectiveTextScale(fontScale, textSize),
                0.001f,
            )
        }
    }

    @Test
    fun `minimal info card worst case is 90dp and tiers flip exactly at the fit boundaries`() {
        // Header: 12 + max(8 + 34, 64) = 76; body 0; bottom 14 -> worst 90.
        // 90 + 120 + 12 = 222 fits standard; 90 + 72 + 12 = 174 fits compact.
        val card = info()
        assertEquals(90f, CardImageBudget.worstCaseHeightDp(card, titleMaxLines = 1, effectiveTextScale = 1f), 0.001f)
        assertEquals(120f, CardImageBudget.slotHeightDp(card, 1, 1f, 222f), 0.001f)
        assertEquals(72f, CardImageBudget.slotHeightDp(card, 1, 1f, 221f), 0.001f)
        assertEquals(72f, CardImageBudget.slotHeightDp(card, 1, 1f, 174f), 0.001f)
        assertEquals(0f, CardImageBudget.slotHeightDp(card, 1, 1f, 173f), 0.001f)
        assertEquals(0f, CardImageBudget.slotHeightDp(card, 1, 1f, 0f), 0.001f)
        assertEquals(0f, CardImageBudget.slotHeightDp(card, 1, 1f, -10f), 0.001f)
        // A roomy placed height (e.g. a 1920x1200-class display cap) always grants the 120 tier.
        assertEquals(120f, CardImageBudget.slotHeightDp(card, 1, 1f, 542f), 0.001f)
    }

    @Test
    fun `info metrics rows and buttons accumulate into the worst case`() {
        // Metrics body: 4 + max(96, 24+42+2+28) = 100. Rows: 8 + (16+28+2+34) = 88.
        // Buttons: 12 + max(76, 20+56) = 88. Body 276; worst = 76 + 276 + 14 = 366.
        // 366 + 120 + 12 = 498 fits standard; 366 + 72 + 12 = 450 fits compact.
        val card = info(
            metrics = listOf(InfoMetric("SoC", "80")),
            rows = listOf(InfoRow("Range", "300 km")),
            buttons = listOf(InfoCardButton("OK", "ok")),
        )
        assertEquals(366f, CardImageBudget.worstCaseHeightDp(card, 1, 1f), 0.001f)
        assertEquals(120f, CardImageBudget.slotHeightDp(card, 1, 1f, 498f), 0.001f)
        assertEquals(72f, CardImageBudget.slotHeightDp(card, 1, 1f, 497f), 0.001f)
        assertEquals(72f, CardImageBudget.slotHeightDp(card, 1, 1f, 450f), 0.001f)
        assertEquals(0f, CardImageBudget.slotHeightDp(card, 1, 1f, 449f), 0.001f)
    }

    @Test
    fun `entity lines count once each and blank lines are ignored`() {
        // Lines body: 4 + (34 + 2*28) + 2 gaps * 2 = 98; worst = 76 + 98 + 14 = 188.
        val withLines = entity(primaryLine = "Open now", secondaryLines = listOf("Street 1", "City"))
        assertEquals(188f, CardImageBudget.worstCaseHeightDp(withLines, 1, 1f), 0.001f)
        assertEquals(120f, CardImageBudget.slotHeightDp(withLines, 1, 1f, 320f), 0.001f)
        assertEquals(72f, CardImageBudget.slotHeightDp(withLines, 1, 1f, 319f), 0.001f)
        assertEquals(72f, CardImageBudget.slotHeightDp(withLines, 1, 1f, 272f), 0.001f)
        assertEquals(0f, CardImageBudget.slotHeightDp(withLines, 1, 1f, 271f), 0.001f)

        val blankLines = entity(primaryLine = "  ", secondaryLines = listOf("", "   "))
        assertEquals(90f, CardImageBudget.worstCaseHeightDp(blankLines, 1, 1f), 0.001f)
    }

    @Test
    fun `title lines and text scale grow the worst case through line heights only`() {
        val card = info()
        // 2 title lines: header 12 + max(8 + 68, 64) = 88; worst 102.
        assertEquals(102f, CardImageBudget.worstCaseHeightDp(card, 2, 1f), 0.001f)
        // Zero title lines coerce to one.
        assertEquals(90f, CardImageBudget.worstCaseHeightDp(card, 0, 1f), 0.001f)
        // Scale 2, 1 title line: header 12 + max(8 + 68, 64) = 88; worst 102.
        assertEquals(102f, CardImageBudget.worstCaseHeightDp(card, 1, 2f), 0.001f)
        // Scale 1.15 (LARGE), 2 lines: header 12 + (8 + 68*1.15) = 98.2; worst 112.2.
        assertEquals(112.2f, CardImageBudget.worstCaseHeightDp(card, 2, 1.15f), 0.001f)
        // Row panel scales both lines: 16 + 28*2 + 2 + 34*2 = 142 at scale 2.
        val withRow = info(rows = listOf(InfoRow("Range", "300 km")))
        assertEquals(248f, CardImageBudget.worstCaseHeightDp(withRow, 1, 2f), 0.001f)
    }

    @Test
    fun `slot height is zero without a usable image ref or on kinds that carry none`() {
        assertEquals(0f, CardImageBudget.slotHeightDp(info(imageRef = null), 1, 1f, 5_000f), 0.001f)
        assertEquals(0f, CardImageBudget.slotHeightDp(info(imageRef = "   "), 1, 1f, 5_000f), 0.001f)
        assertEquals(0f, CardImageBudget.slotHeightDp(entity(imageRef = null), 1, 1f, 5_000f), 0.001f)
        assertEquals(0f, CardImageBudget.slotHeightDp(entity(imageRef = ""), 1, 1f, 5_000f), 0.001f)

        val list = ListCard(id = "k2", title = "Pick", rows = listOf(ListCardRow.Option(1, "A")))
        assertEquals(0f, CardImageBudget.slotHeightDp(list, 1, 1f, 5_000f), 0.001f)

        val confirmation = ConfirmationCard(
            id = "k3",
            title = "Confirm",
            buttons = listOf(ConfirmationCardButton("OK", ConfirmationAction.Confirm())),
            action = SensitiveActionKind.CALL,
            target = ActionTarget.Entity(EntityRef.of(EntityKind.PLACE, 1)),
        )
        assertEquals(0f, CardImageBudget.slotHeightDp(confirmation, 1, 1f, 5_000f), 0.001f)
    }

    @Test
    fun `cardButtonRowCount matches the button grid row rule`() {
        val cases = listOf(
            Triple(-1, false, 0),
            Triple(0, true, 0),
            Triple(1, false, 1),
            Triple(2, true, 1),
            Triple(3, false, 1),
            Triple(3, true, 2),
            Triple(4, false, 2),
            Triple(4, true, 2),
            Triple(5, false, 3),
            Triple(6, true, 3),
            Triple(7, false, 4),
        )
        for ((count, leadingPrimary, expected) in cases) {
            assertEquals(
                "rows for count=$count leadingPrimary=$leadingPrimary",
                expected,
                cardButtonRowCount(count, leadingPrimary),
            )
        }
        // The budget consumes the same rule: 3 entity buttons with a leading primary cost 2 rows.
        // Buttons body: 4 (no lines) + 2*76 + 24 = 180; worst = 76 + 180 + 14 = 270.
        val navigate = CardAction.Navigate(EntityRef.of(EntityKind.PLACE, 1))
        val card = entity(
            buttons = listOf(
                EntityCardButton("Navigate", navigate, primary = true),
                EntityCardButton("Call", navigate),
                EntityCardButton("Share", navigate),
            ),
        )
        assertEquals(270f, CardImageBudget.worstCaseHeightDp(card, 1, 1f), 0.001f)
    }
}

/*
 * Logic Verified: effectiveTextScale is fontScale alone for STANDARD and fontScale x1.15 for
 * LARGE, with non-positive/non-finite font scales falling back to 1.0 before the multiplier;
 * worstCaseHeightDp reproduces the hand-derived header (close-ring dominated at 1 title line,
 * 2-line and scaled titles grow it), info metric/row/button bodies and entity line bodies
 * (blank lines ignored); slotHeightDp grants 120dp exactly at worst+132, 72dp exactly at
 * worst+84, else 0, never grants a tier without a non-blank image ref or on list/confirmation
 * cards, and grants nothing for non-positive maxHeight; cardButtonRowCount (the rule shared
 * with CardButtonGrid) matches the grid table including the leading-primary third-button split
 * and negative counts, and the budget consumes that same rule.
 * Bugs Documented: none (no production defect found while writing these tests).
 * Fakes Updated: none.
 * Review Status: pending dedicated test review.
 */
