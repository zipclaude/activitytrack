/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.ui.entry

import it.infraconsulting.activitytrack.data.db.TimeEntryEntity
import it.infraconsulting.activitytrack.data.repo.EntryDetails
import it.infraconsulting.activitytrack.data.repo.SegmentInput
import it.infraconsulting.activitytrack.domain.activity.ActivityStatus
import it.infraconsulting.activitytrack.domain.model.LocationKind
import it.infraconsulting.activitytrack.domain.model.SegmentKind
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/* A form saves only what the user changed since it opened (issue #199). */
class FormMergeTest {
	private val stored = TimeEntryEntity(
		id = 1, uid = "u", companyId = 1, clientId = 10, roleId = 5, activity = "Server", notes = "a", locality = "Trento", locationKind = LocationKind.CLIENT,
		contactId = 7, status = ActivityStatus.TODO, zoneId = "UTC", createdUtcMs = 0, updatedUtcMs = 0,
		planEpochDay = 20_000, planStartMin = 540, durationMin = 60, dueEpochDay = 20_001, dueTimeMin = 1080, priority = 2,
	)

	private fun form(e: TimeEntryEntity) = EntryDetails(e.companyId, e.clientId, e.roleId, e.activity.orEmpty(), e.locality.orEmpty(), e.locationKind, e.notes.orEmpty(), e.contactId)

	@Test
	fun untouchedFieldsKeepTheNewerValues() {
		val now = stored.copy(activity = "Server room", roleId = 6, notes = "from the web", locality = "Rovereto", locationKind = LocationKind.COMPANY)
		assertEquals(form(now), mergedDetails(stored, form(stored), now))
		assertEquals(form(now).copy(notes = "mine"), mergedDetails(stored, form(stored).copy(notes = "mine"), now))
		/* cleared on purpose is a change */
		assertEquals("", mergedDetails(stored, form(stored).copy(notes = ""), now).notes)
	}

	@Test
	fun clientCompanyAndContactGoTogether() {
		val now = stored.copy(companyId = 2, clientId = 20, contactId = 8)
		assertEquals(form(now), mergedDetails(stored, form(stored), now))
		/* a contact of the old client does not follow the new one */
		assertEquals(8, mergedDetails(stored, form(stored).copy(contactId = 9), now).contactId)
		val typed = form(stored).copy(companyId = 3, clientId = 30, contactId = null)
		assertEquals(typed, mergedDetails(stored, typed, now))
	}

	@Test
	fun aProposedPlaceDoesNotReplaceAStoredOne() {
		val opened = stored.copy(locality = null, locationKind = null)
		val proposal = PlaceProposal("Trento", LocationKind.CLIENT)
		val typed = form(opened).copy(locality = "Trento", locationKind = LocationKind.CLIENT)
		assertEquals("Trento", mergedDetails(opened, typed, opened, proposal).locality)
		val now = opened.copy(locality = "Rovereto", locationKind = LocationKind.COMPANY)
		val merged = mergedDetails(opened, typed, now, proposal)
		assertEquals("Rovereto" to LocationKind.COMPANY, merged.locality to merged.locationKind)
		assertEquals("Trento", mergedDetails(opened, typed, now).locality)
	}

	@Test
	fun thePlanAndTheDeadlineAreEachOneField() {
		val opened = stored.todoFields()
		val now = opened.copy(planEpochDay = 20_005, planStartMin = 600, dueTimeMin = 720, priority = 4)
		assertEquals(now, mergedTodoFields(opened, opened, now))
		val moved = mergedTodoFields(opened, opened.copy(planStartMin = 480), now)
		assertEquals(listOf<Any?>(20_000L, 480, 60, 20_001L, 720, 4), listOf<Any?>(moved.planEpochDay, moved.planStartMin, moved.durationMin, moved.dueEpochDay, moved.dueTimeMin, moved.priority))
	}

	@Test
	fun aTodoKeepsWhatTheDialogCannotShow() {
		val seg = SegmentInput(SegmentKind.WORK, 1_000, 61_500, null)
		val now = todoRequestOf(stored.copy(planStartMin = 1380, durationMin = 120, roleId = 9), emptyList()).copy(planned = listOf(seg))
		/* a block past midnight shows as ending at 24:00, the segment without its seconds */
		val opened = now.copy(durationMin = 60, planned = listOf(seg.copy(startUtcMs = 0, endUtcMs = 60_000)))
		val merged = mergedTodo(opened, opened.copy(activity = "New title", roleId = 5), now)
		assertEquals(now.copy(activity = "New title"), merged)
	}

	@Test
	fun thePluginFieldsMergeKeyByKey() {
		assertEquals("""{"a":"2","b":"9"}""", mergedJson("""{"a":"1","b":"1"}""", """{"a":"1","b":"9"}""", """{"a":"2","b":"1"}"""))
		/* removed by the user, added elsewhere */
		assertEquals("""{"c":"3"}""", mergedJson("""{"a":"1"}""", "{}", """{"a":"1","c":"3"}"""))
		/* a default the form filled in */
		assertEquals("""{"a":"2"}""", mergedJson(null, """{"a":"def"}""", """{"a":"2"}""", setOf("a")))
		assertEquals("""{"a":"def"}""", mergedJson(null, """{"a":"def"}""", null, setOf("a")))
		assertNull(mergedJson(null, "{}", null))
		assertNull(mergedJson("""{"a":"1"}""", null, """{"a":"1"}"""))
	}

	/* finding B15: with the time cleared the length left behind made Salva fail */
	@Test
	fun fieldsNotShownAreNotSaved() {
		val day = LocalDate.of(2026, 12, 24).toEpochDay()
		assertEquals(TypedTodo.Read(TodoFields(day, null, null, null, null, 0)), typedTodo("2026-12-24", "", "60", "", "18:00", 0))
		assertEquals(TypedTodo.Read(TodoFields(day, 540, 60, day, 1080, 3)), typedTodo("2026-12-24", "9:00", " 60 ", "2026-12-24", "18:00", 3))
		assertEquals(TypedTodo.Read(TodoFields(null, null, null, null, null, 0)), typedTodo("", "", "x", "", "x", 0))
		assertEquals(TypedTodo.BadLength, typedTodo("2026-12-24", "9:00", "x", "", "", 0))
		assertEquals(TypedTodo.BadTime, typedTodo("2026-12-24", "24:00", "", "", "", 0))
		assertEquals(TypedTodo.BadDate, typedTodo("24/12", "", "", "", "", 0))
	}
}
