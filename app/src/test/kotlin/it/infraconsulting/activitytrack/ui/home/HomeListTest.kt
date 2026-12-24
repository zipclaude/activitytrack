/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.ui.home

import it.infraconsulting.activitytrack.data.db.CompanyEntity
import it.infraconsulting.activitytrack.data.db.SegmentEntity
import it.infraconsulting.activitytrack.data.db.TimeEntryEntity
import it.infraconsulting.activitytrack.domain.activity.AbsenceKind
import it.infraconsulting.activitytrack.domain.activity.ActivityKind
import it.infraconsulting.activitytrack.domain.activity.ActivityStatus
import it.infraconsulting.activitytrack.domain.activity.DisplayState
import it.infraconsulting.activitytrack.domain.model.SegmentKind
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/* The one Home list (owner, 2026-10-27; 1.0): groups, state filter, window; and the running buttons. */
class HomeListTest {
	private val zone = ZoneId.systemDefault()
	private val day = LocalDate.of(2026, 10, 27)
	private val now = day.atTime(12, 0).atZone(zone).toInstant()

	private fun at(d: LocalDate, h: Int) = d.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

	private fun row(id: Long, status: ActivityStatus, kind: ActivityKind = ActivityKind.ACTIVITY, mode: SegmentKind? = null, clientId: Long? = null) =
		TimeEntryEntity(
			id = id, uid = null, companyId = null, clientId = clientId, status = status, mode = mode, zoneId = zone.id,
			createdUtcMs = 0, updatedUtcMs = 0, kind = kind,
			absenceKind = AbsenceKind.ABSENCE.takeIf { kind == ActivityKind.ABSENCE },
		)

	private fun seg(entry: Long, kind: SegmentKind, from: Long, to: Long?) =
		SegmentEntity(entryId = entry, kind = kind, startUtcMs = from, endUtcMs = to, zoneId = zone.id)

	private fun todo(id: Long, planDay: LocalDate? = null, start: Int? = null, priority: Int = 0) =
		EntryCard(row(id, ActivityStatus.TODO).copy(planEpochDay = planDay?.toEpochDay(), planStartMin = start, priority = priority), null, null, emptyList())

	/* closed with a work segment ending at [end]; complete with a client, incomplete without */
	private fun closed(id: Long, end: Long, complete: Boolean) = EntryCard(
		row(id, ActivityStatus.CLOSED, clientId = 1L.takeIf { complete }), null, null,
		listOf(seg(id, SegmentKind.WORK, end - 3_600_000, end)), endUtcMs = end,
	)

	private fun absence(id: Long, from: LocalDate, to: LocalDate) = EntryCard(
		row(id, ActivityStatus.CLOSED, ActivityKind.ABSENCE), null, null,
		listOf(seg(id, SegmentKind.ABSENCE, at(from, 9), at(to, 18))),
	)

	private fun keys(sections: List<Pair<HomeSection, List<HomeItem>>>) = sections.associate { (s, l) -> s to l.map { it.key } }

	private fun sections(
		todos: List<EntryCard> = emptyList(), closed: List<EntryCard> = emptyList(), absences: List<EntryCard> = emptyList(),
		show: Set<HomeShow> = HomeShow.entries.toSet(), tag: String? = null, window: Int = 168,
	) = homeSections(todos, closed, absences, show, null, tag, window, 6 * 60, now, zone)

	/* issue #178: a closed activity with a client and work but an empty required plugin field is incomplete, not done */
	@Test
	fun aMissingRequiredFieldMakesItIncomplete() {
		val end = at(day, 9)
		val all = sections(
			closed = listOf(
				closed(30, end, complete = true).copy(missingRequired = true),
				closed(31, end - 60_000, complete = true),
			),
		)
		assertEquals(listOf("entry-30"), keys(all)[HomeSection.INCOMPLETE])
		assertEquals(listOf("entry-31"), keys(all)[HomeSection.TODAY])
		assertEquals(DisplayState.INCOMPLETE, closed(30, end, complete = true).copy(missingRequired = true).displayed(now, zone).state)
		/* a ticked-off task (no real segment) is done whatever its fields */
		val ticked = EntryCard(row(32, ActivityStatus.CLOSED, clientId = 1L), null, null, emptyList(), missingRequired = true)
		assertEquals(DisplayState.DONE, ticked.displayed(now, zone).state)
	}

