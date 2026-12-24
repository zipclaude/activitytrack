/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.connect.plugin

import it.infraconsulting.activitytrack.ActivityTrackApp
import it.infraconsulting.activitytrack.data.db.ClientEntity
import it.infraconsulting.activitytrack.data.db.ContactEntity
import it.infraconsulting.activitytrack.data.db.ContactPhoneEntity
import it.infraconsulting.activitytrack.data.db.RemoteItemEntity
import it.infraconsulting.activitytrack.domain.plugin.ImportTarget
import it.infraconsulting.activitytrack.domain.plugin.ImportedRecord
import it.infraconsulting.activitytrack.domain.plugin.PluginImport
import it.infraconsulting.activitytrack.domain.plugin.PluginSession
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import it.infraconsulting.activitytrack.data.db.TimeEntryEntity
import it.infraconsulting.activitytrack.data.repo.remoteTick
import it.infraconsulting.activitytrack.domain.activity.ActivityStatus
import it.infraconsulting.activitytrack.domain.activity.Priority
import android.content.Context
import it.infraconsulting.activitytrack.R
import it.infraconsulting.activitytrack.domain.plugin.PluginUnsureException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import it.infraconsulting.activitytrack.data.db.EntryMaterialEntity
import it.infraconsulting.activitytrack.data.db.RemoteRecordEntity
import it.infraconsulting.activitytrack.domain.model.SegmentKind
import it.infraconsulting.activitytrack.domain.plugin.EntryFieldScope
import it.infraconsulting.activitytrack.domain.plugin.ExportAction
import it.infraconsulting.activitytrack.domain.plugin.ExportSegment
import it.infraconsulting.activitytrack.domain.plugin.PluginEnv
import it.infraconsulting.activitytrack.domain.plugin.PluginExport
import it.infraconsulting.activitytrack.domain.plugin.PluginHttpException
import it.infraconsulting.activitytrack.domain.plugin.PluginSend
import it.infraconsulting.activitytrack.domain.plugin.SendRoots
import it.infraconsulting.activitytrack.domain.plugin.SentLog
import it.infraconsulting.activitytrack.domain.plugin.SentRecord
import it.infraconsulting.activitytrack.domain.plugin.aboutTheRecord
import it.infraconsulting.activitytrack.data.repo.plan
import it.infraconsulting.activitytrack.domain.plugin.eval
import it.infraconsulting.activitytrack.domain.plugin.text
import it.infraconsulting.activitytrack.domain.report.DayAttributionPolicy
import java.time.Duration
import java.time.Instant
import java.time.LocalTime

/* An activity that did not go to the management system, its title and why. */
data class Refused(val entryId: Long, val title: String, val reason: String)

/* What a sync did, for the report shown to the user. */
data class PluginSyncReport(
	val items: Int = 0,
	val clients: Int = 0,
	val contacts: Int = 0,
	val todos: Int = 0,
	/* to-dos created by this sync: id → title (notified) */
	val newTodos: List<Pair<Long, String>> = emptyList(),
	/* imported records not taken, with the reason */
	val skipped: List<Pair<String, String>> = emptyList(),
	/* activities not sent: a required field is missing */
	val incomplete: List<Refused> = emptyList(),
	/* activities the service refused, with its answer */
	val refused: List<Refused> = emptyList(),
	val sent: Int = 0,
	val updated: Int = 0,
	val deleted: Int = 0,
)

/*
 * Download of a company's plugin (issue #48 B3), in this order: identity
 * and lookups, remote lists (replaced at once), clients (new ones created,
 * existing ones left as the user keeps them), contacts (new ones, under
 * the client of their clientCode), to-dos (created when open, updated from
 * the remote side, done when the remote says so; ignored ones stay
 * ignored). Matching by external code, so a repeated sync changes nothing.
 */
class PluginSync(private val app: ActivityTrackApp) {
	private val c get() = app.container
	private val dao get() = c.pluginData

