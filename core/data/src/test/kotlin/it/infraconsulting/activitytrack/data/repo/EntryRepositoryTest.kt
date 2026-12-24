/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.data.repo

import it.infraconsulting.activitytrack.data.db.ActivityTrackDatabase
import it.infraconsulting.activitytrack.data.db.ClientEntity
import it.infraconsulting.activitytrack.data.db.ClientSiteEntity
import it.infraconsulting.activitytrack.data.db.CompanyEntity
import it.infraconsulting.activitytrack.data.db.RoomJvm
import it.infraconsulting.activitytrack.data.interchange.ExportFilter
import it.infraconsulting.activitytrack.data.interchange.Exporter
import it.infraconsulting.activitytrack.data.interchange.Importer
import it.infraconsulting.activitytrack.data.repo.ValidationException.Reason
import it.infraconsulting.activitytrack.domain.activity.AbsenceKind
import it.infraconsulting.activitytrack.domain.activity.ActivityStatus
import it.infraconsulting.activitytrack.domain.interchange.Interchange
import it.infraconsulting.activitytrack.domain.interchange.XClient
import it.infraconsulting.activitytrack.domain.interchange.XCompany
import it.infraconsulting.activitytrack.domain.interchange.XEntry
import it.infraconsulting.activitytrack.domain.interchange.XSegment
import it.infraconsulting.activitytrack.domain.model.QuickAction
import it.infraconsulting.activitytrack.domain.model.SegmentKind
import it.infraconsulting.activitytrack.domain.model.SegmentKind.TRAVEL
import it.infraconsulting.activitytrack.domain.model.SegmentKind.WORK
import it.infraconsulting.activitytrack.domain.start.KnownSite
import it.infraconsulting.activitytrack.data.storage.DatabaseBackup
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

/* The repositories on the app's own Room database, without a phone (RoomJvm); the rest is in androidTest's RepositoryTest. */
class EntryRepositoryTest {
	private class TestClock(var now: Instant) : Clock() {
		override fun getZone(): ZoneId = ZoneOffset.UTC
		override fun withZone(zone: ZoneId?): Clock = this
		override fun instant(): Instant = now
	}

	private lateinit var db: ActivityTrackDatabase
	private val clock = TestClock(Instant.parse("2026-10-14T10:00:00Z"))
	private lateinit var master: MasterDataRepository
	private lateinit var entries: EntryRepository
	private var concurrent = true
	private var rules = TimeRules(editableTimes = true)
	private var acme = 0L
	private var client = 0L

	@BeforeTest
	fun setUp() = runBlocking<Unit> {
		db = RoomJvm.open()
		master = MasterDataRepository(db)
		entries = EntryRepository(db, clock, concurrent = { concurrent }, times = { rules })
		acme = master.saveCompany(CompanyEntity(name = "Acme"))
		client = master.saveClient(ClientEntity(companyId = acme, name = "Bank"))
	}

	@AfterTest
	fun close() = db.close()

	private fun at(hhmm: String, day: Int = 14): Long = Instant.parse("2026-10-${day}T$hhmm:00Z").toEpochMilli()

	private fun now(hhmm: String, day: Int = 14) {
		clock.now = Instant.ofEpochMilli(at(hhmm, day))
	}

	/* "WORK 10:00-10:05", an open end as "WORK 10:00-" */
	private suspend fun segments(id: Long): List<String> = db.entryDao().segments(id).map { s ->
		fun t(ms: Long?) = ms?.let { Instant.ofEpochMilli(it).toString().substring(11, 16) }.orEmpty()
		"${s.kind} ${t(s.startUtcMs)}-${t(s.endUtcMs)}"
	}

	private suspend fun work(activity: String = "x", at: Long? = null) = entries.start(StartRequest(WORK, client, activity = activity, startUtcMs = at))