	@Test
	fun groupsInOrder() {
		val all = sections(
			todos = listOf(
				todo(1, day.minusDays(3), 9 * 60),	/* late */
				todo(2, day, 15 * 60),			/* today, later */
				todo(3, day.plusDays(1), 9 * 60),	/* tomorrow */
				todo(4),				/* no date */
			),
			closed = listOf(
				closed(10, at(day.minusDays(5), 10), complete = false),
				closed(11, at(day, 9), complete = true),
				closed(12, at(day.minusDays(1), 17), complete = true),
			),
			absences = listOf(absence(20, day, day)),
		)
		assertEquals(
			listOf(HomeSection.LATE, HomeSection.INCOMPLETE, HomeSection.TODAY, HomeSection.NEXT, HomeSection.NO_DATE, HomeSection.EARLIER),
			all.map { it.first },
		)
		/* today: the absence of the day, then the to-dos by time, then what was done, newest first */
		assertEquals(listOf("entry-20", "entry-2", "entry-11"), keys(all)[HomeSection.TODAY])
		assertEquals(listOf("entry-12"), keys(all)[HomeSection.EARLIER])
	}

	/* issue #195: "show all": the undated activities sit between the next days and the earlier ones (the done), not after them */
	@Test
	fun undatedActivitiesSitBetweenNextAndEarlier() {
		val all = sections(
			todos = listOf(todo(1, day.plusDays(2), 9 * 60), todo(2)),
			closed = listOf(closed(10, at(day.minusDays(2), 10), complete = true)),
			window = 0,
		)
		assertEquals(listOf(HomeSection.NEXT, HomeSection.NO_DATE, HomeSection.EARLIER), all.map { it.first })
		assertEquals(listOf("entry-2"), keys(all)[HomeSection.NO_DATE])
		/* the display order is the declaration order of the sections */
		assertEquals(
			listOf(HomeSection.LATE, HomeSection.INCOMPLETE, HomeSection.TODAY, HomeSection.NEXT, HomeSection.NO_DATE, HomeSection.EARLIER),
			HomeSection.entries,
		)
	}

	@Test
	fun rowsShowTheirDisplayedState() {
		val all = sections(
			todos = listOf(todo(1, day.minusDays(1), 9 * 60), todo(2, day, 15 * 60), todo(3)),
			closed = listOf(closed(10, at(day, 9), complete = false), closed(11, at(day, 8), complete = true)),
			absences = listOf(absence(20, day, day)),
		)
		val states = all.flatMap { it.second }.associate { it.card.entry.id to it.state }
		assertEquals(DisplayState.LATE, states[1])
		assertEquals(DisplayState.PLANNED, states[2])
		assertEquals(DisplayState.TODO, states[3])
		assertEquals(DisplayState.INCOMPLETE, states[10])
		assertEquals(DisplayState.DONE, states[11])
		assertEquals(DisplayState.ABSENCE, states[20])
	}

	@Test
	fun stateFilterLeavesTheOthers() {
		val c = listOf(closed(10, at(day, 9), complete = false), closed(11, at(day, 8), complete = true))
		val t = listOf(todo(2, day, 15 * 60))
		assertEquals(
			mapOf(HomeSection.INCOMPLETE to listOf("entry-10"), HomeSection.TODAY to listOf("entry-2")),
			keys(sections(t, c, show = setOf(HomeShow.TODO, HomeShow.MISSING), window = -1)),
		)
		assertEquals(mapOf(HomeSection.TODAY to listOf("entry-11")), keys(sections(t, c, show = setOf(HomeShow.DONE), window = -1)))
	}

	@Test
	fun windowCutsWhatIsAheadAndBehind() {
		val tomorrow = todo(3, day.plusDays(1), 9 * 60)
		assertEquals(emptyList(), sections(todos = listOf(tomorrow), window = -1))
		assertEquals(1, sections(todos = listOf(tomorrow), window = 24).size)
		/* a late one is always shown */
		assertEquals(1, sections(todos = listOf(todo(1, day.minusDays(30), 9 * 60)), window = -1).size)
		/* done yesterday: outside "today", inside the week */
		val done = closed(11, at(day.minusDays(1), 17), complete = true)
		assertEquals(emptyList(), sections(closed = listOf(done), window = -1))
		assertEquals(1, sections(closed = listOf(done), window = 168).size)
	}

