/*
 * Copyright (c) 2025 Vitor Pamplona
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to use,
 * copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the
 * Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN
 * AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
 * WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package com.vitorpamplona.cordn.spec02Envelopes

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [CordnCalendar.timedEvent], [CordnCalendar.allDayEvent] and [CordnCalendar.cancelTags], as cordn-web writes them. */
class CordnCalendarOutboundTest {
    private val alice = "aa".repeat(32)

    @Test
    fun aTimedEventIsTaggedAsCordnWebTagsIt() {
        // cordn-web `createCalendarEventMessage`, a 90-minute event across midnight UTC.
        val out =
            CordnCalendar.timedEvent(
                d = "meetup",
                title = "Meetup",
                startSeconds = 1_767_222_000L,
                endSeconds = 1_767_227_400L,
                timeZone = "Europe/Lisbon",
                description = "Bring snacks",
                location = "Room 4",
                link = "https://example.com/meetup",
            )
        assertEquals(CordnMessageKinds.CALENDAR_TIME, out.kind)
        assertEquals("Bring snacks", out.content)
        assertEquals(
            listOf(
                listOf("d", "meetup"),
                listOf("title", "Meetup"),
                listOf("start", "1767222000"),
                listOf("end", "1767227400"),
                listOf("D", "20453"),
                listOf("D", "20454"),
                listOf("start_tzid", "Europe/Lisbon"),
                listOf("end_tzid", "Europe/Lisbon"),
                listOf("location", "Room 4"),
                listOf("r", "https://example.com/meetup"),
                listOf("alt", "Calendar event: Meetup"),
            ),
            out.tags.map { it.toList() },
        )
        assertTrue(CordnCalendar.isValidEvent(out.kind, out.content, out.tags))
    }

    @Test
    fun aTimedEventWithoutAnEndHasNoEndTags() {
        val out = CordnCalendar.timedEvent(d = "x", title = "T", startSeconds = 1_767_222_000L, endSeconds = null, timeZone = "UTC")
        assertEquals(listOf("D", "20453"), out.tags.first { it[0] == "D" }.toList())
        assertTrue(out.tags.none { it[0] == "end" || it[0] == "end_tzid" })
    }

    @Test
    fun anAllDayEventUsesDatesAndNoTimeZone() {
        val out = CordnCalendar.allDayEvent(d = "trip", title = "Trip", startDate = "2026-01-02", endDate = "2026-01-05")
        assertEquals(CordnMessageKinds.CALENDAR_DATE, out.kind)
        assertEquals(
            listOf(listOf("d", "trip"), listOf("title", "Trip"), listOf("start", "2026-01-02"), listOf("end", "2026-01-05"), listOf("alt", "Calendar event: Trip")),
            out.tags.map { it.toList() },
        )
    }

    @Test
    fun anEventOtherClientsWouldRefuseIsNeverBuilt() {
        assertFailsWith<IllegalArgumentException> { CordnCalendar.timedEvent("x", "T", startSeconds = 100L, endSeconds = 50L, timeZone = "UTC") }
        assertFailsWith<IllegalArgumentException> { CordnCalendar.timedEvent("x", "  ", startSeconds = 100L, endSeconds = null, timeZone = "UTC") }
        assertFailsWith<IllegalArgumentException> { CordnCalendar.allDayEvent("x", "T", startDate = "2026-01-05", endDate = "2026-01-05") }
        assertFailsWith<IllegalArgumentException> { CordnCalendar.timedEvent("has:colon", "T", startSeconds = 100L, endSeconds = null, timeZone = "UTC") }
        assertFailsWith<IllegalArgumentException> { CordnCalendar.timedEvent("x", "T", startSeconds = 100L, endSeconds = null, timeZone = "UTC", link = "javascript:alert(1)") }
    }

    @Test
    fun anOffsetZoneIsRefusedAsTheZone() {
        // What java.time names a fixed-offset zone: not an IANA name, so cordn-web refuses it.
        assertFalse(CordnCalendar.isTimeZoneId("GMT+05:30"))
        assertFalse(CordnCalendar.isTimeZoneId("+05:30"))
        assertTrue(CordnCalendar.isTimeZoneId("Asia/Kolkata"))
        assertTrue(CordnCalendar.isTimeZoneId("UTC"))
        val error = assertFailsWith<IllegalArgumentException> { CordnCalendar.timedEvent("x", "T", startSeconds = 100L, endSeconds = null, timeZone = "GMT+05:30") }
        assertTrue(error.message!!.contains("GMT+05:30"), "the cause is the zone: ${error.message}")
    }

    @Test
    fun aNewIdentifierIsOneEveryClientAccepts() {
        val d = CordnCalendar.newIdentifier()
        assertEquals(32, d.length)
        assertTrue(CordnCalendar.isValidEvent(CordnMessageKinds.CALENDAR_DATE, "", arrayOf(arrayOf("d", d), arrayOf("title", "T"), arrayOf("start", "2026-01-02"))))
    }

    @Test
    fun aCancellationNamesTheEventAndCancelsItInTheFold() {
        val out = CordnCalendar.timedEvent(d = "meetup", title = "Meetup", startSeconds = 1_767_222_000L, endSeconds = null, timeZone = "UTC")
        val event = CordnEnvelope.build(alice, 1_767_000_000L, out.kind, out.tags, out.content)
        val tags = CordnCalendar.cancelTags(event)
        assertEquals(
            listOf(listOf("a", "31923:$alice:meetup"), listOf("e", event.id, "", alice), listOf("k", "31923"), listOf("alt", "Calendar event cancelled")),
            tags.map { it.toList() },
        )
        assertEquals("31923:$alice:meetup", CordnCalendar.cancelledCoordinate(CordnMessageKinds.DELETION, tags))

        val cancel = CordnEnvelope.build(alice, 1_767_000_100L, CordnMessageKinds.DELETION, tags, CordnCalendar.CANCEL_CONTENT)
        val fold = CordnCalendar.fold(listOf(CordnDeliveredMessage(event, 1L), CordnDeliveredMessage(cancel, 2L)))
        assertTrue(event.id in fold.cancelled)
    }
}