	suspend fun download(companyId: Long): PluginSyncReport = lock.withLock {
		val company = c.masterData.company(companyId) ?: error("company $companyId")
		val plugin = company.connectorId?.let { app.plugins.plugin(it) } ?: error("no plugin for ${company.name}")
		val env = app.plugins.env(company, plugin)
		env.missingOptions().takeIf { it.isNotEmpty() }?.let { m -> error("options missing: ${m.joinToString { it.key }}") }
		val client = app.plugins.client(company, plugin, env)
		PluginSession.prepare(plugin, client, env)
		var report = PluginSyncReport()

		if (plugin.lists.isNotEmpty()) {
			val items = PluginImport.lists(plugin, client, env)
			dao.replaceItems(companyId, plugin.id, items.map {
				RemoteItemEntity(companyId, plugin.id, it.list, it.parentId, it.id, it.name, it.clientCode, it.kind, it.active, it.order, it.extra.toString())
			})
			report = report.copy(items = items.size)
		}

		val clients = dao.clientsOf(companyId).toMutableList()
		fun clientOf(code: String?) = code?.lowercase()?.let { k -> clients.firstOrNull { it.externalCode?.lowercase() == k } }

		for (r in PluginImport.records(plugin, ImportTarget.CLIENTS, client, env)) {
			val code = r.text("code") ?: r.key
			if (clientOf(code) != null)
				continue
			val name = r.text("name") ?: continue
			val id = dao.insertClient(ClientEntity(companyId = companyId, name = name, externalCode = code))
			clients += ClientEntity(id = id, companyId = companyId, name = name, externalCode = code)
			report = report.copy(clients = report.clients + 1)
		}

		for (r in PluginImport.records(plugin, ImportTarget.CONTACTS, client, env)) {
			if (dao.contactByKey(companyId, r.key) != null)
				continue
			val owner = clientOf(r.text("clientCode"))
			val name = r.text("name")
			if (owner == null || name == null) {
				report = report.copy(skipped = report.skipped + ((name ?: r.key) to "client"))
				continue
			}
			val id = dao.insertContact(ContactEntity(clientId = owner.id, name = name, email = r.text("email"), externalKey = r.key))
			r.text("phone")?.let { dao.insertPhone(ContactPhoneEntity(id, it)) }
			report = report.copy(contacts = report.contacts + 1)
		}

		val zone = env.zone
		/*
		 * Imported to-dos are TODO activities matched by (company, key)
		 * (activity model 1.0, ACTIVITY-MODEL.md 7). Once the user started or
		 * closed one, the import updates only its plan, due date and priority;
		 * a deleted one stays in the bin; the remote closes a TODO one.
		 */
		for (r in PluginImport.records(plugin, ImportTarget.TODOS, client, env)) dao.atomically one@{
			val existing = dao.activityByKey(companyId, r.key)
			if (existing == null && r.skipIfNew)
				return@one
			val now = System.currentTimeMillis()
			val base = existing ?: TimeEntryEntity(
				uid = UUID.randomUUID().toString(), companyId = companyId, clientId = null, status = ActivityStatus.TODO,
				zoneId = zone.id, createdUtcMs = now, updatedUtcMs = now,
			)
			val todo = base.status == ActivityStatus.TODO
			val title = r.text("title") ?: base.activity?.ifEmpty { null } ?: r.key
			val due = r.text("due")?.let { day(it, zone) }
			val plan = r.text("planStart")?.let { dateTime(it, zone) }
			val remoteDone = r.bool("done") == true
			val clientId = if (todo) clientOf(r.text("clientCode"))?.id ?: base.clientId else base.clientId
			var t = base.copy(
				externalKey = r.key,
				activity = if (todo) title else base.activity,
				notes = if (todo) r.text("notes") ?: base.notes else base.notes,
				clientId = clientId,
				companyId = if (clientId != null) clientOf(r.text("clientCode"))?.companyId ?: base.companyId else base.companyId,
				/* the descriptor maps the remote scale onto 0..5 (ACTIVITY-MODEL.md 5) */
				priority = r.text("priority")?.toDoubleOrNull()?.toInt()?.let { Priority.of(it).value } ?: base.priority,
				dueEpochDay = due?.first ?: base.dueEpochDay,
				dueTimeMin = due?.second ?: base.dueTimeMin,
				planEpochDay = plan?.toLocalDate()?.toEpochDay() ?: base.planEpochDay,
				planStartMin = plan?.let { it.hour * 60 + it.minute } ?: base.planStartMin,
				pluginFields = importedFields(r.fields, base.pluginFields, remoteDone, overwrite = todo),
				updatedUtcMs = if (existing == null) now else base.updatedUtcMs,
			)
			/* the remote ticks a to-do off (its planned segments go too); it never reopens one the user closed */
			var deletePlanned = false
			if (remoteDone)
				remoteTick(t, now)?.let { (ticked, planned) -> t = ticked; deletePlanned = planned }
			if (t.copy(updatedUtcMs = 0) != existing?.copy(updatedUtcMs = 0)) {
				if (existing == null) {
					val id = dao.insertActivity(t)
					report = report.copy(newTodos = report.newTodos + (id to title))
				} else {
					dao.updateActivity(t.copy(updatedUtcMs = now), deletePlanned)
					if (t.status == ActivityStatus.TODO)
						c.entries.movePlanned(t.id, existing.plan(), t.plan())
				}
			}
			val id = existing?.id ?: dao.activityByKey(companyId, r.key)?.id
			r.text("refs")?.let { v -> id?.let { c.entries.ensureExternalRef(it, v) } }
			report = report.copy(todos = report.todos + 1)
		}
		report
	}

