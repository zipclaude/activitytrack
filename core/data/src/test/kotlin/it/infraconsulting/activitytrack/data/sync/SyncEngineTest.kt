/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.data.sync

import it.infraconsulting.activitytrack.data.db.ActivityModelMigration
import it.infraconsulting.activitytrack.data.db.ActivityTrackDatabase
import it.infraconsulting.activitytrack.data.db.JdbcSql
import it.infraconsulting.activitytrack.data.db.SyncSchema
import it.infraconsulting.activitytrack.domain.sync.SyncIds
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.sql.Connection
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * Issue #114: the engine between two phones' databases and a fake server
 * holding records by revision, as ActivityTrack Web does (last write per
 * field, tombstones, central records); one user, so every record is visible.
 */
class SyncEngineTest {
	private class Record(var fields: MutableMap<String, JsonElement>, var deleted: Boolean, val central: Boolean, var rev: Long)

	private class FakeServer : SyncTransport {
		val records = LinkedHashMap<Pair<String, String>, Record>()
		var rev = 0L
		var revoked = false
		/* a server outside this app's schema window (SYNC.md §12) */
		var incompatible: String? = null
		/* uids whose changes are refused, as ActivityTrack Web does for a forbidden one */
		val refuse = HashSet<String>()
		val files = HashMap<String, ByteArray>()
		/* scope exits sent with every pull, as (type, uid) */
		val gone = ArrayList<Pair<String, String>>()
		/* a change of a deleted record is answered with its tombstone */
		var tombstones = false
		/* records per pull page */
		var page = Int.MAX_VALUE
		/* the rules across an activity and its segments are judged on what the push leaves, and break it all for that activity (SYNC.md §1.1) */
		var rules = false
		/* deletes answered as of master data in use: conflict, with the live record */
		val inUse = HashSet<String>()
		/* the server's own order of a page: records others refer to come early, whatever their revision */
		var early = emptyList<Pair<String, String>>()
		/* 409 to a cursor after the last revision; [headRev]: what the head says, when not the truth */
		var cursorAhead = false
		var headRev: Long? = null

		override suspend fun upload(path: String, bytes: ByteArray, mime: String, sha256: String): SyncTransport.Reply {
			val uid = path.substringAfter("files/")
			val r = records.getValue("attachment" to uid)
			files[uid] = bytes
			r.fields["hasFile"] = JsonPrimitive(true)
			r.fields["sha256"] = JsonPrimitive(sha256)
			r.fields["size"] = JsonPrimitive(bytes.size)
			r.rev = ++rev
			return SyncTransport.Reply(200, JsonObject(mapOf("record" to wire("attachment", uid, r))).toString())
		}

		override suspend fun download(path: String): Pair<Int, ByteArray?> =
			files[path.substringAfter("files/")]?.let { 200 to it } ?: (404 to null)

		fun put(type: String, uid: String, fields: Map<String, JsonElement>, central: Boolean = false) {
			records[type to uid] = Record(fields.toMutableMap(), false, central, ++rev)
		}

		private fun wire(type: String, uid: String, r: Record) = JsonObject(
			buildMap {
				put("type", JsonPrimitive(type))
				put("uid", JsonPrimitive(uid))
				put("rev", JsonPrimitive(r.rev))
				put("deleted", JsonPrimitive(r.deleted))
				put("central", JsonPrimitive(r.central))
				if (!r.deleted) put("fields", JsonObject(r.fields))
			},
		)

		private fun entryOf(c: JsonObject): String? {
			val uid = c["uid"]!!.jsonPrimitive.content
			if (c["type"]!!.jsonPrimitive.content != "segment") return null
			return ((c["fields"] as? JsonObject)?.get("entryUid") ?: records["segment" to uid]?.fields?.get("entryUid"))?.jsonPrimitive?.content
		}

		/* activity -> the rule the push would leave it breaking */
		private fun broken(changes: List<JsonObject>): Map<String, String> {
			val after = HashMap<Pair<String, String>, Map<String, JsonElement>>()
			records.forEach { (k, r) -> if (!r.deleted) after[k] = r.fields.toMap() }
			for (c in changes) {
				val k = c["type"]!!.jsonPrimitive.content to c["uid"]!!.jsonPrimitive.content
				if (c["op"]!!.jsonPrimitive.content == "delete") after.remove(k) else after[k] = after[k].orEmpty() + c["fields"]!!.jsonObject
			}
			fun str(v: JsonElement?) = v?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
			val out = HashMap<String, String>()
			for ((k, e) in after) {
				if (k.first != "entry") continue
				val segs = after.filter { it.key.first == "segment" && str(it.value["entryUid"]) == k.second }.values
				val planned = segs.filter { str(it["planned"]) == "true" }
				val open = segs.filter { it !in planned && str(it["endUtcMs"]) == null }
				val status = str(e["status"])
				when {
					status != "TODO" && planned.isNotEmpty() -> out[k.second] = "planned_not_todo"
					status == "TODO" && segs.size > planned.size -> out[k.second] = "todo_real_segments"
					open.size > 1 -> out[k.second] = "open_segments"
					status == "CLOSED" && open.isNotEmpty() -> out[k.second] = "closed_open_segment"
					str(e["mode"]) != open.firstOrNull()?.let { str(it["kind"]) } -> out[k.second] = "mode_mismatch"
				}
			}
			return out
		}

		override suspend fun send(method: String, path: String, body: String?): SyncTransport.Reply {
			if (revoked) return SyncTransport.Reply(401, """{"error":"revoked"}""")
			incompatible?.let { return SyncTransport.Reply(426, """{"error":"$it","server":"2.0.0","schema":4,"minSchema":2}""") }
			if (path == "sync/head") return SyncTransport.Reply(200, """{"rev":${headRev ?: rev},"serverTime":0,"filesMaxMb":1}""")
			val out: JsonObject = if (path == "sync/push") {
				val changes = Json.parseToJsonElement(body!!).jsonObject["changes"]!!.jsonArray.map { it.jsonObject }
				val broken = if (rules) broken(changes) else emptyMap()
				JsonObject(
					mapOf(
						"serverTime" to JsonPrimitive(0),
						"results" to JsonArray(
							changes.map { c ->
								val type = c["type"]!!.jsonPrimitive.content
								val uid = c["uid"]!!.jsonPrimitive.content
								if (tombstones && records[type to uid]?.deleted == true)
									return@map JsonObject(mapOf("uid" to JsonPrimitive(uid), "status" to JsonPrimitive("conflict"), "record" to wire(type, uid, records.getValue(type to uid))))
								(broken[uid] ?: broken[entryOf(c)])?.let { rule ->
									return@map JsonObject(mapOf("uid" to JsonPrimitive(uid), "status" to JsonPrimitive("error"), "error" to JsonPrimitive("invalid"), "detail" to JsonPrimitive(rule)))
								}
								if (uid in inUse && c["op"]!!.jsonPrimitive.content == "delete")
									return@map JsonObject(mapOf("uid" to JsonPrimitive(uid), "status" to JsonPrimitive("conflict"), "detail" to JsonPrimitive("in_use"), "record" to wire(type, uid, records.getValue(type to uid))))
								if (uid in refuse)
									return@map JsonObject(mapOf("uid" to JsonPrimitive(uid), "status" to JsonPrimitive("error"), "error" to JsonPrimitive("forbidden")))
								/* as ActivityTrack Web: a new entry needs its required fields, and the external key is unique with the company */
								if (type == "entry" && c["op"]!!.jsonPrimitive.content != "delete") {
									val before = records[type to uid]?.takeIf { !it.deleted }
									val merged = (before?.fields ?: emptyMap()) + c["fields"]!!.jsonObject
									fun invalid(detail: String) = JsonObject(
										mapOf("uid" to JsonPrimitive(uid), "status" to JsonPrimitive("error"), "error" to JsonPrimitive("invalid"), "detail" to JsonPrimitive(detail)),
									)
									if (before == null && listOf("status", "zoneId", "createdUtcMs").any { merged[it] == null || merged[it] is JsonNull })
										return@map invalid("partial new entry")
									val key = merged["externalKey"]?.takeIf { it !is JsonNull }
									if (key != null && records.any { (k, r) -> k.first == "entry" && k.second != uid && !r.deleted && r.fields["externalKey"] == key && r.fields["companyUid"] == merged["companyUid"] })
										return@map invalid("duplicate")
								}
								val r = records.getOrPut(type to uid) { Record(mutableMapOf(), false, false, 0) }
								if (c["op"]!!.jsonPrimitive.content == "delete") r.deleted = true
								else c["fields"]!!.jsonObject.forEach { (k, v) -> r.fields[k] = v }
								r.rev = ++rev
								JsonObject(mapOf("uid" to JsonPrimitive(uid), "status" to JsonPrimitive("applied"), "record" to wire(type, uid, r)))
							},
						),
					),
				)
			} else {
				val cursor = path.substringAfter("cursor=").substringBefore('&').toLong()
				if (cursorAhead && cursor > rev) return SyncTransport.Reply(409, """{"error":"cursor_ahead","rev":$rev}""")
				val all = records.entries.filter { it.value.rev > cursor }.sortedBy { it.value.rev }
				val newer = all.take(page)
				val more = newer.size < all.size
				JsonObject(
					mapOf(
						"serverTime" to JsonPrimitive(0),
						"cursor" to JsonPrimitive(if (more) newer.last().value.rev else rev),
						"more" to JsonPrimitive(more),
						"records" to JsonArray((early.filter { it in records && records.getValue(it).rev > cursor } + newer.map { it.key }).distinct().map { k -> wire(k.first, k.second, records.getValue(k)) }),
						"gone" to JsonArray(gone.map { (t, u) -> JsonObject(mapOf("type" to JsonPrimitive(t), "uid" to JsonPrimitive(u))) }),
					),
				)
			}
			return SyncTransport.Reply(200, out.toString())
		}
	}

