/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.data.db

import java.sql.Connection
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/* Queries of the DAOs run on sqlite-jdbc against the exported schema, as Room would run them. */
class DaoSqlTest {
	private val c: Connection = JdbcSql.create(ActivityTrackDatabase.VERSION)
	private val sql = JdbcSql(c)

	@AfterTest
	fun close() = c.close()

	private fun entry(id: Long, uid: String, status: String = "CLOSED", key: String? = null, company: Long = 1, kind: String = "ACTIVITY", created: Long = 0) =
		sql.exec(
			"INSERT INTO time_entry (id, uid, company_id, client_id, status, kind, external_key, zone_id, unanswered_reminders, created_utc_ms, updated_utc_ms) " +
				"VALUES (?, ?, ?, NULL, ?, ?, ?, 'UTC', 0, ?, 0)",
			id, uid, company, status, kind, key, created,
		)

	private fun uuidRef(entryId: Long, value: String) =
		sql.exec("INSERT INTO external_ref (entry_id, kind, value, uid) VALUES (?, 'UUID', ?, ?)", entryId, value, "ref-$entryId-$value")

	private fun ids(query: String, vararg args: Any?) = sql.rows(query, *args).map { it[0] as Long }

	private fun companies() {
		sql.exec("INSERT INTO company (id, name, archived, uid) VALUES (1, 'Acme', 0, 'c1'), (2, 'Other', 0, 'c2')")
	}

	private fun segment(entryId: Long, start: Long, planned: Boolean = false) =
		sql.exec(
			"INSERT INTO segment (entry_id, kind, start_utc_ms, end_utc_ms, zone_id, source, uid, planned) VALUES (?, 'WORK', ?, ?, 'UTC', 'MANUAL', ?, ?)",
			entryId, start, start + 60_000, "s-$entryId-$start", if (planned) 1 else 0,
		)

	/* the day-start prompt: work is a real segment starting that day, not an activity created that day */
	@Test
	fun workStartsAreRealSegmentStarts() {
		companies()
		val day = 86_400_000L
		/* created on day 0, worked on day 1 ("Passata" typed later, or a to-do started the next day) */
		entry(1, "a", created = 10)
		segment(1, day + 100)
		/* a to-do ticked off on day 0, created then: no segment */
		entry(2, "b", created = 20)
		/* a TODO with a planned segment on day 0 */
		entry(3, "c", status = "TODO", created = 30)
		segment(3, 300, planned = true)
		/* deleted, worked on day 0 */
		entry(4, "d", created = 40)
		segment(4, 400)
		sql.exec("UPDATE time_entry SET deleted_utc_ms = 1 WHERE id = 4")
		assertEquals(emptyList(), ids(WORK_STARTS_BETWEEN, 0L, day))
		assertEquals(listOf(day + 100), ids(WORK_STARTS_BETWEEN, day, 2 * day))
	}

	/* a migrated to-do's entries point at it with a UUID reference only: they are sent, with @activity */
	@Test
	fun entriesOfAnImportedActivityByUuidAreSentAndFindIt() {
		companies()
		/* the to-do, still open, its own TODO activity (ACTIVITY-MODEL.md 6, step 3) */
		entry(1, "todo-1", status = "TODO", key = "T-1")
		/* two closed entries of it, and an unrelated one */
		entry(2, "e-2")
		uuidRef(2, "todo-1")
		entry(3, "e-3", created = 5)
		uuidRef(3, "todo-1")
		entry(4, "e-4")
		/* a UUID reference to an activity that was not imported */
		entry(5, "e-5")
		uuidRef(5, "e-4")
		/* the same in another company */
		entry(6, "todo-6", status = "TODO", key = "T-6", company = 2)
		entry(7, "e-7")
		uuidRef(7, "todo-6")
		assertEquals(listOf(2L, 3L), ids(ENTRIES_TO_SEND, 1L, "plugin"))
		assertEquals(listOf(1L), ids(LINKED_ACTIVITY, 2L, 1L))
		assertEquals(listOf(1L), ids(LINKED_ACTIVITY, 3L, 1L))
		assertEquals(emptyList(), ids(LINKED_ACTIVITY, 5L, 1L))
		assertEquals(emptyList(), ids(LINKED_ACTIVITY, 7L, 1L))
	}

	/* the closed activities the Home checks whatever their age: never a complete one of a company without a management system */
	@Test
	fun maybeIncompleteActivities() {
		companies()
		sql.exec("UPDATE company SET connector_id = 'x' WHERE id = 2")
		sql.exec("INSERT INTO client (id, company_id, name, archived, uid) VALUES (1, 1, 'Rossi', 0, 'k1')")
		fun closed(id: Long, client: Boolean, kind: String = "WORK", company: Long = 1) {
			entry(id, "u$id", company = company)
			segment(id, id * 1000)
			sql.exec("UPDATE segment SET kind = ? WHERE entry_id = ?", kind, id)
			if (client)
				sql.exec("UPDATE time_entry SET client_id = 1 WHERE id = ?", id)
		}
		/* complete; no client; only a travel; of a company with a plugin; no client but marked complete; deleted */
		closed(1, true)
		closed(2, false)
		closed(3, true, "TRAVEL")
		closed(4, true, company = 2)
		closed(5, false)
		sql.exec("UPDATE time_entry SET completed_utc_ms = 1 WHERE id = 5")
		closed(6, false)
		sql.exec("UPDATE time_entry SET deleted_utc_ms = 1 WHERE id = 6")
		/* a ticked task, and one still to do */
		entry(7, "u7")
		entry(8, "u8", status = "TODO")
		assertEquals(listOf(2L, 3L, 4L), ids("SELECT id FROM time_entry WHERE $MAYBE_INCOMPLETE ORDER BY id"))
	}
}
