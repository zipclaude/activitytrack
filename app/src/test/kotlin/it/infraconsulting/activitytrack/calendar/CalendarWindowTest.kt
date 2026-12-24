/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.calendar

import it.infraconsulting.activitytrack.domain.calendar.PlannedEvent
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class CalendarWindowTest {
	private fun event(key: String, startMs: Long) =
		PlannedEvent(key, null, Instant.ofEpochMilli(startMs), Instant.ofEpochMilli(startMs + 1), key, "", null)

	/* finding B27: an event outside the window searched was inserted again at every sync */
	@Test
	fun onlyEventsTheSyncFindsAgainAreWritten() {
		val all = listOf(event("before", 99), event("first", 100), event("last", 199), event("after", 200))
		assertEquals(listOf("first", "last"), CalendarSync.inWindow(all, 100, 200).map { it.key })
	}
}