	/*
	 * Download, then the send of the closed entries (issue #48 B4): one
	 * record per block of the descriptor's grouping, created, updated when
	 * its body changed, deleted when the block vanished. [entryId] sends
	 * that entry only (on closing it); [send] false = download only.
	 * Entries missing a required field or refused by the service are listed,
	 * the others go on; an error that holds for all of them (no network, the
	 * login, the service down) stops it; what was sent stays recorded.
	 * [downloaded]: what the import brought, even when the send then fails.
	 */
	suspend fun sync(companyId: Long, send: Boolean = true, entryId: Long? = null, downloaded: (PluginSyncReport) -> Unit = {}): PluginSyncReport {
		val down = download(companyId)
		downloaded(down)
		/* another phone of the user sends (ActivityTrack Web, issue #118): this one only imports */
		if (!send || !app.syncAccount.sendsToPlugins())
			return down
		return lock.withLock { upload(companyId, entryId, down) }
	}

	private suspend fun upload(companyId: Long, only: Long?, start: PluginSyncReport): PluginSyncReport {
		val company = c.masterData.company(companyId) ?: error("company $companyId")
		val plugin = company.connectorId?.let { app.plugins.plugin(it) } ?: error("no plugin for ${company.name}")
		val spec = plugin.export ?: return start
		val s = c.settings.current()
		val rounding = { rule: String, min: Long ->
			val r = when (rule) { "travel" -> s.rounding.travel; "pause" -> s.rounding.pause; else -> s.rounding.work }
			r.apply(Duration.ofMinutes(min)).toMinutes()
		}
		val base = app.plugins.env(company, plugin).withHooks(rounding = rounding)
		val client = app.plugins.client(company, plugin, base)
		PluginSession.prepare(plugin, client, base)
		val remoteItems = dao.items(companyId, plugin.id).map(PluginRoots::item)
		val policy = DayAttributionPolicy(LocalTime.of(s.carryOverMin / 60, s.carryOverMin % 60))
		var report = start
		/* records of entries deleted in the app: deleted on the remote side too */
		for (d in dao.deleted(companyId, plugin.id)) {
			val remote = JsonObject(mapOf("id" to JsonPrimitive(d.remoteId)))
			try {
				spec.delete?.let { del -> client.call(del.method, del.path, base.with { r -> if (r.root == "remote") PluginEnv.dig(remote, r.path) else null }) }
			} catch (x: PluginHttpException) {
				/* already gone there: nothing left to delete */
				if (x.status != 404)
					throw x
			}
			dao.forgetDeleted(d.pluginId, d.remoteId)
			report = report.copy(deleted = report.deleted + 1)
		}
		for (listed in dao.entriesToSend(companyId, plugin.id).filter { only == null || it.id == only }) {
			/* as it is now: reopened, deleted or edited while the ones before were on their way */
			val e = c.entries.find(listed.id)?.takeIf { it.status == ActivityStatus.CLOSED && it.deletedUtcMs == null } ?: continue
			val zone = runCatching { ZoneId.of(e.zoneId) }.getOrDefault(ZoneId.systemDefault())
			val clientRow = e.clientId?.let { dao.client(it) }
			val title = clientRow?.name ?: company.name
			val lines = dao.materialsOf(e.id)
			val roots = SendRoots()
			/*
			 * the entry fields (one object since 1.0, the imported values overridden by the user's, then the defaults)
			 * as the form and the displayed state see them (RequiredFields); @activity per PluginRoots.activityOf;
			 * dates in the entry's own time zone, as recorded
			 */
			val outside = PluginRoots.roots(PluginRoots.entryJson(e, company, clientRow), PluginRoots.activityOf(c, e, companyId))
			val scope = EntryFieldScope(
				plugin, PluginRoots.obj(e.pluginFields).orEmpty(), remoteItems,
				base.withHooks(materials = { mode -> materials(lines, mode) }, zone = zone),
			) { r ->
				outside(r) ?: when (r.root) {
					"block" -> PluginEnv.dig(roots.block, r.path)
					"remote" -> PluginEnv.dig(roots.remote, r.path)
					else -> null
				}
			}
			val eenv = scope.env
			val missing = scope.missingRequired()
			if (missing != null) {
				val label = missing.label[java.util.Locale.getDefault().language] ?: missing.label["en"] ?: missing.key
				report = report.copy(incomplete = report.incomplete + Refused(e.id, title, label))
				continue
			}
			val segs = dao.segmentsOf(e.id).filter { it.endUtcMs != null }.map {
				ExportSegment(it.kind, Instant.ofEpochMilli(it.startUtcMs), Instant.ofEpochMilli(it.endUtcMs!!), it.kmDeclared ?: it.kmEstimated)
			}
			val split = spec.group.splitPauseMin?.let { text(it.eval(null, eenv))?.toLongOrNull() }
			val blocks = PluginExport.blocks(spec.group, segs, zone, s.rounding, policy, split)
			val bodies = blocks.map { b ->
				roots.block = b.asJson()
				val body = if (b.kind == SegmentKind.TRAVEL && spec.travelBody != null) spec.travelBody!! else spec.body
				b to PluginExport.body(body, eenv)
			}
			val sent = dao.sent(e.id, plugin.id).map { SentRecord(it.blockKey, it.remoteId, it.hash) }
			val log = object : SentLog {
				override suspend fun sent(key: String, remoteId: String, hash: String) =
					dao.recordSent(RemoteRecordEntity(e.id, plugin.id, key, remoteId, hash, System.currentTimeMillis()))

				override suspend fun gone(key: String) = dao.forgetSent(e.id, plugin.id, key)
			}
			val sender = PluginSend(client, spec, eenv, roots, log)
			try {
				for (a in PluginExport.plan(bodies, sent)) {
					/* a call and its record go together: leaving the screen or a worker stopped in between would send it twice (issue #199) */
					withContext(NonCancellable) { sender.apply(a) }
					report = when (a) {
						is ExportAction.Create -> report.copy(sent = report.sent + 1)
						is ExportAction.Update -> report.copy(updated = report.updated + 1)
						is ExportAction.Delete -> report.copy(deleted = report.deleted + 1)
					}
				}
			} catch (x: PluginHttpException) {
				/* the service refuses this activity: it is listed, the others go on */
				if (!x.aboutTheRecord)
					throw x
				report = report.copy(refused = report.refused + Refused(e.id, title, x.message.orEmpty()))
			}
		}
		/* activities imported from the plugin and closed in the app: closed on the remote side once, after their last records went */
		spec.activityClosed?.let { done ->
			for (t in dao.closedImported(companyId)) {
				val fields = obj(t.pluginFields) ?: JsonObject(emptyMap())
				if (fields[CLOSED] == JsonPrimitive(true))
					continue
				val todoJson = PluginRoots.activityJson(c, t, dao.activitiesOf(t.id, t.uid.orEmpty()).joinToString("\n\n"))
				val env = base.with { r -> if (r.root == "activity") (if (r.path.isEmpty()) todoJson else PluginEnv.dig(todoJson, r.path)) else null }
				try {
					client.call(done.method, done.path, env, PluginExport.body(done.body, env))
				} catch (x: PluginHttpException) {
					/* 404: no longer there, nothing to close; refused: listed, the others go on */
					if (!x.aboutTheRecord)
						throw x
					if (x.status != 404) {
						report = report.copy(refused = report.refused + Refused(t.id, t.activity.orEmpty(), x.message.orEmpty()))
						continue
					}
				}
				/* only the mark, on the fields as they are now: the user may have edited the activity meanwhile (issue #199) */
				dao.editFields(t.id) { now -> JsonObject((obj(now) ?: JsonObject(emptyMap())) + (CLOSED to JsonPrimitive(true))).toString() }
			}
		}
		return report
	}