	private suspend fun todo(vararg planned: SegmentInput, day: Int? = 14, startMin: Int? = null) = entries.saveTodo(
		null,
		TodoRequest(
			companyId = acme, clientId = client, activity = "todo",
			planEpochDay = day?.let { LocalDate.of(2026, 10, it).toEpochDay() }, planStartMin = startMin, planned = planned.toList(),
		),
	)

	private fun reason(block: suspend () -> Unit): Reason = assertFailsWith<ValidationException> { runBlocking { block() } }.reason

	/* ---------------------------------------------------------------- ends ahead of now, rounded starts (4.1, 4.2) */

	/* rounded times: 10:00-10:05 is stored as ending 10:15; the next activity, started 10:06, starts 10:00 */
	@Test
	fun aRoundedStartNeverDeletesTheWorkJustDone() = runBlocking<Unit> {
		rules = TimeRules(editableTimes = true, roundStoredTimes = true)
		val a = work()
		now("10:05")
		entries.stop(a)
		assertEquals(listOf("WORK 10:00-10:15"), segments(a))
		now("10:06")
		val b = work("y")
		assertEquals(listOf("WORK 10:00-10:06"), segments(a))
		assertEquals(listOf("WORK 10:00-"), segments(b))
	}

	/* the same on one activity: the reopen starts now, its own segment before it stays */
	@Test
	fun aRoundedReopenKeepsTheSegmentBefore() = runBlocking<Unit> {
		rules = TimeRules(editableTimes = true, roundStoredTimes = true)
		val a = work()
		now("10:04")
		entries.stop(a)
		entries.reopen(a, TRAVEL)
		assertEquals(listOf("WORK 10:00-10:04", "TRAVEL 10:04-"), segments(a))
	}

	/* a time chosen at the start of a segment that goes on after now would take its place: refused; a detected one is clamped */
	@Test
	fun aChosenReopenAtTheStartOfABegunSegmentIsRefused() = runBlocking<Unit> {
		val a = work()
		now("10:30")
		entries.stop(a, at("11:00"))
		assertEquals(Reason.BEFORE_SEGMENT, reason { entries.reopen(a, TRAVEL, at("10:00")) })
		entries.quick(a, QuickAction.TRAVEL, at("09:50"))
		assertEquals(listOf("WORK 10:00-10:30", "TRAVEL 10:30-"), segments(a))
	}

	/* one activity at a time: the rounded start of the new one lies before the other's, which ends now, not where it began */
	@Test
	fun aRoundedStartSuspendsTheOtherNow() = runBlocking<Unit> {
		concurrent = false
		val a = entries.start(StartRequest(WORK, client, startUtcMs = at("10:00")))
		now("10:02")
		entries.switchTo(a, TRAVEL)
		rules = TimeRules(editableTimes = true, roundStoredTimes = true)
		now("10:09")
		work("y")
		assertEquals(listOf("WORK 10:00-10:02", "TRAVEL 10:02-10:09"), segments(a))
	}

	/* 4.1 speaks of start, reopen and resume: a switch leaves the end ahead of another activity alone */
	@Test
	fun aSwitchDoesNotPullBackOtherActivities() = runBlocking<Unit> {
		val b = work("other", at("09:00"))
		val a = work("done", at("09:30"))
		entries.stop(a, at("11:00"))
		entries.switchTo(b, SegmentKind.PAUSE)
		now("10:10")
		entries.switchTo(b, WORK)
		entries.travelBack(b)
		entries.switchTo(b, WORK)
		entries.travelFromWork(b, workDone = false)
		assertEquals(listOf("WORK 09:30-11:00"), segments(a))
	}

	/* the activities stopped or suspended for a start in the past end there, not now */
	@Test
	fun othersEndAtTheChosenStart() = runBlocking<Unit> {
		val a = work("a", at("08:00"))
		val b = work("b", at("08:30"))
		val late = work("late", at("09:45"))
		entries.start(
			StartRequest(WORK, client, startUtcMs = at("09:30")),
			mapOf(a to OnRunning.STOP, b to OnRunning.SUSPEND, late to OnRunning.STOP),
		)
		assertEquals(listOf("WORK 08:00-09:30"), segments(a))
		assertEquals(listOf("WORK 08:30-09:30"), segments(b))
		/* began after it: it ends now */
		assertEquals(listOf("WORK 09:45-10:00"), segments(late))
	}

