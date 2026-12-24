/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.ui

import it.infraconsulting.activitytrack.ui.common.clockOf
import it.infraconsulting.activitytrack.ui.common.editedRange
import it.infraconsulting.activitytrack.ui.common.editedStart
import it.infraconsulting.activitytrack.ui.common.hmOf
import it.infraconsulting.activitytrack.ui.common.localRange
import it.infraconsulting.activitytrack.ui.common.parseDate
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TimeInputTest {
	private val rome = ZoneId.of("Europe/Rome")

	@Test
	fun sameDayAndNight() {
		val d = LocalDate.of(2026, 10, 14)
		val (s, e) = localRange(d, 8 * 60, 9 * 60 + 15, rome)
		assertEquals(75L * 60_000, e - s)
		assertEquals("08:00", clockOf(s, rome))
		val (ns, ne) = localRange(d, 22 * 60, 90, rome)
		assertEquals(210L * 60_000, ne - ns)
	}

	@Test
	fun dstFallBackNightIsRealTime() {
		/* 2026-10-25 03:00 CEST -> 02:00 CET: 01:00-04:00 lasts 4 h */
		val (s, e) = localRange(LocalDate.of(2026, 10, 25), 60, 240, rome)
		assertEquals(4L * 3_600_000, e - s)
	}

	@Test
	fun dates() {
		assertEquals(LocalDate.of(2026, 10, 14), parseDate(" 2026-10-14 "))
		assertNull(parseDate("14/10/2026"))
		assertEquals("1:05", hmOf(65L * 60_000))
	}

	private fun ms(s: String) = Instant.parse(s).toEpochMilli()

	/* finding B5: 09:12:10-09:12:50 opened and saved became 24 hours */
	@Test
	fun equalTimesAreNotAWholeDay() {
		val d = LocalDate.of(2026, 10, 14)
		val (s, e) = localRange(d, 552, 552, rome)
		assertEquals(s, e)
		val (ms, me) = localRange(d, 0, 0, rome)
		assertEquals(24L * 3_600_000, me - ms)
	}

	@Test
	fun aSegmentSavedUntouchedKeepsItsInstants() {
		val d = LocalDate.of(2026, 10, 14)
		val short = ms("2026-10-14T07:12:10Z") to ms("2026-10-14T07:12:50Z")
		assertEquals(short, editedRange(short.first, short.second, d, 552, 552, rome))
		val long = ms("2026-10-14T07:00:00Z") to ms("2026-10-15T08:00:00Z")
		assertEquals(long, editedRange(long.first, long.second, d, 540, 600, rome))
		/* the second 02:30 of the night the clock goes back */
		val back = ms("2026-10-25T01:30:00Z") to ms("2026-10-25T03:00:00Z")
		assertEquals(back, editedRange(back.first, back.second, LocalDate.of(2026, 10, 25), 150, 240, rome))
		assertEquals(short.first, editedStart(short.first, d, 552, rome))
		assertEquals(ms("2026-10-14T07:10:00Z"), editedStart(short.first, d, 550, rome))
	}

	@Test
	fun onlyTheChangedTimeMoves() {
		val d = LocalDate.of(2026, 10, 14)
		val s = ms("2026-10-14T07:12:10Z")
		val e = ms("2026-10-14T08:20:40Z")
		assertEquals(ms("2026-10-14T07:00:00Z") to e, editedRange(s, e, d, 540, 620, rome))
		assertEquals(s to ms("2026-10-14T08:30:00Z"), editedRange(s, e, d, 552, 630, rome))
		/* a start past the recorded end: the end is the next day's, as when typed anew */
		assertEquals(ms("2026-10-14T20:00:00Z") to ms("2026-10-15T08:20:00Z"), editedRange(s, e, d, 1320, 620, rome))
		/* another day alone moves the whole segment, a whole day of absence too */
		assertEquals(ms("2026-10-15T07:12:10Z") to ms("2026-10-15T08:20:40Z"), editedRange(s, e, d.plusDays(1), 552, 620, rome))
		val day = ms("2026-10-13T22:00:00Z") to ms("2026-10-14T22:00:00Z")
		assertEquals(ms("2026-10-14T22:00:00Z") to ms("2026-10-15T22:00:00Z"), editedRange(day.first, day.second, d.plusDays(1), 0, 0, rome))
	}
}