	private class Phone(val canEditCentral: Boolean = true, version: Int = ActivityTrackDatabase.VERSION) {
		val c: Connection = JdbcSql.create(version)
		val sql = JdbcSql(c).also { SyncSchema.onCreate(it) }
		val db = object : SyncDb {
			override suspend fun <T> run(block: (SyncStore) -> T): T {
				sql.exec("BEGIN")
				try {
					return block(SyncStore(sql, canEditCentral = canEditCentral)).also { sql.exec("COMMIT") }
				} catch (e: Throwable) {
					sql.exec("ROLLBACK")
					throw e
				}
			}
		}
		val records = SyncRecords(sql)
		val stored = HashMap<String, ByteArray>()
		val files = object : SyncFiles {
			override suspend fun read(relPath: String) = stored[relPath]

			override suspend fun write(entryId: Long, uid: String, mime: String, bytes: ByteArray): String =
				"attachments/2026/$entryId/$uid".also { stored[it] = bytes }
		}

		fun one(q: String, vararg args: Any?) = sql.rows(q, *args).firstOrNull()?.get(0)
	}

	private val server = FakeServer()
	private val phones = mutableListOf<Phone>()

	private fun phone(canEditCentral: Boolean = true, version: Int = ActivityTrackDatabase.VERSION) = Phone(canEditCentral, version).also { phones += it }

	@AfterTest
	fun close() = phones.forEach { it.c.close() }

	private fun sync(p: Phone, downloads: Boolean = false, authority: SyncAuthority = SyncAuthority.PHONE) =
		runBlocking { SyncEngine(p.db, server, files = p.files, downloads = downloads, authority = authority).sync() }

	private fun company(p: Phone, name: String): String {
		val uid = SyncIds.random()
		p.sql.exec("INSERT INTO company (name, archived, uid) VALUES (?, 0, ?)", name, uid)
		return uid
	}

	private fun entry(p: Phone, companyUid: String, activity: String): String {
		val uid = SyncIds.random()
		val company = p.one("SELECT id FROM company WHERE uid = ?", companyUid)
		p.sql.exec(
			"INSERT INTO time_entry (uid, company_id, client_id, activity, status, zone_id, unanswered_reminders, created_utc_ms, updated_utc_ms) " +
				"VALUES (?, ?, NULL, ?, 'CLOSED', 'Europe/Rome', 0, 1, 1)",
			uid, company, activity,
		)
		return uid
	}