	/* ---------------------------------------------------------------- to-dos */

	@Test
	fun plannedSegmentsFollowThePlan() = runBlocking<Unit> {
		val id = todo(SegmentInput(TRAVEL, at("12:00"), at("12:30")), SegmentInput(WORK, at("12:30"), at("14:00")), startMin = 12 * 60)
		val undo = entries.undoable(id) { entries.postpone(id, 30) }
		assertEquals(listOf("TRAVEL 12:30-13:00", "WORK 13:00-14:30"), segments(id))
		/* "Annulla" */
		undo()
		assertEquals(listOf("TRAVEL 12:00-12:30", "WORK 12:30-14:00"), segments(id))
		entries.replan(listOf(id), LocalDate.of(2026, 10, 16))
		assertEquals(at("12:00", 16), db.entryDao().segments(id).first().startUtcMs)
	}

	/* "Annulla" takes back its own change only, and nothing when that was changed again */
	@Test
	fun undoKeepsWhatChangedSince() = runBlocking<Unit> {
		val id = todo(SegmentInput(WORK, at("12:00"), at("14:00")), startMin = 12 * 60)
		var undo = entries.undoable(id) { entries.delete(id) }
		db.entryDao().updateEntry(entries.find(id)!!.copy(notes = "from the web", priority = 3))
		undo()
		assertEquals(listOf(null, "from the web", 3), entries.find(id)!!.let { listOf(it.deletedUtcMs, it.notes, it.priority) })
		undo = entries.undoable(id) { entries.clearPlan(id) }
		undo()
		assertEquals(12 * 60, entries.find(id)!!.planStartMin)
		undo = entries.undoable(id) { entries.postpone(id, 30) }
		entries.postpone(id, 60)
		assertEquals(Reason.NOT_ALLOWED, assertFailsWith<ValidationException> { undo() }.reason)
		assertEquals(13 * 60 + 30, entries.find(id)!!.planStartMin)
		undo = entries.undoable(id) { entries.postpone(id, 30) }
		entries.startTodo(id, WORK)
		assertEquals(Reason.NOT_ALLOWED, assertFailsWith<ValidationException> { undo() }.reason)
	}

	/* saving a to-do keeps its planned segments the same records, with the km the form does not show */
	@Test
	fun savedTodoKeepsItsPlannedSegments() = runBlocking<Unit> {
		val travel = SegmentInput(TRAVEL, at("12:00"), at("12:30"), 18.5)
		val work = SegmentInput(WORK, at("12:30"), at("14:00"))
		val id = todo(travel, work)
		val before = db.entryDao().segments(id)
		assertEquals(18.5, before.first().kmDeclared)
		suspend fun save(vararg s: SegmentInput) = entries.saveTodo(id, TodoRequest(companyId = acme, clientId = client, activity = "t", planned = s.toList()))
		save(travel.copy(kmDeclared = null), work)
		assertEquals(before, db.entryDao().segments(id))
		/* one longer, one more, one less */
		save(travel.copy(kmDeclared = null), work.copy(endUtcMs = at("15:00")), SegmentInput(TRAVEL, at("15:00"), at("15:30")))
		val now = db.entryDao().segments(id)
		assertEquals(before.map { it.uid }, now.take(2).map { it.uid })
		assertEquals(listOf("TRAVEL 12:00-12:30", "WORK 12:30-15:00", "TRAVEL 15:00-15:30"), segments(id))
		assertEquals(listOf(18.5, null, null), now.map { it.kmDeclared })
		save(work)
		assertEquals(listOf(before[1]), db.entryDao().segments(id))
	}