	@Test
	fun aTagKeepsOnlyTheTaggedAndNoAbsences() {
		val tagged = closed(11, at(day, 9), complete = true).copy(tags = setOf("remoto"))
		val other = closed(12, at(day, 10), complete = true)
		val r = sections(todos = listOf(todo(1, day, 15 * 60)), closed = listOf(tagged, other), absences = listOf(absence(20, day, day)), tag = "remoto", window = -1)
		assertEquals(mapOf(HomeSection.TODAY to listOf("entry-11")), keys(r))
	}

	@Test
	fun noDateByPriority() {
		val r = sections(todos = listOf(todo(1, priority = 1), todo(2, priority = 5), todo(3, priority = 3)))
		assertEquals(listOf("entry-2", "entry-3", "entry-1"), keys(r)[HomeSection.NO_DATE])
	}

	/* the running buttons come from the state machine */
	private fun running(mode: SegmentKind?) = row(1, ActivityStatus.RUNNING, mode = mode)

	private val t0 = at(day, 9)

	@Test
	fun workOffersPauseTravelStop() {
		val e = running(SegmentKind.WORK)
		assertEquals(
			listOf(RunAction.Pause, RunAction.Go(SegmentKind.TRAVEL), RunAction.Stop),
			runActions(e, listOf(seg(1, SegmentKind.WORK, t0, null))),
		)
	}

	@Test
	fun travelOffersPauseWorkStop() {
		val e = running(SegmentKind.TRAVEL)
		assertEquals(
			listOf(RunAction.Pause, RunAction.Go(SegmentKind.WORK), RunAction.Stop),
			runActions(e, listOf(seg(1, SegmentKind.TRAVEL, t0, null))),
		)
	}

	@Test
	fun pauseOffersResumeInTheKindBeforeTravelLeftOfWorkThenStop() {
		/* issue #180: travel left of work, whichever is "Riprendi" */
		val e = running(SegmentKind.PAUSE)
		val afterWork = listOf(seg(1, SegmentKind.WORK, t0, t0 + 3_600_000), seg(1, SegmentKind.PAUSE, t0 + 3_600_000, null))
		assertEquals(listOf(RunAction.Go(SegmentKind.TRAVEL), RunAction.Go(SegmentKind.WORK, resume = true), RunAction.Stop), runActions(e, afterWork))
		val afterTravel = listOf(seg(1, SegmentKind.TRAVEL, t0, t0 + 3_600_000), seg(1, SegmentKind.PAUSE, t0 + 3_600_000, null))
		assertEquals(listOf(RunAction.Go(SegmentKind.TRAVEL, resume = true), RunAction.Go(SegmentKind.WORK), RunAction.Stop), runActions(e, afterTravel))
	}

	@Test
	fun suspendedOffersResumeTravelStop() {
		val e = running(null)
		val s = listOf(seg(1, SegmentKind.WORK, t0, t0 + 3_600_000))
		assertEquals(listOf(RunAction.Go(SegmentKind.TRAVEL), RunAction.Go(SegmentKind.WORK, resume = true), RunAction.Stop), runActions(e, s))
		/* no travel by policy (features.travel): the card offers none, as the detail */
		assertEquals(listOf(RunAction.Go(SegmentKind.WORK, resume = true), RunAction.Stop), runActions(e, s, travel = false))
	}

	@Test
	fun nothingForClosedOrDeleted() {
		assertEquals(emptyList(), runActions(row(1, ActivityStatus.CLOSED), emptyList()))
		assertEquals(emptyList(), runActions(running(SegmentKind.WORK).copy(deletedUtcMs = 1), emptyList()))
	}

