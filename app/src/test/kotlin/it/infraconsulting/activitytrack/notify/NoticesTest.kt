/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.notify

import it.infraconsulting.activitytrack.R
import it.infraconsulting.activitytrack.data.db.SegmentEntity
import it.infraconsulting.activitytrack.data.db.TimeEntryEntity
import it.infraconsulting.activitytrack.domain.activity.ActivityStatus
import it.infraconsulting.activitytrack.domain.model.QuickAction
import it.infraconsulting.activitytrack.domain.model.SegmentKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NoticesTest {
	private fun entry(id: Long, mode: SegmentKind?, updated: Long = 0) = TimeEntryEntity(
		id = id, uid = null, companyId = null, clientId = null, status = ActivityStatus.RUNNING, mode = mode, zoneId = "UTC", createdUtcMs = 0, updatedUtcMs = updated,
	)

	private fun seg(id: Long, kind: SegmentKind, from: Long, to: Long?) = SegmentEntity(entryId = id, kind = kind, startUtcMs = from, endUtcMs = to, zoneId = "UTC")

	/* finding B10: the ids of the sync, update, plugin and policy notices read as an entry's */
	@Test
	fun onlyTheActivitiesNoticesAreTheirs() {
		val shown = listOf(
			NotificationIds.of(3, NotificationIds.ONGOING) to NotificationChannels.ONGOING,
			NotificationIds.of(4, NotificationIds.PLANNED_END) to NotificationChannels.CONFIRM,
			7302 to NotificationChannels.SYNC, 7401 to NotificationChannels.UPDATES, 0x4A000005 to NotificationChannels.REMOTE, 48_000 to NotificationChannels.POLICY,
			NotificationIds.of(9, NotificationIds.PLANNED) to NotificationChannels.PLANNED,
			NotificationIds.of(0, NotificationIds.DAY_START) to NotificationChannels.DAY_START,
			15 to NotificationChannels.ONGOING,
		)
		assertEquals(setOf(3L, 4L), NotificationIds.entriesOf(shown))
	}

	/* finding B9: a to-do started, ticked or deleted is no longer in the list, its notice stayed */
	@Test
	fun remindersOfToDosGoneAreStale() {
		val gone = NotificationIds.of(9, NotificationIds.PLANNED)
		val shown = listOf(
			gone to NotificationChannels.PLANNED, NotificationIds.of(5, NotificationIds.PLANNED) to NotificationChannels.PLANNED,
			NotificationIds.of(0, NotificationIds.UNWORKED) to NotificationChannels.PLANNED,
			NotificationIds.of(9, NotificationIds.ONGOING) to NotificationChannels.ONGOING,
		)
		assertEquals(listOf(gone), NotificationIds.stalePlanned(shown, setOf(5L)))
	}

	/* finding B11 */
	@Test
	fun resumeIsTheKindThePauseInterrupted() {
		val travel = listOf(seg(1, SegmentKind.WORK, 0, 10), seg(1, SegmentKind.TRAVEL, 10, 20), seg(1, SegmentKind.PAUSE, 20, null))
		val back = resumeAction(entry(1, SegmentKind.PAUSE), travel)
		assertEquals(QuickAction.TRAVEL, back)
		assertEquals(R.string.cmd_resume, commandLabel(QuickAction.TRAVEL, back))
		assertEquals(R.string.cmd_work, commandLabel(QuickAction.WORK, back))
		assertEquals(QuickAction.WORK, resumeAction(entry(1, null), listOf(seg(1, SegmentKind.WORK, 0, 10))))
		assertNull(resumeAction(entry(1, SegmentKind.WORK), travel))
		assertEquals(R.string.cmd_travel, commandLabel(QuickAction.TRAVEL, null))
	}

	/* finding B24: an edit of the suspended one put it on the widget in place of the one running */
	@Test
	fun theWidgetShowsWhatRuns() {
		val running = entry(1, SegmentKind.WORK, updated = 10)
		val suspended = entry(2, null, updated = 99)
		val paused = entry(3, SegmentKind.PAUSE, updated = 50)
		val segs = listOf(seg(1, SegmentKind.WORK, 30, null), seg(2, SegmentKind.WORK, 0, 90), seg(3, SegmentKind.WORK, 5, 20), seg(3, SegmentKind.PAUSE, 20, null))
		assertEquals(1L, mostRecent(listOf(suspended, paused, running), segs)?.id)
		assertEquals(2L, mostRecent(listOf(suspended), segs)?.id)
		assertNull(mostRecent(emptyList(), segs))
	}
}
