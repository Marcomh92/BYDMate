package com.bydmate.app.phonelink.protocol

import java.time.DayOfWeek
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * LP.9 `rrule` subset contract ([LinkRrule]): FREQ is required and limited to
 * DAILY/WEEKLY/MONTHLY/YEARLY, INTERVAL 1-99, BYDAY only with WEEKLY, BYMONTHDAY only with
 * MONTHLY, at most one of COUNT/UNTIL, uppercase names and values, no duplicate parts, UNTIL in
 * the all-day or date-time form matching the item, and BYDAY/BYMONTHDAY must match the start.
 */
class LinkRruleTest {

    private fun rejected(rule: String, allDay: Boolean? = null) {
        try {
            LinkRrule.parse(rule, allDay)
        } catch (e: ContractFieldException) {
            assertEquals(ContractNames.F_RRULE, e.field)
            return
        }
        fail("expected rrule rejection for: $rule")
    }

    @Test
    fun `weekly rule with interval byday and count parses in any part order`() {
        val parsed = LinkRrule.parse("COUNT=5;BYDAY=MO,TU;FREQ=WEEKLY;INTERVAL=2", allDay = false)
        assertEquals(RRuleFrequency.WEEKLY, parsed.frequency)
        assertEquals(2, parsed.interval)
        assertEquals(listOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY), parsed.byDay)
        assertEquals(5, parsed.count)
        assertEquals(null, parsed.until)
        assertEquals(null, parsed.byMonthDay)
    }

    @Test
    fun `monthly bymonthday and yearly rules parse`() {
        assertEquals(21, LinkRrule.parse("FREQ=MONTHLY;BYMONTHDAY=21", allDay = false).byMonthDay)
        assertEquals(RRuleFrequency.YEARLY, LinkRrule.parse("FREQ=YEARLY", allDay = false).frequency)
        assertEquals(RRuleFrequency.DAILY, LinkRrule.parse("FREQ=DAILY;INTERVAL=3", allDay = true).frequency)
    }

    @Test
    fun `missing or unknown FREQ is rejected`() {
        rejected("INTERVAL=2")
        rejected("FREQ=HOURLY")
        rejected("FREQ=MINUTELY")
        rejected("freq=DAILY")
        rejected("")
    }

    @Test
    fun `BYDAY requires WEEKLY and BYMONTHDAY requires MONTHLY`() {
        rejected("FREQ=DAILY;BYDAY=MO")
        rejected("FREQ=WEEKLY;BYMONTHDAY=21")
        rejected("FREQ=MONTHLY;BYDAY=MO")
    }

    @Test
    fun `COUNT and UNTIL together are rejected`() {
        rejected("FREQ=DAILY;COUNT=3;UNTIL=20270104T080000Z", allDay = false)
    }

    @Test
    fun `duplicate parts unknown parts and bad values are rejected`() {
        rejected("FREQ=DAILY;FREQ=WEEKLY")
        rejected("FREQ=DAILY;WKST=MO")
        rejected("FREQ=DAILY;INTERVAL=0")
        rejected("FREQ=DAILY;INTERVAL=100")
        rejected("FREQ=DAILY;COUNT=0")
        rejected("FREQ=DAILY;COUNT=1000")
        rejected("FREQ=WEEKLY;BYDAY=MO,MO")
        rejected("FREQ=WEEKLY;BYDAY=1MO")
        rejected("FREQ=MONTHLY;BYMONTHDAY=32")
        rejected("FREQ=DAILY;")
        rejected("FREQ")
        rejected("FREQ=")
    }

    @Test
    fun `UNTIL form depends on all_day and the date must exist`() {
        // Timed items need the UTC date-time form; all-day items need the plain date form.
        assertEquals("20270104T080000Z", LinkRrule.parse("FREQ=DAILY;UNTIL=20270104T080000Z", allDay = false).until)
        assertEquals("20270104", LinkRrule.parse("FREQ=DAILY;UNTIL=20270104", allDay = true).until)
        rejected("FREQ=DAILY;UNTIL=20270104", allDay = false)
        rejected("FREQ=DAILY;UNTIL=20270104T080000Z", allDay = true)
        rejected("FREQ=DAILY;UNTIL=20270230", allDay = true)
        rejected("FREQ=DAILY;UNTIL=20270230T080000Z", allDay = false)
        // A null all_day accepts either well-formed form (the caller does not know yet).
        assertEquals("20270104", LinkRrule.parse("FREQ=DAILY;UNTIL=20270104", allDay = null).until)
        assertEquals("20270104T080000Z", LinkRrule.parse("FREQ=DAILY;UNTIL=20270104T080000Z", allDay = null).until)
    }

    @Test
    fun `rule longer than 200 characters is rejected`() {
        rejected("FREQ=DAILY;INTERVAL=1;" + "X".repeat(200))
    }

    @Test
    fun `BYDAY must include the start weekday in the event zone`() {
        // 1797840000000 is Monday 2026-12-21 09:00 in Europe/Amsterdam.
        val zone = ZoneId.of("Europe/Amsterdam")
        val monday = LinkRrule.parse("FREQ=WEEKLY;BYDAY=MO,WE", allDay = false)
        LinkRrule.validateForStart(monday, MONDAY_BEGIN, allDay = false, zone = zone)

        val tuesday = LinkRrule.parse("FREQ=WEEKLY;BYDAY=TU", allDay = false)
        try {
            LinkRrule.validateForStart(tuesday, MONDAY_BEGIN, allDay = false, zone = zone)
            fail("expected BYDAY start-weekday rejection")
        } catch (e: ContractFieldException) {
            assertEquals(ContractNames.F_RRULE, e.field)
        }
    }

    @Test
    fun `BYMONTHDAY must equal the start day of month`() {
        val zone = ZoneId.of("Europe/Amsterdam")
        val matching = LinkRrule.parse("FREQ=MONTHLY;BYMONTHDAY=21", allDay = false)
        LinkRrule.validateForStart(matching, MONDAY_BEGIN, allDay = false, zone = zone)

        val other = LinkRrule.parse("FREQ=MONTHLY;BYMONTHDAY=22", allDay = false)
        try {
            LinkRrule.validateForStart(other, MONDAY_BEGIN, allDay = false, zone = zone)
            fail("expected BYMONTHDAY start-day rejection")
        } catch (e: ContractFieldException) {
            assertEquals(ContractNames.F_RRULE, e.field)
        }
    }

    private companion object {
        const val MONDAY_BEGIN: Long = 1_797_840_000_000L
    }
}