	/* a segment shorter than the minimum: its km can be edited, its times not made short */
	@Test
	fun shortSegmentTakesItsKm() = runBlocking<Unit> {
		val id = entries.start(StartRequest(TRAVEL, client, startUtcMs = at("09:00")))
		entries.stop(id, at("09:30"))
		val s = db.entryDao().segments(id).single().copy(endUtcMs = at("09:00") + 20_000)
		db.entryDao().updateSegment(s)
		entries.updateSegment(s.id, s.startUtcMs, s.endUtcMs!!, 3.0)
		assertEquals(3.0, db.entryDao().segments(id).single().kmDeclared)
		assertEquals(Reason.TOO_SHORT, assertFailsWith<ValidationException> { entries.updateSegment(s.id, s.startUtcMs, s.endUtcMs!! + 5_000) }.reason)
	}

	/* a start by mistake, discarded: the plan comes back with its segments, as new records (their old uids are deleted on the server) */
	@Test
	fun discardedStartGivesThePlanBack() = runBlocking<Unit> {
		val id = todo(SegmentInput(WORK, at("12:30"), at("14:00")))
		val uid = db.entryDao().segments(id).single().uid
		entries.startTodo(id, WORK)
		clock.now = clock.now.plusSeconds(20)
		entries.discard(id)
		val back = db.entryDao().segments(id).single()
		assertEquals(ActivityStatus.TODO, entries.find(id)?.status)
		assertEquals(listOf("WORK 12:30-14:00"), segments(id))
		assertEquals(true, back.planned)
		assertEquals(false, back.uid == uid)
		/* once: a later start and discard of the edited plan does not bring this one back */
		entries.deleteSegment(back.id)
		entries.startTodo(id, WORK)
		entries.discard(id)
		assertEquals(emptyList(), segments(id))
	}

	/* issue #199: a policy that hides the client cannot ask for it */
	@Test
	fun noClientIsAskedWhenThePolicyHidesIt() = runBlocking<Unit> {
		assertEquals(Reason.CLIENT_REQUIRED, reason { entries.start(StartRequest(WORK, null, companyId = acme)) })
		val repo = EntryRepository(db, clock, times = { rules }, clientRequired = { false })
		assertEquals(acme, repo.find(repo.start(StartRequest(WORK, null, companyId = acme)))?.companyId)
		repo.createPast(PastRequest(EntryDetails(acme, null, null, "x", null, null, null), listOf(SegmentInput(WORK, at("08:00"), at("09:00")))))
		val todo = repo.saveTodo(null, TodoRequest(companyId = acme, clientId = null, activity = "t"))
		repo.start(StartRequest(WORK, null, todoId = todo))
		assertEquals(ActivityStatus.RUNNING, repo.find(todo)?.status)
	}

	/* ---------------------------------------------------------------- what the start proposes */

	@Test
	fun proposalsIgnoreDeletedTodosAndAbsences() = runBlocking<Unit> {
		val other = master.saveCompany(CompanyEntity(name = "Other"))
		val done = work("real")
		entries.stop(done)
		now("10:05")
		val gone = work("deleted")
		entries.delete(gone)
		now("10:06")
		todo()
		now("10:07")
		entries.createAbsence(AbsenceRequest(absenceKind = AbsenceKind.LEAVE, fromEpochDay = LocalDate.of(2026, 10, 14).toEpochDay(), companyId = other))
		assertEquals("real", entries.lastActivity(client))
		assertEquals("real", entries.clientDefaults(client)?.activity)
		assertEquals(acme, entries.startProposal(emptyList()).companyId)
	}

	@Test
	fun sitesOfClientsWithoutACompanyAreKnown() = runBlocking<Unit> {
		val own = master.saveClient(ClientEntity(companyId = null, name = "Own"))
		db.masterDataDao().insertClientSite(ClientSiteEntity(clientId = own, label = "Site", lat = 45.0, lon = 11.0, radiusM = 100))
		assertEquals(listOf(own), master.knownSites().filterIsInstance<KnownSite.Client>().map { it.clientId })
	}