	@Test
	fun firstSyncSendsEverythingAndTheSecondPhoneGetsIt() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		a.sql.exec("INSERT INTO entry_tag (entry_id, tag) VALUES ((SELECT id FROM time_entry WHERE uid = ?), 'rete')", e)
		val result = sync(a)
		/* the company and the entry (tags travel inside it) */
		assertEquals(2, result.pushed)
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
		assertEquals(1L, a.one("SELECT enabled FROM sync_state"))
		val b = phone()
		sync(b)
		assertEquals(a.records.read("entry", e), b.records.read("entry", e))
		assertEquals(JsonArray(listOf(JsonPrimitive("rete"))), b.records.read("entry", e)!!["tags"])
	}

	/* schema 4: a declared completion (issue #189) and an attachment's description (issue #185) reach the other phone, and their clearing too */
	@Test
	fun completionAndAttachmentDescriptionTravel() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Trasferta")
		val att = SyncIds.random()
		a.sql.exec(
			"INSERT INTO attachment (entry_id, kind, rel_path, mime, created_utc_ms, uid, sha256, has_file) VALUES ((SELECT id FROM time_entry WHERE uid = ?), 'PHOTO', '', 'image/jpeg', 1, ?, '', 0)",
			e, att,
		)
		sync(a)
		/* set by the server (read-only for phones), as ActivityTrack Web answers */
		server.records.getValue("attachment" to att).fields["hasFile"] = JsonPrimitive(false)
		a.sql.exec("UPDATE time_entry SET completed_utc_ms = 5000 WHERE uid = ?", e)
		a.sql.exec("UPDATE attachment SET description = 'Cantiere' WHERE uid = ?", att)
		sync(a)
		assertEquals(JsonPrimitive(5000), server.records["entry" to e]!!.fields["completedUtcMs"])
		assertEquals(JsonPrimitive("Cantiere"), server.records["attachment" to att]!!.fields["description"])
		val b = phone()
		sync(b)
		assertEquals(5000L, b.one("SELECT completed_utc_ms FROM time_entry WHERE uid = ?", e))
		assertEquals("Cantiere", b.one("SELECT description FROM attachment WHERE uid = ?", att))
		b.sql.exec("UPDATE time_entry SET completed_utc_ms = NULL WHERE uid = ?", e)
		sync(b)
		sync(a)
		assertEquals(null, a.one("SELECT completed_utc_ms FROM time_entry WHERE uid = ?", e))
	}

	/*
	 * After a migration of the data (ACTIVITY-MODEL.md 6, a restored older
	 * backup too) the next sync is a full realignment: the migration reset the
	 * cursor, the log and the shadows; the server's version wins for every
	 * record it has, what it lacks is pushed, and later changes go as usual.
	 */
	@Test
	fun afterAMigrationTheServerWinsAndOnlyWhatItLacksGoesUp() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		sync(a)
		/* the server migrated its copy (another description); the phone migrated its own */
		server.records.getValue("entry" to e).let { it.fields["activity"] = JsonPrimitive("server's"); it.rev = ++server.rev }
		a.sql.exec("UPDATE sync_state SET applying = 1")
		a.sql.exec("UPDATE time_entry SET activity = 'phone''s migration' WHERE uid = ?", e)
		val only = entry(a, acme, "only here")
		a.sql.exec("UPDATE sync_state SET applying = 0, realign = 1, cursor = 0")
		a.sql.exec("DELETE FROM sync_change")
		a.sql.exec("DELETE FROM sync_shadow")
		val before = server.rev
		sync(a)
		assertEquals("server's", a.one("SELECT activity FROM time_entry WHERE uid = ?", e))
		assertEquals(JsonPrimitive("only here"), server.records["entry" to only]!!.fields["activity"])
		/* the realigned record was not pushed back */
		assertEquals(JsonPrimitive("server's"), server.records["entry" to e]!!.fields["activity"])
		assertEquals(0L, a.one("SELECT realign FROM sync_state"))
		assertTrue(server.rev > before)
		/* a change made afterwards goes up as usual */
		a.sql.exec("UPDATE time_entry SET notes = 'later' WHERE uid = ?", e)
		sync(a)
		assertEquals(JsonPrimitive("later"), server.records["entry" to e]!!.fields["notes"])
	}

	/*
	 * No data loss on the realignment (coordinator, ACTIVITY-MODEL.md 6): a
	 * phone of schema 21 with an entry and a to-do changed and not synced is
	 * migrated; the server migrated its copy too. The realignment keeps and
	 * pushes the local version of those two (the to-do as its activity), the
	 * server's version wins for the clean entry.
	 */
	@Test
	fun theRealignmentKeepsTheChangesNotSynced() {
		val a = phone(version = 21)
		val db = a.sql
		db.exec("UPDATE sync_state SET enabled = 1")
		db.exec("INSERT INTO company (id, name, archived, uid) VALUES (1, 'Acme', 0, ?)", SyncIds.random())
		val entry = "INSERT INTO time_entry (id, uid, company_id, activity, status, zone_id, unanswered_reminders, created_utc_ms, updated_utc_ms) VALUES (?, ?, 1, ?, 'CLOSED', 'Europe/Rome', 0, 1, 2)"
		val clean = SyncIds.random()
		val dirty = SyncIds.random()
		val todo = SyncIds.random()
		db.exec(entry, 1, clean, "clean")
		db.exec(entry, 2, dirty, "before")
		db.exec("INSERT INTO todo (id, uid, company_id, title, refs, done, created_utc_ms, updated_utc_ms, kind) VALUES (1, ?, 1, 'before', '', 0, 1, 2, 'TASK')", todo)
		/* synced, then changed here only */
		db.exec("DELETE FROM sync_change")
		db.exec("UPDATE time_entry SET activity = 'local' WHERE id = 2")
		db.exec("UPDATE todo SET title = 'local todo' WHERE id = 1")
		/* the to-do's trigger of a 0.9 app (this SyncSchema no longer has it) */
		db.exec("INSERT INTO sync_change (type, uid, op, changed_utc_ms) VALUES ('todo', ?, 'upsert', 5)", todo)
		db.exec("PRAGMA foreign_keys = OFF")
		ActivityModelMigration.migrate21To22(db, java.time.ZoneId.of("Europe/Rome"))
		ActivityTrackDatabase.migrate22To23(db)
		db.exec("PRAGMA foreign_keys = ON")
		/* the server's migrated copies, each with something else */
		for ((uid, text) in listOf(clean to "server clean", dirty to "server dirty", todo to "server todo")) {
			val r = a.records.read("entry", uid)!!.toMutableMap()
			r["activity"] = JsonPrimitive(text)
			if (uid == todo) r["status"] = JsonPrimitive("TODO")
			server.put("entry", uid, r)
		}
		server.put("company", a.one("SELECT uid FROM company") as String, a.records.read("company", a.one("SELECT uid FROM company") as String)!!)
		sync(a)
		assertEquals("server clean", a.one("SELECT activity FROM time_entry WHERE uid = ?", clean))
		assertEquals("local", a.one("SELECT activity FROM time_entry WHERE uid = ?", dirty))
		assertEquals("local todo", a.one("SELECT activity FROM time_entry WHERE uid = ?", todo))
		assertEquals(JsonPrimitive("local"), server.records.getValue("entry" to dirty).fields["activity"])
		assertEquals(JsonPrimitive("local todo"), server.records.getValue("entry" to todo).fields["activity"])
		assertEquals(JsonPrimitive("server clean"), server.records.getValue("entry" to clean).fields["activity"])
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
		assertEquals(0L, a.one("SELECT realign FROM sync_state"))
	}

	/*
	 * The realignment pushes only the fields changed here: the dirty entry's
	 * wire-2 shadow, translated by the migration, is the base. A field edited
	 * elsewhere (the notes, on the server) is not overwritten by the stale
	 * local value; the one edited here (the description) goes up.
	 */
	@Test
	fun theRealignmentPushesOnlyTheFieldsChangedHere() {
		val a = phone(version = 21)
		val db = a.sql
		db.exec("UPDATE sync_state SET enabled = 1")
		val acme = SyncIds.random()
		db.exec("INSERT INTO company (id, name, archived, uid) VALUES (1, 'Acme', 0, ?)", acme)
		val e = SyncIds.random()
		db.exec(
			"INSERT INTO time_entry (id, uid, company_id, activity, status, zone_id, unanswered_reminders, created_utc_ms, updated_utc_ms) VALUES (1, ?, 1, 'before', 'TO_COMPLETE', 'Europe/Rome', 0, 1, 2)",
			e,
		)
		/* what the server had at the last sync (wire 2) */
		db.exec(
			"INSERT INTO sync_shadow (type, uid, json) VALUES ('entry', ?, ?)",
			e, """{"todoUid":null,"companyUid":"$acme","activity":"before","notes":null,"status":"TO_COMPLETE"}""",
		)
		db.exec("DELETE FROM sync_change")
		db.exec("UPDATE time_entry SET activity = 'local' WHERE id = 1")
		db.exec("PRAGMA foreign_keys = OFF")
		ActivityModelMigration.migrate21To22(db, java.time.ZoneId.of("Europe/Rome"))
		ActivityTrackDatabase.migrate22To23(db)
		db.exec("PRAGMA foreign_keys = ON")
		/* the server's migrated copy, its notes edited from another device since */
		val r = a.records.read("entry", e)!!.toMutableMap()
		r["activity"] = JsonPrimitive("before")
		r["notes"] = JsonPrimitive("server notes")
		server.put("entry", e, r)
		server.put("company", acme, a.records.read("company", acme)!!)
		sync(a)
		assertEquals(JsonPrimitive("local"), server.records.getValue("entry" to e).fields["activity"])
		assertEquals(JsonPrimitive("server notes"), server.records.getValue("entry" to e).fields["notes"])
		assertEquals("local", a.one("SELECT activity FROM time_entry WHERE uid = ?", e))
		assertEquals("server notes", a.one("SELECT notes FROM time_entry WHERE uid = ?", e))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
	}

	/*
	 * No ghosts after the realignment: here the open to-do stayed its own
	 * TODO activity and its closed entry got a UUID reference to it; the
	 * server's migration (the to-do done on another phone) let the entry
	 * absorb it instead. What the phone's migration made and the server does
	 * not have goes, and is not pushed back as new; a to-do changed here and
	 * not synced is kept and pushed.
	 */
	@Test
	fun theRealignmentDropsWhatTheServersMigrationDidNotMake() {
		val a = phone(version = 21)
		val db = a.sql
		db.exec("UPDATE sync_state SET enabled = 1")
		val acme = SyncIds.random()
		db.exec("INSERT INTO company (id, name, archived, uid) VALUES (1, 'Acme', 0, ?)", acme)
		val todo = SyncIds.random()
		val mine = SyncIds.random()
		val e = SyncIds.random()
		db.exec("INSERT INTO todo (id, uid, company_id, title, external_key, refs, done, created_utc_ms, updated_utc_ms, kind) VALUES (1, ?, 1, 'Patch', 'K-1', '', 0, 1, 2, 'TASK')", todo)
		db.exec("INSERT INTO todo (id, uid, company_id, title, refs, done, created_utc_ms, updated_utc_ms, kind) VALUES (2, ?, 1, 'Mine', '', 0, 1, 2, 'TASK')", mine)
		db.exec(
			"INSERT INTO time_entry (id, uid, todo_id, company_id, activity, status, zone_id, unanswered_reminders, created_utc_ms, updated_utc_ms) VALUES (1, ?, 1, 1, 'work', 'CLOSED', 'Europe/Rome', 0, 1, 2)",
			e,
		)
		/* synced; then only the second to-do changed here */
		db.exec("DELETE FROM sync_change")
		db.exec("INSERT INTO sync_change (type, uid, op, changed_utc_ms) VALUES ('todo', ?, 'upsert', 5)", mine)
		db.exec("PRAGMA foreign_keys = OFF")
		ActivityModelMigration.migrate21To22(db, java.time.ZoneId.of("Europe/Rome"))
		ActivityTrackDatabase.migrate22To23(db)
		db.exec("PRAGMA foreign_keys = ON")
		val link = a.one("SELECT uid FROM external_ref WHERE entry_id = 1") as String
		assertEquals(todo, a.one("SELECT value FROM external_ref WHERE uid = ?", link))
		/* the server's migration: the entry absorbed the to-do (its key), no activity of the to-do, no link */
		val r = a.records.read("entry", e)!!.toMutableMap()
		r["externalKey"] = JsonPrimitive("K-1")
		server.put("company", acme, a.records.read("company", acme)!!)
		server.put("entry", e, r)
		sync(a)
		assertNull(a.one("SELECT id FROM time_entry WHERE uid = ?", todo))
		assertNull(a.one("SELECT id FROM external_ref WHERE uid = ?", link))
		assertEquals("K-1", a.one("SELECT external_key FROM time_entry WHERE uid = ?", e))
		assertNull(server.records["entry" to todo])
		assertNull(server.records["externalRef" to link])
		/* the to-do changed here: kept and pushed */
		assertEquals(JsonPrimitive("Mine"), server.records.getValue("entry" to mine).fields["activity"])
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_realign"))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_error"))
	}

	/*
	 * Issue #176: the two nodes migrated the same to-do differently. A phone
	 * of schema 21 with the to-do T (key K-1), synced, and an entry E started
	 * from it offline: its migration lets E absorb T. The server never saw E:
	 * T stayed its own activity there, [serverT] as it is (TODO, or ticked).
	 */
	private class Absorbed(val a: Phone, val acme: String, val todo: String, val e: String, val seg: String)

	private fun phoneAbsorbs(serverStatus: String = "TODO"): Absorbed {
		val a = phone(version = 21)
		val db = a.sql
		db.exec("UPDATE sync_state SET enabled = 1")
		val acme = SyncIds.random()
		val todo = SyncIds.random()
		val e = SyncIds.random()
		val seg = SyncIds.random()
		db.exec("INSERT INTO company (id, name, archived, uid) VALUES (1, 'Acme', 0, ?)", acme)
		db.exec("INSERT INTO todo (id, uid, company_id, title, external_key, refs, done, created_utc_ms, updated_utc_ms, kind) VALUES (1, ?, 1, 'Patch', 'K-1', '', 0, 1, 2, 'TASK')", todo)
		/* synced; then E started from T, offline */
		db.exec("DELETE FROM sync_change")
		db.exec(
			"INSERT INTO time_entry (id, uid, todo_id, company_id, activity, status, mode, zone_id, unanswered_reminders, created_utc_ms, updated_utc_ms) " +
				"VALUES (1, ?, 1, 1, 'work', 'ACTIVE', 'WORK', 'Europe/Rome', 0, 10, 10)",
			e,
		)
		db.exec("INSERT INTO segment (entry_id, kind, start_utc_ms, end_utc_ms, zone_id, source, uid) VALUES (1, 'WORK', 10, NULL, 'Europe/Rome', 'AUTO', ?)", seg)
		db.exec("PRAGMA foreign_keys = OFF")
		ActivityModelMigration.migrate21To22(db, java.time.ZoneId.of("Europe/Rome"))
		ActivityTrackDatabase.migrate22To23(db)
		db.exec("PRAGMA foreign_keys = ON")
		assertEquals("K-1", a.one("SELECT external_key FROM time_entry WHERE uid = ?", e))
		assertNull(a.one("SELECT id FROM time_entry WHERE uid = ?", todo))
		/* the server's migration: T its own activity, with the key */
		val t = a.records.read("entry", e)!!.toMutableMap()
		t["activity"] = JsonPrimitive("Patch")
		t["status"] = JsonPrimitive(serverStatus)
		t["mode"] = JsonNull
		t["closedUtcMs"] = if (serverStatus == "CLOSED") JsonPrimitive(5) else JsonNull
		t["createdUtcMs"] = JsonPrimitive(1)
		server.put("company", acme, a.records.read("company", acme)!!)
		server.put("entry", todo, t)
		return Absorbed(a, acme, todo, e, seg)
	}

	@Test
	fun phoneAbsorbedTheTodoThePhoneIsTrusted() {
		val x = phoneAbsorbs()
		val r = sync(x.a)
		assertEquals(emptyList(), r.errors)
		/* the server's empty shell is deleted there; E goes up whole, with the key */
		assertTrue(server.records.getValue("entry" to x.todo).deleted)
		val e = server.records.getValue("entry" to x.e).fields
		assertEquals(JsonPrimitive("K-1"), e["externalKey"])
		assertEquals(JsonPrimitive("RUNNING"), e["status"])
		assertEquals(JsonPrimitive("Europe/Rome"), e["zoneId"])
		assertTrue(server.records.containsKey("segment" to x.seg))
		assertNull(x.a.one("SELECT id FROM time_entry WHERE uid = ?", x.todo))
		assertEquals("K-1", x.a.one("SELECT external_key FROM time_entry WHERE uid = ?", x.e))
		assertEquals(0L, x.a.one("SELECT COUNT(*) FROM sync_change"))
		assertEquals(0L, x.a.one("SELECT COUNT(*) FROM sync_error"))
		assertEquals(0L, x.a.one("SELECT realign FROM sync_state"))
	}

	@Test
	fun phoneAbsorbedTheTodoTheServerIsTrusted() {
		val x = phoneAbsorbs()
		val r = sync(x.a, authority = SyncAuthority.SERVER)
		assertEquals(emptyList(), r.errors)
		/* T as the server has it; E without the key, pointing at T, pushed as an ordinary activity */
		assertEquals("K-1", x.a.one("SELECT external_key FROM time_entry WHERE uid = ?", x.todo))
		assertEquals("TODO", x.a.one("SELECT status FROM time_entry WHERE uid = ?", x.todo))
		assertNull(x.a.one("SELECT external_key FROM time_entry WHERE uid = ?", x.e))
		assertEquals(x.todo, x.a.one("SELECT r.value FROM external_ref r JOIN time_entry t ON t.id = r.entry_id WHERE t.uid = ? AND r.kind = 'UUID'", x.e))
		assertEquals(JsonPrimitive("K-1"), server.records.getValue("entry" to x.todo).fields["externalKey"])
		val e = server.records.getValue("entry" to x.e).fields
		assertTrue(e["externalKey"] == null || e["externalKey"] is JsonNull)
		assertEquals(JsonPrimitive("RUNNING"), e["status"])
		assertEquals(0L, x.a.one("SELECT COUNT(*) FROM sync_change"))
		assertEquals(0L, x.a.one("SELECT COUNT(*) FROM sync_error"))
	}

	/* T ticked off on another device while E was started here offline: kept, without the key, pointing at E */
	@Test
	fun aTodoTickedElsewhereKeepsItsRecordWithoutTheKey() {
		val x = phoneAbsorbs(serverStatus = "CLOSED")
		val r = sync(x.a)
		assertEquals(emptyList(), r.errors)
		assertEquals("CLOSED", x.a.one("SELECT status FROM time_entry WHERE uid = ?", x.todo))
		assertNull(x.a.one("SELECT external_key FROM time_entry WHERE uid = ?", x.todo))
		assertEquals(x.e, x.a.one("SELECT r.value FROM external_ref r JOIN time_entry t ON t.id = r.entry_id WHERE t.uid = ? AND r.kind = 'UUID'", x.todo))
		val t = server.records.getValue("entry" to x.todo)
		assertTrue(!t.deleted && t.fields["externalKey"] is JsonNull)
		assertEquals(JsonPrimitive("K-1"), server.records.getValue("entry" to x.e).fields["externalKey"])
		assertEquals(0L, x.a.one("SELECT COUNT(*) FROM sync_change"))
	}

	/* a to-do ticked here offline, nothing absorbed it anywhere: the same record, its status goes up */
	@Test
	fun aTodoTickedOfflineGoesUp() {
		val a = phone(version = 21)
		val db = a.sql
		db.exec("UPDATE sync_state SET enabled = 1")
		val acme = SyncIds.random()
		val todo = SyncIds.random()
		db.exec("INSERT INTO company (id, name, archived, uid) VALUES (1, 'Acme', 0, ?)", acme)
		db.exec("INSERT INTO todo (id, uid, company_id, title, external_key, refs, done, created_utc_ms, updated_utc_ms, kind) VALUES (1, ?, 1, 'Patch', 'K-1', '', 0, 1, 2, 'TASK')", todo)
		db.exec(
			"INSERT INTO sync_shadow (type, uid, json) VALUES ('todo', ?, ?)",
			todo, """{"companyUid":"$acme","title":"Patch","externalKey":"K-1","done":false,"doneUtcMs":null,"kind":"TASK","createdUtcMs":1,"updatedUtcMs":2}""",
		)
		db.exec("DELETE FROM sync_change")
		db.exec("UPDATE todo SET done = 1, done_utc_ms = 7 WHERE id = 1")
		db.exec("INSERT INTO sync_change (type, uid, op, changed_utc_ms) VALUES ('todo', ?, 'upsert', 7)", todo)
		db.exec("PRAGMA foreign_keys = OFF")
		ActivityModelMigration.migrate21To22(db, java.time.ZoneId.of("Europe/Rome"))
		ActivityTrackDatabase.migrate22To23(db)
		db.exec("PRAGMA foreign_keys = ON")
		val t = a.records.read("entry", todo)!!.toMutableMap()
		t["status"] = JsonPrimitive("TODO")
		t["closedUtcMs"] = JsonNull
		server.put("company", acme, a.records.read("company", acme)!!)
		server.put("entry", todo, t)
		assertEquals(emptyList(), sync(a).errors)
		assertEquals(JsonPrimitive("CLOSED"), server.records.getValue("entry" to todo).fields["status"])
		assertEquals("CLOSED", a.one("SELECT status FROM time_entry WHERE uid = ?", todo))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
	}

	/*
	 * Issue #176, the other way: here the open to-do T, changed and not
	 * synced, stayed its own activity and its closed entry E2 points at it;
	 * the server's migration let E2 absorb T (the key), with E2's work.
	 */
	private class ServerAbsorbed(val a: Phone, val todo: String, val e2: String)

	private fun serverAbsorbs(): ServerAbsorbed {
		val a = phone(version = 21)
		val db = a.sql
		db.exec("UPDATE sync_state SET enabled = 1")
		val acme = SyncIds.random()
		val todo = SyncIds.random()
		val e2 = SyncIds.random()
		db.exec("INSERT INTO company (id, name, archived, uid) VALUES (1, 'Acme', 0, ?)", acme)
		db.exec("INSERT INTO todo (id, uid, company_id, title, external_key, refs, done, created_utc_ms, updated_utc_ms, kind) VALUES (1, ?, 1, 'Patch', 'K-1', '', 0, 1, 2, 'TASK')", todo)
		db.exec(
			"INSERT INTO time_entry (id, uid, todo_id, company_id, activity, status, zone_id, unanswered_reminders, created_utc_ms, updated_utc_ms) VALUES (1, ?, 1, 1, 'work', 'CLOSED', 'Europe/Rome', 0, 3, 4)",
			e2,
		)
		db.exec("INSERT INTO segment (entry_id, kind, start_utc_ms, end_utc_ms, zone_id, source, uid) VALUES (1, 'WORK', 3, 4, 'Europe/Rome', 'AUTO', ?)", SyncIds.random())
		db.exec(
			"INSERT INTO sync_shadow (type, uid, json) VALUES ('todo', ?, ?)",
			todo, """{"companyUid":"$acme","title":"Patch","externalKey":"K-1","done":false,"doneUtcMs":null,"kind":"TASK","createdUtcMs":1,"updatedUtcMs":2}""",
		)
		/* synced; then T's title changed here */
		db.exec("DELETE FROM sync_change")
		db.exec("UPDATE todo SET title = 'Patch the router' WHERE id = 1")
		db.exec("INSERT INTO sync_change (type, uid, op, changed_utc_ms) VALUES ('todo', ?, 'upsert', 5)", todo)
		db.exec("PRAGMA foreign_keys = OFF")
		ActivityModelMigration.migrate21To22(db, java.time.ZoneId.of("Europe/Rome"))
		ActivityTrackDatabase.migrate22To23(db)
		db.exec("PRAGMA foreign_keys = ON")
		assertEquals("K-1", a.one("SELECT external_key FROM time_entry WHERE uid = ?", todo))
		server.put("company", acme, a.records.read("company", acme)!!)
		val r = a.records.read("entry", e2)!!.toMutableMap()
		r["externalKey"] = JsonPrimitive("K-1")
		server.put("entry", e2, r)
		val segUid = a.one("SELECT uid FROM segment WHERE entry_id = (SELECT id FROM time_entry WHERE uid = ?)", e2) as String
		server.put("segment", segUid, a.records.read("segment", segUid)!!)
		return ServerAbsorbed(a, todo, e2)
	}

	@Test
	fun serverAbsorbedTheTodoThePhoneIsTrusted() {
		val x = serverAbsorbs()
		val r = sync(x.a)
		assertEquals(emptyList(), r.errors)
		/* T keeps the key and goes up whole; E2 loses it and points at T */
		assertEquals("K-1", x.a.one("SELECT external_key FROM time_entry WHERE uid = ?", x.todo))
		assertNull(x.a.one("SELECT external_key FROM time_entry WHERE uid = ?", x.e2))
		assertEquals(x.todo, x.a.one("SELECT r.value FROM external_ref r JOIN time_entry t ON t.id = r.entry_id WHERE t.uid = ? AND r.kind = 'UUID'", x.e2))
		assertTrue(server.records.getValue("entry" to x.e2).fields["externalKey"] is JsonNull)
		val t = server.records.getValue("entry" to x.todo).fields
		assertEquals(JsonPrimitive("K-1"), t["externalKey"])
		assertEquals(JsonPrimitive("Patch the router"), t["activity"])
		assertEquals(JsonPrimitive("TODO"), t["status"])
		assertEquals(JsonPrimitive("Europe/Rome"), t["zoneId"])
		assertEquals(0L, x.a.one("SELECT COUNT(*) FROM sync_change"))
		assertEquals(0L, x.a.one("SELECT COUNT(*) FROM sync_error"))
		assertEquals(emptyList(), r.dropped)
	}

	@Test
	fun serverAbsorbedTheTodoTheServerIsTrusted() {
		val x = serverAbsorbs()
		val r = sync(x.a, authority = SyncAuthority.SERVER)
		assertEquals(emptyList(), r.errors)
		/* T is a ghost: it goes with its change, and the user is told */
		assertNull(x.a.one("SELECT id FROM time_entry WHERE uid = ?", x.todo))
		assertEquals(listOf("Patch the router"), r.dropped)
		assertEquals("K-1", x.a.one("SELECT external_key FROM time_entry WHERE uid = ?", x.e2))
		assertNull(server.records["entry" to x.todo])
		assertEquals(0L, x.a.one("SELECT COUNT(*) FROM sync_change"))
		assertEquals(0L, x.a.one("SELECT COUNT(*) FROM sync_error"))
	}

	/* "Scarta" never deletes work (issue #176): an activity the server never had, with a real segment, stays */
	@Test
	fun discardIsRefusedOnAnUnsyncedActivityWithWork() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		a.sql.exec("INSERT INTO segment (entry_id, kind, start_utc_ms, end_utc_ms, zone_id, source, uid) VALUES (1, 'WORK', 0, 60000, 'Europe/Rome', 'MANUAL', ?)", SyncIds.random())
		server.refuse += e
		sync(a)
		assertEquals(1L, a.one("SELECT COUNT(*) FROM sync_error WHERE uid = ?", e))
		assertEquals(false, runBlocking { a.db.run { it.discard("entry", e) } })
		assertEquals(e, a.one("SELECT uid FROM time_entry WHERE uid = ?", e))
		assertEquals(1L, a.one("SELECT COUNT(*) FROM sync_error WHERE uid = ?", e))
		/* without work it goes, as before */
		val empty = entry(a, acme, "nothing")
		server.refuse += empty
		sync(a)
		assertEquals(true, runBlocking { a.db.run { it.discard("entry", empty) } })
		assertNull(a.one("SELECT id FROM time_entry WHERE uid = ?", empty))
	}

	/* issue #176, C: a pulled record that cannot be applied keeps the cursor before it; the realignment is tried again */
	@Test
	fun theRealignmentDoesNotMovePastARecordNotApplied() {
		val a = phone()
		val acme = company(a, "Acme")
		sync(a)
		/* a segment of an entry the server does not send (another user's, say): never applicable */
		val orphan = SyncIds.random()
		server.put("segment", orphan, mapOf("entryUid" to JsonPrimitive(SyncIds.random()), "kind" to JsonPrimitive("WORK"), "startUtcMs" to JsonPrimitive(0), "zoneId" to JsonPrimitive("Europe/Rome"), "source" to JsonPrimitive("MANUAL")))
		val rev = server.rev
		server.put("company", SyncIds.random(), mapOf("name" to JsonPrimitive("Beta"), "archived" to JsonPrimitive(false)))
		a.sql.exec("UPDATE sync_state SET realign = 1, cursor = 0")
		assertFailsWith<SyncFailed> { sync(a) }
		assertEquals(rev - 1, a.one("SELECT cursor FROM sync_state") as Long)
		assertEquals(1L, a.one("SELECT realign FROM sync_state"))
		/* the record comes right: the realignment goes through */
		server.records.remove("segment" to orphan)
		sync(a)
		assertEquals(0L, a.one("SELECT realign FROM sync_state"))
		assertEquals(1L, a.one("SELECT COUNT(*) FROM company WHERE name = 'Beta'"))
		assertEquals(acme, a.one("SELECT uid FROM company WHERE name = 'Acme'"))
	}

	@Test
	fun upgradeRequiredIsReportedAsIncompatible() {
		val a = phone()
		server.incompatible = "upgrade_required"
		val ex = assertFailsWith<SyncIncompatible> { sync(a) }
		assertEquals("upgrade_required", ex.code)
	}

	@Test
	fun changesTravelBothWaysFieldByField() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		sync(a)
		val b = phone()
		sync(b)
		/* b edits the notes and syncs; a edits the activity without syncing yet */
		b.sql.exec("UPDATE time_entry SET notes = 'from b' WHERE uid = ?", e)
		sync(b)
		a.sql.exec("UPDATE time_entry SET activity = 'from a' WHERE uid = ?", e)
		sync(a)
		assertEquals("from b", a.one("SELECT notes FROM time_entry WHERE uid = ?", e))
		assertEquals("from a", a.one("SELECT activity FROM time_entry WHERE uid = ?", e))
		sync(b)
		assertEquals("from a", b.one("SELECT activity FROM time_entry WHERE uid = ?", e))
		assertEquals(JsonPrimitive("from a"), server.records["entry" to e]!!.fields["activity"])
	}

	@Test
	fun deletesTravelAndAnUnsentRecordNeverReachesTheServer() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		sync(a)
		val b = phone()
		sync(b)
		a.sql.exec("DELETE FROM time_entry WHERE uid = ?", e)
		val draft = entry(a, acme, "never sent")
		a.sql.exec("DELETE FROM time_entry WHERE uid = ?", draft)
		sync(a)
		assertTrue(server.records["entry" to e]!!.deleted)
		assertNull(server.records["entry" to draft])
		sync(b)
		assertNull(b.records.read("entry", e))
	}

	@Test
	fun aCentralRecordAdoptsThePersonalOneOfTheSameName() {
		val central = SyncIds.random()
		server.put("company", central, mapOf("name" to JsonPrimitive("Acme"), "archived" to JsonPrimitive(false), "color" to JsonNull, "externalCode" to JsonNull, "position" to JsonNull), central = true)
		val a = phone()
		val mine = company(a, "Acme")
		val e = entry(a, mine, "Patching")
		sync(a)
		assertEquals(central, a.one("SELECT uid FROM company WHERE name = 'Acme'"))
		assertEquals(1L, a.one("SELECT COUNT(*) FROM company"))
		assertEquals(JsonPrimitive(central), server.records["entry" to e]!!.fields["companyUid"])
		/* the personal company never reached the server (first sync): nothing to delete there */
		assertNull(server.records["company" to mine])
	}

	@Test
	fun adoptionAfterTheFirstSyncDeletesThePersonalRecordThere() {
		val a = phone()
		val mine = company(a, "Acme")
		val e = entry(a, mine, "Patching")
		sync(a)
		val central = SyncIds.random()
		server.put("company", central, mapOf("name" to JsonPrimitive("Acme"), "archived" to JsonPrimitive(false), "color" to JsonNull, "externalCode" to JsonNull, "position" to JsonNull), central = true)
		val r = sync(a)
		assertEquals(emptyList(), r.errors)
		assertEquals(central, a.one("SELECT uid FROM company"))
		assertEquals(JsonPrimitive(central), server.records["entry" to e]!!.fields["companyUid"])
		assertTrue(server.records["company" to mine]!!.deleted)
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
	}

	@Test
	fun attachmentFilesTravelAfterTheirRecords() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		val att = SyncIds.random()
		val big = SyncIds.random()
		a.stored["attachments/2026/1/receipt.jpg"] = "receipt".toByteArray()
		a.stored["attachments/2026/1/video.mp4"] = ByteArray(2 * 1024 * 1024)
		for ((uid, path) in listOf(att to "attachments/2026/1/receipt.jpg", big to "attachments/2026/1/video.mp4"))
			a.sql.exec("INSERT INTO attachment (entry_id, kind, rel_path, mime, created_utc_ms, uid) VALUES (1, 'RECEIPT', ?, 'image/jpeg', 1, ?)", path, uid)
		val r = sync(a)
		assertEquals("receipt", String(server.files.getValue(att)))
		assertEquals(JsonPrimitive(true), server.records["attachment" to att]!!.fields["hasFile"])
		/* above the server's limit (1 MB here): not sent, reported */
		assertNull(server.files[big])
		assertTrue(r.errors.any { big in it && "larger" in it }, r.errors.toString())
		assertEquals(1L, a.one("SELECT has_file FROM attachment WHERE uid = ?", att))
		val b = phone()
		sync(b)
		assertEquals("", b.one("SELECT rel_path FROM attachment WHERE uid = ?", att))
		sync(b, downloads = true)
		val path = b.one("SELECT rel_path FROM attachment WHERE uid = ?", att) as String
		assertEquals("receipt", String(b.stored.getValue(path)))
		/* the file's path is the phone's own business: nothing to push */
		assertEquals(0L, b.one("SELECT COUNT(*) FROM sync_change"))
		assertEquals(e, b.one("SELECT t.uid FROM time_entry t JOIN attachment a ON a.entry_id = t.id WHERE a.uid = ?", att))
	}

	@Test
	fun centralRecordsAreMarkedAndOnlyManagersChangeThem() {
		val central = SyncIds.random()
		server.put("company", central, mapOf("name" to JsonPrimitive("Acme"), "archived" to JsonPrimitive(false), "color" to JsonNull, "externalCode" to JsonNull, "position" to JsonNull), central = true)
		val user = phone(canEditCentral = false)
		val mine = company(user, "Mia")
		sync(user)
		assertEquals(1L, user.one("SELECT central FROM company WHERE uid = ?", central))
		assertEquals(0L, user.one("SELECT central FROM company WHERE uid = ?", mine))
		/* a user's own order of the list stays on the phone */
		user.sql.exec("UPDATE company SET sort_position = 3 WHERE uid = ?", central)
		sync(user)
		assertEquals(JsonNull, server.records["company" to central]!!.fields["position"])
		assertEquals(0L, user.one("SELECT COUNT(*) FROM sync_change"))
		val manager = phone(canEditCentral = true)
		sync(manager)
		manager.sql.exec("UPDATE company SET name = 'Acme S.p.A.' WHERE uid = ?", central)
		sync(manager)
		assertEquals(JsonPrimitive("Acme S.p.A."), server.records["company" to central]!!.fields["name"])
		sync(user)
		assertEquals("Acme S.p.A.", user.one("SELECT name FROM company WHERE uid = ?", central))
	}

	@Test
	fun overlappingSegmentsAreMarkedToReviewEverywhere() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		val seg = "INSERT INTO segment (entry_id, kind, start_utc_ms, end_utc_ms, zone_id, source, uid) VALUES (1, 'WORK', ?, ?, 'Europe/Rome', 'MANUAL', ?)"
		val late = SyncIds.random()
		a.sql.exec(seg, 0L, 3_600_000L, SyncIds.random())
		a.sql.exec(seg, 1_800_000L, 5_400_000L, late)
		sync(a)
		assertEquals(1L, a.one("SELECT needs_review FROM time_entry WHERE uid = ?", e))
		assertEquals(JsonPrimitive(true), server.records["entry" to e]!!.fields["needsReview"])
		a.sql.exec("UPDATE segment SET start_utc_ms = 3600000 WHERE uid = ?", late)
		sync(a)
		assertEquals(0L, a.one("SELECT needs_review FROM time_entry WHERE uid = ?", e))
		assertEquals(JsonPrimitive(false), server.records["entry" to e]!!.fields["needsReview"])
	}

	@Test
	fun aRecordWhoseUidIsNotAPlainTokenIsRefused() {
		val b = phone()
		server.put("company", "../../etc/x", mapOf("name" to JsonPrimitive("Evil"), "archived" to JsonPrimitive(false)))
		val ok = SyncIds.random()
		server.put("company", ok, mapOf("name" to JsonPrimitive("Good"), "archived" to JsonPrimitive(false)))
		val r = sync(b)
		assertEquals("Good", b.one("SELECT name FROM company WHERE uid = ?", ok))
		assertEquals(0L, b.one("SELECT COUNT(*) FROM company WHERE name = 'Evil'"))
		assertTrue(r.errors.any { "uid refused" in it }, r.errors.toString())
	}

	@Test
	fun aRefusedChangeIsListedAndCanBeDiscarded() {
		val a = phone()
		val acme = company(a, "Acme")
		sync(a)
		server.refuse += acme
		a.sql.exec("UPDATE company SET name = 'Rinominata' WHERE uid = ?", acme)
		/* reported once, not once per round */
		assertEquals(1, sync(a).errors.size)
		assertEquals(listOf(listOf<Any?>("company", acme, "forbidden")), a.sql.rows("SELECT type, uid, message FROM sync_error"))
		/* kept for the next try */
		assertEquals(1L, a.one("SELECT COUNT(*) FROM sync_change"))
		runBlocking { a.db.run { it.discard("company", acme) } }
		assertEquals("Acme", a.one("SELECT name FROM company WHERE uid = ?", acme))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_error"))
		assertEquals(null, a.sql.rows("SELECT last_error FROM sync_state")[0][0])
	}

	/* a server migrated to 1.0 still sends the scope exits of the removed types (todo, absence): skipped, the pull goes on */
	@Test
	fun aGoneRecordOfAnUnknownTypeIsSkipped() {
		val a = phone()
		company(a, "Acme")
		sync(a)
		server.gone += "todo" to SyncIds.random()
		server.put("company", SyncIds.random(), mapOf("name" to JsonPrimitive("Beta"), "archived" to JsonPrimitive(false)))
		sync(a)
		assertEquals(server.rev, a.one("SELECT cursor FROM sync_state") as Long)
		assertEquals(null, a.one("SELECT last_error FROM sync_state"))
		assertEquals(1L, a.one("SELECT COUNT(*) FROM company WHERE name = 'Beta'"))
	}

	/*
	 * A phone of 1.0.0-alfa-1 or alfa-2 (schema 22 already, so no migration
	 * runs at the update) never had sync_realign_dirty, which every pulled or
	 * gone record now strikes off: opening the database (SyncSchema.onOpen,
	 * Room's callback at every open) creates it before the first sync.
	 */
	@Test
	fun aDatabaseOfAnAlfaWithoutTheDirtyTableSyncsOnceOpened() {
		val a = phone()
		company(a, "Acme")
		sync(a)
		a.sql.exec("DROP TABLE sync_realign_dirty")
		server.put("company", SyncIds.random(), mapOf("name" to JsonPrimitive("Beta"), "archived" to JsonPrimitive(false)))
		/* without the open the pull would fail on the missing table */
		assertFailsWith<Exception> { sync(a) }
		SyncSchema.onOpen(a.sql)
		server.gone += "company" to SyncIds.random()
		sync(a)
		assertEquals(null, a.one("SELECT last_error FROM sync_state"))
		assertEquals(server.rev, a.one("SELECT cursor FROM sync_state") as Long)
		assertEquals(1L, a.one("SELECT COUNT(*) FROM company WHERE name = 'Beta'"))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_realign_dirty"))
	}

	@Test
	fun revokedStopsTheSync() {
		val a = phone()
		company(a, "Acme")
		sync(a)
		server.revoked = true
		assertFailsWith<SyncRevoked> { sync(a) }
		assertEquals("revoked", a.one("SELECT last_error FROM sync_state"))
		/* the cursor stays where the last good sync left it */
		assertEquals(server.rev, a.one("SELECT cursor FROM sync_state") as Long)
	}

	@Test
	fun anIncompatibleServerStopsTheSyncAndKeepsTheData() {
		val a = phone()
		company(a, "Acme")
		sync(a)
		company(a, "Beta")
		server.incompatible = "app_too_old"
		val e = assertFailsWith<SyncIncompatible> { sync(a) }
		assertEquals("app_too_old", e.code)
		assertEquals("incompatible: app_too_old", a.one("SELECT last_error FROM sync_state"))
		/* the change waits for the update */
		assertEquals(1L, a.one("SELECT COUNT(*) FROM sync_change"))
		server.incompatible = null
		sync(a)
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
	}

	/* a tombstone of the server, as a delete made on the web */
	private fun deleteThere(type: String, uid: String) = server.records.getValue(type to uid).let { it.deleted = true; it.rev = ++server.rev }

	private fun segment(p: Phone, entry: String, start: Long, end: Long?, planned: Boolean = false): String {
		val uid = SyncIds.random()
		p.sql.exec(
			"INSERT INTO segment (entry_id, kind, start_utc_ms, end_utc_ms, zone_id, source, uid, planned) VALUES ((SELECT id FROM time_entry WHERE uid = ?), 'WORK', ?, ?, 'Europe/Rome', 'MANUAL', ?, ?)",
			entry, start, end, uid, if (planned) 1 else 0,
		)
		return uid
	}

	/* issue #199: master data in use deleted on the server (a foreign key refused the delete, and every later sync stopped there) */
	@Test
	fun masterDataInUseDeletedOnTheServerStaysArchived() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		val client = SyncIds.random()
		a.sql.exec("INSERT INTO client (company_id, name, archived, uid, central) VALUES (1, 'Rossi', 0, ?, 1)", client)
		val contact = SyncIds.random()
		a.sql.exec("INSERT INTO contact (client_id, name, uid) VALUES (1, 'Anna', ?)", contact)
		val role = SyncIds.random()
		a.sql.exec("INSERT INTO role (name, archived, uid) VALUES ('Tecnico', 0, ?)", role)
		a.sql.exec("UPDATE time_entry SET client_id = 1, role_id = 1, contact_id = 1")
		sync(a)
		for ((t, u) in listOf("contact" to contact, "client" to client, "role" to role, "company" to acme)) deleteThere(t, u)
		server.put("company", SyncIds.random(), mapOf("name" to JsonPrimitive("Beta"), "archived" to JsonPrimitive(false)))
		assertEquals(emptyList(), sync(a).errors)
		assertEquals(server.rev, a.one("SELECT cursor FROM sync_state"))
		assertEquals(1L, a.one("SELECT COUNT(*) FROM company WHERE name = 'Beta'"))
		assertEquals(listOf(listOf<Any?>(1L, 1L, 1L, 1L)), a.sql.rows("SELECT company_id, client_id, role_id, contact_id FROM time_entry WHERE uid = ?", e))
		for (t in listOf("company", "client", "role"))
			assertEquals(1L, a.one("SELECT archived FROM $t WHERE uid IN (?, ?, ?)", acme, client, role), t)
		assertEquals(0L, a.one("SELECT central FROM client"))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_shadow WHERE type IN ('client', 'role', 'contact')"))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
		/* the answer to a push is the tombstone: the same */
		a.sql.exec("UPDATE company SET archived = 0, color = 5 WHERE uid = ?", acme)
		server.tombstones = true
		sync(a)
		assertEquals(1L, a.one("SELECT archived FROM company WHERE uid = ?", acme))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
	}

	/* what used it goes in the same pull, after it: it goes too */
	@Test
	fun masterDataDeletedBeforeWhatUsedItGoesInTheEnd() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		sync(a)
		deleteThere("company", acme)
		deleteThere("entry", e)
		sync(a)
		assertEquals(0L, a.one("SELECT COUNT(*) FROM company"))
	}

	/* issue #199: a first sync cut by the network never sent what the phone had */
	@Test
	fun aFirstSyncInterruptedStartsAgain() {
		val a = phone()
		val acme = company(a, "Acme")
		entry(a, acme, "Patching")
		val broken = object : SyncTransport by server {
			override suspend fun send(method: String, path: String, body: String?): SyncTransport.Reply = throw java.io.IOException("Unable to resolve host")
		}
		assertFailsWith<java.io.IOException> { runBlocking { SyncEngine(a.db, broken).sync() } }
		assertEquals("network: Unable to resolve host", a.one("SELECT last_error FROM sync_state"))
		/* and cut again after the pull: the seed is there, the push is not */
		val half = object : SyncTransport by server {
			override suspend fun send(method: String, path: String, body: String?): SyncTransport.Reply =
				if (path == "sync/push") throw java.io.IOException("cut") else server.send(method, path, body)
		}
		assertFailsWith<java.io.IOException> { runBlocking { SyncEngine(a.db, half).sync() } }
		assertEquals(2, sync(a).pushed)
		assertEquals(2, server.records.size)
		assertEquals(null, a.one("SELECT last_error FROM sync_state"))
	}

	/* a pairing renewed with the same server and user (SyncDao.resumeServer): the changes not sent win over the server's older values */
	@Test
	fun theFirstSyncKeepsChangesNotSentYet() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		sync(a)
		a.sql.exec("UPDATE time_entry SET activity = 'here' WHERE uid = ?", e)
		server.records.getValue("entry" to e).let { it.fields["notes"] = JsonPrimitive("there"); it.rev = ++server.rev }
		a.sql.exec("UPDATE sync_state SET cursor = 0, last_sync_utc_ms = NULL")
		a.sql.exec("DELETE FROM sync_shadow WHERE NOT EXISTS (SELECT 1 FROM sync_change c WHERE c.type = sync_shadow.type AND c.uid = sync_shadow.uid)")
		sync(a)
		assertEquals(listOf(listOf<Any?>("here", "there")), a.sql.rows("SELECT activity, notes FROM time_entry"))
		assertEquals(JsonPrimitive("here"), server.records["entry" to e]!!.fields["activity"])
		/* the server emptied meanwhile: the whole record goes up, not the field changed */
		a.sql.exec("UPDATE time_entry SET activity = 'again' WHERE uid = ?", e)
		a.sql.exec("UPDATE sync_state SET cursor = 0, last_sync_utc_ms = NULL")
		server.records.clear()
		assertEquals(emptyList(), sync(a).errors)
		assertEquals(a.records.read("entry", e)!!["createdUtcMs"], server.records["entry" to e]!!.fields["createdUtcMs"])
	}

	/* issue #199: an unexpected failure is named, whatever it is */
	@Test
	fun anUnexpectedFailureIsRecorded() {
		val a = phone()
		company(a, "Acme")
		val odd = object : SyncTransport by server {
			override suspend fun send(method: String, path: String, body: String?): SyncTransport.Reply = throw IllegalStateException("odd")
		}
		assertFailsWith<IllegalStateException> { runBlocking { SyncEngine(a.db, odd).sync() } }
		assertEquals("IllegalStateException: odd", a.one("SELECT last_error FROM sync_state"))
	}

	/* the answer to a push names a record this phone does not have: an error of that record, the sync goes on */
	@Test
	fun anAnswerThatCannotBeStoredIsAnError() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		sync(a)
		server.records.getValue("entry" to e).fields["clientUid"] = JsonPrimitive(SyncIds.random())
		a.sql.exec("UPDATE time_entry SET notes = 'x' WHERE uid = ?", e)
		company(a, "Beta")
		assertTrue(sync(a).errors.isNotEmpty())
		assertEquals(1L, a.one("SELECT COUNT(*) FROM sync_error WHERE uid = ?", e))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
		assertEquals("x", a.one("SELECT notes FROM time_entry WHERE uid = ?", e))
		assertTrue(server.records.values.any { it.fields["name"] == JsonPrimitive("Beta") })
	}

	/* the client comes a page after the activity that names it */
	@Test
	fun aRecordWaitsForWhatItNeedsAcrossPages() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		sync(a)
		server.records.getValue("company" to acme).rev = ++server.rev
		server.page = 1
		val b = phone()
		assertEquals(emptyList(), sync(b).errors)
		assertEquals(1L, b.one("SELECT COUNT(*) FROM time_entry WHERE uid = ?", e))
	}

	/* issue #199, P2: the server restored from a backup gets back what it lost, and its old values do not come here */
	@Test
	fun aServerRestoredFromABackupGetsEverythingBack() {
		for (answers409 in listOf(true, false)) {
			server.records.clear()
			server.rev = 0
			val a = phone()
			val acme = company(a, "Acme")
			val e = entry(a, acme, "Patching")
			sync(a)
			val old = server.records.getValue("entry" to e).fields.toMap()
			val rev = server.rev
			a.sql.exec("UPDATE time_entry SET activity = 'more', notes = 'work' WHERE uid = ?", e)
			val later = entry(a, acme, "later")
			val s = segment(a, later, 0, 1000)
			sync(a)
			/* restored: the record as it was, the later ones unknown, the revision back */
			server.records.remove("entry" to later)
			server.records.remove("segment" to s)
			server.put("entry", e, old)
			server.rev = rev
			server.records.getValue("entry" to e).rev = rev
			server.cursorAhead = answers409
			/* seen only at the pull: the head was asked before */
			if (answers409) server.headRev = 1_000
			a.sql.exec("UPDATE time_entry SET locality = 'Roma' WHERE uid = ?", later)
			val gone = segment(a, later, 5000, 6000)
			a.sql.exec("DELETE FROM segment WHERE uid = ?", gone)
			val r = sync(a)
			server.headRev = null
			assertEquals("more", a.one("SELECT activity FROM time_entry WHERE uid = ?", e))
			assertEquals(JsonPrimitive("work"), server.records["entry" to e]!!.fields["notes"])
			assertEquals(JsonPrimitive("Roma"), server.records["entry" to later]!!.fields["locality"])
			assertEquals(false, server.records["segment" to s]!!.deleted)
			assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"), r.errors.toString())
			assertTrue(a.one("SELECT cursor FROM sync_state") as Long <= server.rev)
		}
	}

	/* issue #199, P6: a to-do given to someone else after it was started here offline */
	@Test
	fun workStartedOnAReassignedToDoIsKept() {
		val a = phone()
		val acme = company(a, "Acme")
		val e = entry(a, acme, "Patching")
		a.sql.exec("UPDATE time_entry SET status = 'TODO', external_key = 'K1' WHERE uid = ?", e)
		val plan = segment(a, e, 0, 1000, planned = true)
		sync(a)
		a.sql.exec("DELETE FROM segment WHERE uid = ?", plan)
		a.sql.exec("UPDATE time_entry SET status = 'RUNNING', mode = 'WORK' WHERE uid = ?", e)
		val s = segment(a, e, 0, null)
		/* reassigned meanwhile: the records are no longer this user's, the children first */
		server.refuse += listOf(e, plan, s)
		server.gone += listOf("segment" to plan, "entry" to e)
		server.records.remove("entry" to e)
		server.records.remove("segment" to plan)
		sync(a)
		val kept = a.one("SELECT uid FROM time_entry") as String
		assertTrue(kept != e)
		assertEquals(1L, a.one("SELECT COUNT(*) FROM segment WHERE planned = 0 AND uid != ?", s))
		assertEquals(JsonPrimitive("RUNNING"), server.records["entry" to kept]!!.fields["status"])
		assertEquals(JsonPrimitive(kept), server.records.entries.single { it.key.first == "segment" }.value.fields["entryUid"])
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
		assertEquals(emptyList(), sync(a).errors)
		assertEquals(1L, a.one("SELECT COUNT(*) FROM time_entry"))
	}

	/* without work of this phone it goes, as before */
	@Test
	fun aReassignedToDoWithoutWorkGoes() {
		val a = phone()
		val e = entry(a, company(a, "Acme"), "Patching")
		sync(a)
		a.sql.exec("UPDATE time_entry SET notes = 'x' WHERE uid = ?", e)
		server.refuse += e
		server.gone += "entry" to e
		sync(a)
		assertEquals(0L, a.one("SELECT COUNT(*) FROM time_entry"))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
	}

	/* P1: the server marks an entry whose open segment it ended; nothing overlaps, the mark must reach the user */
	@Test
	fun theServersMarkToReviewStaysUntilTheSegmentsAreChanged() {
		val a = phone()
		val e = entry(a, company(a, "Acme"), "Patching")
		val s = segment(a, e, 0, 1000)
		sync(a)
		server.records.getValue("entry" to e).let { it.fields["needsReview"] = JsonPrimitive(true); it.rev = ++server.rev }
		sync(a)
		sync(a)
		assertEquals(1L, a.one("SELECT needs_review FROM time_entry"))
		a.sql.exec("UPDATE segment SET end_utc_ms = 2000 WHERE uid = ?", s)
		sync(a)
		assertEquals(0L, a.one("SELECT needs_review FROM time_entry"))
		assertEquals(JsonPrimitive(false), server.records["entry" to e]!!.fields["needsReview"])
	}

	/* more changes refused than a push holds: those after them go all the same */
	@Test
	fun refusedChangesDoNotKeepTheOthersWaiting() {
		val a = phone()
		sync(a)
		repeat(500) { server.refuse += company(a, "No $it") }
		val yes = company(a, "Yes")
		sync(a)
		assertTrue("company" to yes in server.records)
	}

	@Test
	fun discardNeverFailsOnMasterDataInUse() {
		val a = phone()
		val acme = company(a, "Acme")
		server.refuse += acme
		entry(a, acme, "Patching")
		sync(a)
		assertEquals(false, runBlocking { a.db.run { it.discard("company", acme) } })
		assertEquals(1L, a.one("SELECT COUNT(*) FROM time_entry"))
	}

	/* ---------------------------------------------------------------- two nodes on one activity (reconcile.py of the PC library) */

	private fun edit(type: String, uid: String, vararg fields: Pair<String, Any?>) = server.records.getValue(type to uid).let { r ->
		fields.forEach { (k, v) -> r.fields[k] = when (v) { null -> JsonNull; is Number -> JsonPrimitive(v); is Boolean -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) } }
		r.rev = ++server.rev
	}

	/* an activity RUNNING on both sides with work open since 1000; its uid and the segment's */
	private fun runningThere(a: Phone): Pair<String, String> {
		val e = entry(a, company(a, "Acme"), "Patching")
		a.sql.exec("UPDATE time_entry SET status = 'RUNNING', mode = 'WORK' WHERE uid = ?", e)
		val s = segment(a, e, 1000, null)
		server.rules = true
		sync(a)
		assertEquals(JsonPrimitive("WORK"), server.records["entry" to e]!!.fields["mode"])
		return e to s
	}

	/* the segments of [e] on the server, by start: "KIND start-end" */
	private fun there(e: String) = server.records.filter { (k, r) -> k.first == "segment" && !r.deleted && r.fields["entryUid"] == JsonPrimitive(e) }.values
		.sortedBy { it.fields["startUtcMs"]!!.jsonPrimitive.content.toLong() }
		.map { r -> r.fields["kind"]!!.jsonPrimitive.content + " " + r.fields["startUtcMs"]!!.jsonPrimitive.content + "-" + r.fields["endUtcMs"]!!.let { if (it is JsonNull) "" else it.jsonPrimitive.content } }

	private fun settled(a: Phone) {
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_change"))
		assertEquals(0L, a.one("SELECT COUNT(*) FROM sync_error"))
		assertNull(a.one("SELECT last_error FROM sync_state"))
	}

	/* switched to a pause here at [at], offline */
	private fun switchHere(a: Phone, e: String, s: String, kind: String, at: Long) {
		a.sql.exec("UPDATE segment SET end_utc_ms = ? WHERE uid = ?", at, s)
		a.sql.exec("UPDATE segment SET kind = ? WHERE uid = ?", kind, segment(a, e, at, null))
		a.sql.exec("UPDATE time_entry SET mode = ? WHERE uid = ?", kind, e)
	}

	@Test
	fun aSwitchSentAfterTheClosingElsewhereSettles() {
		val a = phone()
		val (e, s) = runningThere(a)
		switchHere(a, e, s, "PAUSE", 2000)
		edit("segment", s, "endUtcMs" to 3000)
		edit("entry", e, "status" to "CLOSED", "mode" to null, "closedUtcMs" to 3000)
		val r = sync(a)
		assertEquals(emptyList(), r.errors)
		assertEquals(listOf("WORK 1000-2000", "PAUSE 2000-3000"), there(e))
		val now = server.records.getValue("entry" to e).fields
		assertEquals(listOf("CLOSED", "null", "3000", "true"), listOf("status", "mode", "closedUtcMs", "needsReview").map { now[it]!!.let { v -> if (v is JsonNull) "null" else v.jsonPrimitive.content } })
		assertEquals(a.records.read("entry", e), JsonObject(now.filterKeys { it in a.records.read("entry", e)!! }))
		settled(a)
	}

	/* work begun here after the closing keeps its time; the end given there to the segment before holds; a pause after it goes */
	@Test
	fun workAfterTheClosingElsewhereIsKept() {
		for (kind in listOf("TRAVEL", "PAUSE")) {
			val a = phone()
			val (e, s) = runningThere(a)
			switchHere(a, e, s, kind, 5000)
			edit("segment", s, "endUtcMs" to 3000)
			edit("entry", e, "status" to "CLOSED", "mode" to null, "closedUtcMs" to 3000)
			sync(a)
			val left = there(e)
			assertEquals("WORK 1000-3000", left.first())
			if (kind == "TRAVEL")
				assertTrue(left.size == 2 && left[1].startsWith("TRAVEL 5000-1"), "$left")
			else
				assertEquals(1, left.size)
			assertEquals("CLOSED", a.one("SELECT status FROM time_entry WHERE uid = ?", e))
			assertEquals(1L, a.one("SELECT needs_review FROM time_entry WHERE uid = ?", e))
			settled(a)
			server.records.clear()
		}
	}

	@Test
	fun ofTwoOpenSegmentsTheLatestStaysOpen() {
		val a = phone()
		val (e, s) = runningThere(a)
		switchHere(a, e, s, "TRAVEL", 2000)
		edit("segment", s, "endUtcMs" to 2500)
		val other = SyncIds.random()
		server.put("segment", other, server.records.getValue("segment" to s).fields + mapOf("kind" to JsonPrimitive("PAUSE"), "startUtcMs" to JsonPrimitive(2500), "endUtcMs" to JsonNull))
		edit("entry", e, "mode" to "PAUSE")
		sync(a)
		assertEquals(listOf("WORK 1000-2000", "TRAVEL 2000-2500", "PAUSE 2500-"), there(e))
		assertEquals("RUNNING" to "PAUSE", a.one("SELECT status FROM time_entry WHERE uid = ?", e) to a.one("SELECT mode FROM time_entry WHERE uid = ?", e))
		assertEquals(1L, a.one("SELECT needs_review FROM time_entry WHERE uid = ?", e))
		settled(a)
	}

	@Test
	fun aStartWinsOverAPlanAddedElsewhere() {
		val a = phone()
		val e = entry(a, company(a, "Acme"), "Patching")
		a.sql.exec("UPDATE time_entry SET status = 'TODO' WHERE uid = ?", e)
		val plan = segment(a, e, 9000, 9900, planned = true)
		server.rules = true
		sync(a)
		a.sql.exec("DELETE FROM segment WHERE uid = ?", plan)
		segment(a, e, 1000, null)
		a.sql.exec("UPDATE time_entry SET status = 'RUNNING', mode = 'WORK' WHERE uid = ?", e)
		server.put("segment", SyncIds.random(), server.records.getValue("segment" to plan).fields + mapOf("startUtcMs" to JsonPrimitive(9900), "endUtcMs" to JsonPrimitive(9950)))
		assertEquals(emptyList(), sync(a).errors)
		assertEquals(listOf("WORK 1000-"), there(e))
		/* no time changed: nothing to check */
		assertEquals(0L, a.one("SELECT needs_review FROM time_entry WHERE uid = ?", e))
		settled(a)
	}

	/* the server keeps a company in use: it comes back here */
	@Test
	fun aRefusedDeleteOfMasterDataPutsItBack() {
		val a = phone()
		val acme = company(a, "Acme")
		sync(a)
		a.sql.exec("DELETE FROM company WHERE uid = ?", acme)
		server.inUse += acme
		assertEquals(emptyList(), sync(a).errors)
		assertEquals("Acme", a.one("SELECT name FROM company WHERE uid = ?", acme))
		settled(a)
	}

	/* a page may start with a record whose revision is past its cursor; held, it must not move the cursor over the pages between */
	@Test
	fun aRecordAheadOfItsPageDoesNotMoveTheCursor() {
		val a = phone()
		val acme = company(a, "Acme")
		val old = entry(a, acme, "old")
		sync(a)
		a.sql.exec("UPDATE sync_state SET realign = 1, cursor = 0")
		a.sql.exec("DELETE FROM sync_shadow")
		val base = server.records.getValue("entry" to old).fields
		val between = SyncIds.random()
		server.put("entry", between, base + ("activity" to JsonPrimitive("between")))
		val bad = SyncIds.random()
		server.put("entry", bad, base + ("companyUid" to JsonPrimitive(SyncIds.random())))
		server.page = 1
		server.early = listOf("entry" to bad)
		/* the network goes after the first page */
		var pulls = 0
		val cut = object : SyncTransport by server {
			override suspend fun send(method: String, path: String, body: String?): SyncTransport.Reply {
				if (path.startsWith("sync/pull") && ++pulls > 1) throw java.io.IOException("cut")
				return server.send(method, path, body)
			}
		}
		assertFailsWith<java.io.IOException> { runBlocking { SyncEngine(a.db, cut, files = a.files).sync() } }
		assertTrue(a.one("SELECT cursor FROM sync_state") as Long <= server.records.getValue("entry" to old).rev)
	}
}