	@Test
	fun anEndTypedAsATimeIsTheNearestInstant() {
		fun h(h: Int, m: Int = 0) = h * 60 + m
		/* 12:30 is half an hour ahead: today */
		assertEquals(day.atTime(12, 30).atZone(zone).toInstant(), closeAt(h(12, 30), now, zone))
		/* with the 24-hour limit (issue #179) 13:01 is today's, and so is 23:00, eleven hours ahead */
		assertEquals(day.atTime(13, 1).atZone(zone).toInstant(), closeAt(h(13, 1), now, zone))
		assertEquals(day.atTime(23, 0).atZone(zone).toInstant(), closeAt(h(23), now, zone))
		/* 23:00 is yesterday's at 00:30 */
		assertEquals(day.minusDays(1).atTime(23, 0).atZone(zone).toInstant(), closeAt(h(23), day.atTime(0, 30).atZone(zone).toInstant(), zone))
		assertEquals(day.atTime(9, 0).atZone(zone).toInstant(), closeAt(h(9), now, zone))
		/* at 23:50 "00:20" is half an hour ahead: tomorrow's (as the detail screen) */
		val late = day.atTime(23, 50).atZone(zone).toInstant()
		assertEquals(day.plusDays(1).atTime(0, 20).atZone(zone).toInstant(), closeAt(h(0, 20), late, zone))
	}

	@Test
	fun closedBoundaryFollowsTheCarryOver() {
		val night = day.atTime(3, 0).atZone(zone).toInstant()
		assertEquals(day.minusDays(1).atTime(6, 0).atZone(zone).toInstant(), closedBoundary(0, 6 * 60, night, zone))
		assertEquals(Instant.ofEpochSecond(night.epochSecond - 24 * 3600), closedBoundary(24, 6 * 60, night, zone))
	}

	@Test
	fun plannedSplitKeepsTheWidgetContract() {
		val dated = row(1, ActivityStatus.TODO).copy(planEpochDay = day.toEpochDay(), planStartMin = 15 * 60)
		val undated = row(2, ActivityStatus.TODO).copy(priority = 3)
		val s = plannedSplit(listOf(undated, dated), null, 24, now, zone)
		assertEquals(listOf(1L), s.dated.map { it.id })
		assertEquals(listOf(2L), s.noDate.map { it.id })
	}

	/* finding B30: a to-do planned with segments only was in no window and never in the widget */
	@Test
	fun plannedSegmentsAloneDateATodo() {
		val t = row(1, ActivityStatus.TODO)
		val planned = mapOf(1L to listOf(seg(1, SegmentKind.WORK, at(day, 16), at(day, 17)).copy(planned = true)))
		assertEquals(listOf(1L), plannedSplit(listOf(t), null, 24, now, zone, planned).dated.map { it.id })
		assertEquals(emptyList(), plannedSplit(listOf(t), null, 24, now, zone, planned).noDate)
		assertEquals(emptyList(), plannedSplit(listOf(t), null, 2, now, zone, planned).dated)
	}

	/* finding B26: the filter left on a company deleted since then hid everything */
	@Test
	fun aCompanyThatIsGoneFiltersNothing() {
		val companies = listOf(CompanyEntity(id = 1, name = "Acme"))
		assertEquals(1L, companyFilter(1, companies))
		assertNull(companyFilter(2, companies))
		assertNull(companyFilter(null, companies))
	}

	private fun running(id: Long, mode: SegmentKind?, company: Long) =
		EntryCard(row(id, ActivityStatus.RUNNING, mode = mode).copy(companyId = company), null, null, emptyList())

	/* finding B26: the panel said "nothing running" while an activity of another company ran */
	@Test
	fun theFilterNeverHidesAllThatRuns() {
		val all = listOf(running(1, SegmentKind.WORK, 1), running(2, null, 2))
		assertEquals(listOf(2L), runningShown(all, 2).map { it.entry.id })
		assertEquals(listOf(1L, 2L), runningShown(all, 3).map { it.entry.id })
		assertEquals(listOf(1L, 2L), runningShown(all, null).map { it.entry.id })
	}

	/* finding B25: with a suspended activity in the big card, Viaggio left the one at work running */
	@Test
	fun travelAsksAboutAnyActivityAtWork() {
		val suspended = running(1, null, 1)
		val first = running(2, SegmentKind.WORK, 1)
		val second = running(3, SegmentKind.WORK, 1)
		assertEquals(2L, workingOne(suspended, listOf(suspended, first, second))?.id)
		assertEquals(3L, workingOne(second, listOf(suspended, first, second))?.id)
		assertNull(workingOne(suspended, listOf(suspended, running(4, SegmentKind.TRAVEL, 1))))
	}
}