	/* ---------------------------------------------------------------- interchange */

	private fun entry(key: String, start: String, end: String, clientKey: String? = null) = XEntry(
		key = key, clientKey = clientKey, activity = key, status = "CLOSED", zone = "UTC",
		segments = listOf(XSegment("WORK", "2026-10-14T$start:00Z", "2026-10-14T$end:00Z", "MANUAL")),
	)

	@Test
	fun aSegmentEndingBeforeItsStartSkipsOnlyItsEntry() = runBlocking<Unit> {
		val r = Importer(db, clock).import(Interchange(entries = listOf(entry("bad", "09:00", "08:00"), entry("good", "09:00", "10:00"))))
		assertEquals(listOf("bad"), r.skipped.map { it.key })
		assertEquals(1, r.inserted["entries"])
	}

	/* a client of no company and one of a company with the same name: an activity without a company means the first */
	@Test
	fun aClientWithoutACompanyIsFoundByItsKey() = runBlocking<Unit> {
		val r = Importer(db, clock).import(
			Interchange(
				companies = listOf(XCompany("Acme", "Acme")), clients = listOf(XClient("Bank", null, "Bank")),
				entries = listOf(entry("e", "09:00", "10:00", clientKey = "Bank")),
			),
		)
		assertEquals(emptyList(), r.skipped)
		assertNull(db.interchangeDao().allEntries().single().companyId)
	}

	@Test
	fun aPeriodExportsTheTasksTickedInIt() = runBlocking<Unit> {
		val inside = todo(day = null)
		entries.tick(inside)
		now("10:00", 20)
		val after = todo(day = null)
		entries.tick(after)
		val day = LocalDate.of(2026, 10, 14)
		val out = Exporter(db).build(ExportFilter(from = day, to = day, zone = ZoneOffset.UTC), "t", clock.now)
		assertEquals(listOf(entries.find(inside)!!.uid), out.entries.map { it.key })
	}

	/* ---------------------------------------------------------------- policy, restore */

	/* a cold start: [current] is still the app as shipped, what is enforced reads the stored policy */
	@Test
	fun thePolicyHoldsBeforeItsFlowLoads() = runBlocking<Unit> {
		val idle = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job().apply { cancel() })
		val policies = PolicyRepository(db, clock, idle)
		val text = """{ "format": "activitytrack-policy", "schema": 1, "id": "p" }"""
		val policy = (it.infraconsulting.activitytrack.domain.policy.PolicyParser.parse(text) as it.infraconsulting.activitytrack.domain.policy.PolicyResult.Valid).policy
		policies.recordApplied(policy, text, "f", null)
		assertEquals("", policies.current.value.id)
		assertEquals("p", policies.loaded().id)
	}

	/* a restore that cannot be copied leaves the old database, its WAL too, as it was */
	@Test
	fun aFailedRestoreKeepsTheOldDatabase() {
		val dir = kotlin.io.path.createTempDirectory("swap").toFile()
		try {
			val file = java.io.File(dir, "app.db").apply { writeText("old") }
			val wal = java.io.File(dir, "app.db-wal").apply { writeText("wal") }
			val backup = DatabaseBackup(db, dir)
			assertFailsWith<java.io.IOException> { backup.swapIn(file, DatabaseBackup.Staged(java.io.File(dir, "missing"), 1, "", "")) }
			assertEquals("old" to true, file.readText() to wal.exists())
			backup.swapIn(file, DatabaseBackup.Staged(java.io.File(dir, "new").apply { writeText("new") }, 1, "", ""))
			assertEquals("new" to false, file.readText() to wal.exists())
			assertEquals(listOf("app.db"), dir.list()!!.toList())
		} finally {
			dir.deleteRecursively()
		}
	}
}
