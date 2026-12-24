/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.ui.start

import it.infraconsulting.activitytrack.domain.model.SegmentKind
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

class CreatePartsTest {
	private val rome = ZoneId.of("Europe/Rome")

	@Test
	fun draftsAreWallClockTimesOfTheDay() {
		val s = SegDraft(SegmentKind.WORK, 9 * 60, 10 * 60 + 30).toInput(LocalDate.of(2026, 11, 12), rome)
		assertEquals(Instant.parse("2026-11-12T08:00:00Z").toEpochMilli(), s.startUtcMs)
		assertEquals(Instant.parse("2026-11-12T09:30:00Z").toEpochMilli(), s.endUtcMs)
	}

	@Test
	fun anEndPastMidnightFallsOnTheNextDay() {
		val s = SegDraft(SegmentKind.WORK, 22 * 60, 24 * 60 + 90).toInput(LocalDate.of(2026, 11, 12), rome)
		assertEquals(Instant.parse("2026-11-13T00:30:00Z").toEpochMilli(), s.endUtcMs)
	}

	/* 2026-03-29: Italy skips 02:00-03:00; "midnight + minutes" would be an hour off */
	@Test
	fun daylightSavingDayKeepsTheWallClock() {
		val s = SegDraft(SegmentKind.PAUSE, 4 * 60, 5 * 60).toInput(LocalDate.of(2026, 3, 29), rome)
		assertEquals(Instant.parse("2026-03-29T02:00:00Z").toEpochMilli(), s.startUtcMs)
		assertEquals(Instant.parse("2026-03-29T03:00:00Z").toEpochMilli(), s.endUtcMs)
	}

	@Test
	fun minutesFromIsTheInverseOfToInput() {
		val day = LocalDate.of(2026, 3, 28)
		val d = SegDraft(SegmentKind.TRAVEL, 23 * 60, 24 * 60 + 30)
		assertEquals(d.startMin to d.endMin, d.toInput(day, rome).minutesFrom(day, rome))
	}

	@Test
	fun referencesOnePerLine() {
		assertEquals(listOf("TCK-1", "https://x/y"), refLines(" TCK-1 \n\n https://x/y\n  "))
	}

	/* finding B6: a segment planned the evening before the plan's day crashed at the save */
	@Test
	fun aSegmentBeforeTheDayOfThePlan() {
		val day = LocalDate.of(2026, 11, 12)
		val d = SegDraft(SegmentKind.TRAVEL, -30, 60)
		val s = d.toInput(day, rome)
		assertEquals(Instant.parse("2026-11-11T22:30:00Z").toEpochMilli(), s.startUtcMs)
		assertEquals(Instant.parse("2026-11-12T00:00:00Z").toEpochMilli(), s.endUtcMs)
		assertEquals(-30 to 60, s.minutesFrom(day, rome))
		assertEquals(Instant.parse("2026-11-10T23:00:00Z").toEpochMilli(), day.atOffsetMinute(-1440, rome))
	}

	@Test
	fun offsetClockTellsTheOtherDays() {
		assertEquals(listOf("09:00", "23:30 -1", "01:30 +1"), listOf(540, -30, 1530).map { offsetClock(it) })
		assertEquals(listOf("24:00", "24:00 -1", "01:30 +1"), listOf(1440, 0, 1530).map { offsetClock(it, end = true) })
	}

	@Test
	fun anEditedSegmentStaysOnItsDay() {
		val w = SegmentKind.WORK
		assertEquals(SegDraft(w, 1320, 1530), draftOf(w, null, 1320, 90))
		assertEquals(null, draftOf(w, null, 540, 540))
		assertEquals(SegDraft(w, 0, 1440), draftOf(w, null, 0, 1440))
		/* the evening before: a new start, a new end */
		val before = SegDraft(w, -120, -30)
		assertEquals(SegDraft(w, -90, -30), draftOf(w, before, 1350, 1410))
		assertEquals(SegDraft(w, -120, -60), draftOf(w, before, 1320, 1380))
		/* untouched, also one of a whole day from 9:00 */
		assertEquals(SegDraft(w, 540, 1980), draftOf(w, SegDraft(w, 540, 1980), 540, 540))
	}
}