	private fun obj(json: String?): JsonObject? = json?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }

	/*
	 * An imported activity's plugin fields after an import: one object with
	 * the user's entry fields (1.1), the remote's values over them while it
	 * is a to-do ([overwrite]), only the missing ones afterwards; the mark
	 * that it is closed on the remote side (set here when the remote says so,
	 * or after export.activityClosed) is kept, so it is closed there once.
	 */
	private fun importedFields(remote: Map<String, JsonElement>, old: String?, remoteDone: Boolean, overwrite: Boolean): String? {
		val mine = obj(old) ?: JsonObject(emptyMap())
		val closed = remoteDone || mine[CLOSED] == JsonPrimitive(true)
		val fields = (if (overwrite) mine + remote else remote + mine) + if (closed) mapOf(CLOSED to JsonPrimitive(true)) else emptyMap()
		return fields.takeIf { it.isNotEmpty() }?.let { JsonObject(it).toString() } ?: old
	}

	/* an entry's materials: lines, or one text line each ("2 m Cable") */
	private fun materials(lines: List<EntryMaterialEntity>, mode: String): JsonElement = when (mode) {
		"lines" -> JsonArray(lines.map { l ->
			JsonObject(buildMap {
				put("description", JsonPrimitive(l.description))
				l.quantity?.let { put("quantity", JsonPrimitive(it)) }
				l.unit?.let { put("unit", JsonPrimitive(it)) }
				l.unitCostCents?.let { put("unitCost", JsonPrimitive(it / 100.0)) }
			})
		})
		else -> JsonPrimitive(lines.joinToString("\n") { l ->
			listOfNotNull(l.quantity?.let { q -> if (q % 1.0 == 0.0) q.toLong().toString() else q.toString() }, l.unit, l.description).joinToString(" ")
		})
	}

	/* a due value: a date, or a date-time (day and minute of the day) */
	private fun day(s: String, zone: ZoneId): Pair<Long, Int?>? {
		runCatching { LocalDate.parse(s.take(10)) }.getOrNull()?.let { d ->
			val t = dateTime(s, zone)?.takeIf { s.length > 10 }
			/* the day in the phone's zone, as the time: 23:30 UTC is the next day in Rome */
			return (t?.toLocalDate() ?: d).toEpochDay() to t?.let { it.hour * 60 + it.minute }
		}
		return null
	}

	private fun dateTime(s: String, zone: ZoneId): LocalDateTime? =
		runCatching { OffsetDateTime.parse(s).atZoneSameInstant(zone).toLocalDateTime() }.getOrNull()
			?: runCatching { LocalDateTime.parse(s) }.getOrNull()

	private companion object {
		val lock = Mutex()
		/* in an imported activity's plugin fields: closed on the remote side (export.activityClosed) */
		const val CLOSED = "_closed"
	}
}

/* What to tell the user about a sync that stopped. */
internal fun pluginError(context: Context, e: Exception): String =
	if (e is PluginUnsureException) context.getString(R.string.plugin_send_unsure, e.message.orEmpty()) else e.message ?: e.javaClass.simpleName

/*
 * "Sync now" of a company's settings. It belongs to the app, not to the
 * screen: leaving that does not stop it, and coming back shows it running or
 * how it ended (issue #199).
 */
object PluginSyncNow {
	sealed interface State {
		data object Running : State
		data class Done(val report: PluginSyncReport) : State
		data class Failed(val message: String) : State
	}

	private val _states = MutableStateFlow<Map<Long, State>>(emptyMap())
	val states: StateFlow<Map<Long, State>> = _states

	fun start(app: ActivityTrackApp, companyId: Long, send: Boolean) {
		if (_states.getAndUpdate { it + (companyId to State.Running) }[companyId] == State.Running)
			return
		app.appScope.launch {
			val end = try {
				State.Done(PluginSync(app).sync(companyId, send))
			} catch (e: Exception) {
				State.Failed(pluginError(app, e))
			}
			_states.update { it + (companyId to end) }
		}
	}

	/* the outcome was read */
	fun clear(companyId: Long) = _states.update { m -> if (m[companyId] == State.Running) m else m - companyId }
}
