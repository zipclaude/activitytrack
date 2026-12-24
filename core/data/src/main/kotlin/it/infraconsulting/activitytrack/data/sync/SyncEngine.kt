/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.data.sync

import it.infraconsulting.activitytrack.domain.sync.SyncIds
import it.infraconsulting.activitytrack.domain.sync.WireVersion
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/* The server, as the engine sees it: paths of api/v1, the device token added by the implementation. */
interface SyncTransport {
	class Reply(val status: Int, val body: String)

	suspend fun send(method: String, path: String, body: String? = null): Reply

	/* PUT of a file (issue #116); the answer is JSON */
	suspend fun upload(path: String, bytes: ByteArray, mime: String, sha256: String): Reply

	/* GET of a file: its bytes, null with the status when the server has none */
	suspend fun download(path: String): Pair<Int, ByteArray?>
}

/* The attachments' files in the data folder (issue #116); absent without a data folder. */
interface SyncFiles {
	suspend fun read(relPath: String): ByteArray?

	/* stores a downloaded file of an attachment of entry [entryId]; returns its relative path */
	suspend fun write(entryId: Long, uid: String, mime: String, bytes: ByteArray): String
}

/* A transaction on the database, with the sync's view of it. */
interface SyncDb {
	suspend fun <T> run(block: (SyncStore) -> T): T
}

/* the server revoked this phone (401): the sync stops until it is paired again */
class SyncRevoked : Exception("revoked")

class SyncFailed(message: String) : Exception(message)

/* the server does not speak this app's schema (426, SYNC.md §12): [code] says which side to update */
class SyncIncompatible(val code: String) : Exception(code) {
	companion object {
		fun of(body: String): SyncIncompatible = SyncIncompatible(
			runCatching { Json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: WireVersion.APP_TOO_OLD,
		)
	}
}

/* the pull's cursor is after the server's last revision (409): the server was restored from a backup */
private class CursorAhead : Exception("cursor_ahead")

/*
 * One sync with ActivityTrack Web (issue #114, server SYNC.md §5, §7): the
 * first time a full pull, adoption and the push of everything the phone
 * has; then push what changed here and pull what changed there. Network
 * calls happen between transactions, never inside one.
 */
class SyncEngine(
	private val db: SyncDb,
	private val server: SyncTransport,
	private val now: () -> Long = System::currentTimeMillis,
	private val files: SyncFiles? = null,
	/* files are downloaded now (unmetered network, or asked for) */
	private val downloads: Boolean = false,
	/* the source of trust of a realignment (issue #176): the server when a policy it signed is in force here */
	private val authority: SyncAuthority = SyncAuthority.PHONE,
) {
	/* [dropped]: the activities whose local change the realignment could not apply (a ghost, issue #176), for a notice */
	class Result(val pushed: Int, val pulled: Int, val errors: List<String>, val dropped: List<String> = emptyList())

	private val json = Json { ignoreUnknownKeys = true }

	suspend fun sync(): Result {
		val errors = ArrayList<String>()
		/* what the last push refused: a round may settle what the one before it could not */
		var refused = emptyList<String>()
		var offset = 0L
		var pulled = 0
		try {
			db.run { it.clearErrors() }
			/*
			 * The first sync, or the first after a migration of the data (the
			 * realignment of ACTIVITY-MODEL.md 6: the migration reset the cursor and
			 * dropped the shadows, so the server's version wins for every record it
			 * has, except those still logged: changes not synced before the
			 * migration and made since, whose local version wins and is pushed;
			 * for those the migration kept their shadows in wire 3, so only the
			 * fields changed here win).
			 */
			var state = db.run { it.state() }
			val head = call("GET", "sync/head")
			val rev = head["rev"]?.jsonPrimitive?.longOrNull
			if (rev != null && rev < state.cursor) {
				/* restored from a backup: before any push, whose answers would bring its old values */
				restart(state)
				state = db.run { it.state() }
				if (state.lastSyncUtcMs != null && !state.realign)
					pulled += pull(errors) { offset = it }
			}
			var dropped = emptyList<String>()
			var first = emptySet<Pair<String, String>>()
			if (state.realign) {
				db.run { it.enable() }
				val r = realign(errors) { offset = it }
				pulled += r.pulled
				dropped = r.dropped
				first = r.first
			} else if (!state.enabled || state.lastSyncUtcMs == null) {
				/*
				 * The first sync, or the first one again when it did not get to
				 * the end (issue #199): changes made meanwhile are kept, whole
				 * when the server does not have the record.
				 */
				db.run {
					it.enable()
					it.setCursor(0)
					it.realignBegin()
				}
				pull(errors) { offset = it }.also { pulled += it }
				db.run {
					it.unsentBases()
					it.seed()
					it.realigned()
				}
			}
			var pushed = 0
			/* the deletes and key removals of the realignment first: the server's unique key never refuses what follows */
			if (first.isNotEmpty())
				pushed += push(errors, first) { offset = it }
			/* a pull may log changes of its own (adoption): they go out in the same sync */
			db.run { it.reviewed() }
			var restarted = false
			for (round in 1..4) {
				val refusedNow = ArrayList<String>()
				val out = push(refusedNow) { offset = it }
				refused = refusedNow
				val came = try {
					pull(errors) { offset = it }
				} catch (e: CursorAhead) {
					if (restarted) throw SyncFailed("HTTP 409 on sync/pull")
					restarted = true
					restart(state)
					pulled += pull(errors) { offset = it }
					continue
				}
				pushed += out
				pulled += came
				/* two nodes at work on one activity: both sides are here now */
				val settled = db.run { it.settle() }
				/* a merge may leave overlapping segments: the mark travels too */
				db.run { it.review() }
				/* only refused changes left: another round would send them again */
				if (db.run { it.pending(1).isEmpty() } || (out == 0 && came == 0 && !settled)) break
			}
			errors += refused
			/* the data are through, whatever happens to the files */
			db.run { it.finished(offset, errors.firstOrNull()) }
			files?.let {
				transferFiles(it, (head["filesMaxMb"]?.jsonPrimitive?.longOrNull ?: 25L) * 1024 * 1024, errors)
				db.run { store -> store.finished(offset, errors.firstOrNull()) }
			}
			return Result(pushed, pulled, errors, dropped)
		} catch (e: SyncRevoked) {
			db.run { it.failed("revoked") }
			throw e
		} catch (e: SyncIncompatible) {
			db.run { it.failed("incompatible: ${e.code}") }
			throw e
		} catch (e: SyncFailed) {
			db.run { it.failed(e.message ?: "error") }
			throw e
		} catch (e: CursorAhead) {
			/* while realigning: from the start at the next sync */
			db.run {
				it.setCursor(0)
				it.failed("HTTP 409 on sync/pull")
			}
			throw SyncFailed("HTTP 409 on sync/pull")
		} catch (e: java.util.concurrent.CancellationException) {
			throw e
		} catch (e: Exception) {
			/* the network, or a defect: never a sync that stops without saying why (issue #199) */
			db.run { it.failed(if (e is java.io.IOException) "network: ${e.message}" else "${e.javaClass.simpleName}: ${e.message}") }
			throw e
		}
	}

	/* the server lost its latest revisions: everything here is sent again; a sync not finished yet just starts over */
	private suspend fun restart(state: SyncStore.State) = db.run {
		if (state.realign || state.lastSyncUtcMs == null) it.setCursor(0) else it.restart()
	}

	private suspend fun call(method: String, path: String, body: String? = null): JsonObject {
		val reply = server.send(method, path, body)
		if (reply.status == 401) throw SyncRevoked()
		if (reply.status == 426) throw SyncIncompatible.of(reply.body)
		if (reply.status == 409 && path.startsWith("sync/pull")) throw CursorAhead()
		if (reply.status != 200) throw SyncFailed("HTTP ${reply.status} on $path")
		return runCatching { json.parseToJsonElement(reply.body).jsonObject }.getOrNull() ?: throw SyncFailed("bad answer on $path")
	}

	private fun offsetOf(answer: JsonObject): Long? = answer["serverTime"]?.jsonPrimitive?.longOrNull?.let { it - now() }

	/* pushes every pending change ([only]: of those records), 500 at a time; returns how many the server took */
	private suspend fun push(errors: MutableList<String>, only: Set<Pair<String, String>>? = null, offset: (Long) -> Unit): Int {
		var taken = 0
		/* refused in this push: they stay in the log and do not keep the ones after them waiting */
		val refused = HashSet<Pair<String, String>>()
		repeat(MAX_ROUNDS) {
			val batch = db.run { store ->
				store.pending(BATCH, only, refused).mapNotNull { p ->
					val change = try {
						store.change(p)
					} catch (e: RuntimeException) {
						/* a value here that cannot travel: an error of that record, not of the sync */
						store.recordError(p.type, p.uid, e.message.orEmpty())
						errors += "${p.type} ${p.uid}: ${e.message}"
						refused += p.type to p.uid
						return@mapNotNull null
					}
					if (change == null) store.skip(p)
					change?.let { p to it }
				}
			}
			if (batch.isEmpty()) return taken
			val body = JsonObject(mapOf("deviceTime" to JsonPrimitive(now()), "changes" to JsonArray(batch.map { it.second })))
			val answer = call("POST", "sync/push", body.toString())
			offsetOf(answer)?.let(offset)
			val results = answer["results"]?.jsonArray ?: throw SyncFailed("push answer without results")
			if (results.size != batch.size) throw SyncFailed("push answer: ${results.size} results for ${batch.size} changes")
			val failed = db.run { store ->
				batch.zip(results).mapNotNull { (b, r) -> store.pushed(b.first, r.jsonObject)?.also { refused += b.first.type to b.first.uid } }
			}
			errors += failed
			taken += batch.size - failed.size
		}
		return taken
	}

	/* pulls everything after the cursor; returns how many records came or went */
	private suspend fun pull(errors: MutableList<String>, offset: (Long) -> Unit): Int {
		var count = 0
		/* the records that point at one not here yet, tried again at every page: what they need may come in a later one */
		var held = emptyList<Pair<JsonObject, String>>()
		val kept = LinkedHashSet<Pair<String, String>>()
		for (page in 1..MAX_ROUNDS * 20) {
			val cursor = db.run { it.state().cursor }
			val answer = call("GET", "sync/pull?cursor=$cursor&limit=$BATCH")
			offsetOf(answer)?.let(offset)
			val records = answer["records"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
			val gone = answer["gone"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
			val next = answer["cursor"]?.jsonPrimitive?.longOrNull ?: throw SyncFailed("pull answer without cursor")
			held = db.run { store ->
				/* a newer version of a record held replaces it */
				val sent = (records + gone).map { it.id() }.toSet()
				var left = held.map { it.first }.filter { it.id() !in sent } + records
				var failures = emptyList<Pair<JsonObject, String>>()
				while (left.isNotEmpty()) {
					val failedNow = left.mapNotNull { r -> store.pulled(r)?.let { r to it } }
					if (failedNow.size == left.size) {
						failures = failedNow
						break
					}
					left = failedNow.map { it.first }
				}
				left(store, gone)
				store.setCursor(next)
				kept += store.kept
				failures
			}
			count += records.size + gone.size
			if (answer["more"]?.jsonPrimitive?.booleanOrNull != true) break
		}
		db.run { store ->
			for ((r, e) in held) {
				errors += e
				if (store.retryable(r)) store.recordError(r["type"]!!.jsonPrimitive.content, r["uid"]!!.jsonPrimitive.content, e.substringAfter(": "))
			}
			removeKept(store, kept)
		}
		return count
	}

	private fun JsonObject.id() = this["type"]?.jsonPrimitive?.contentOrNull to this["uid"]?.jsonPrimitive?.contentOrNull

	/* the records no longer this user's: the activities first, so that work not sent yet is kept with what hangs from it */
	private fun left(store: SyncStore, gone: List<JsonObject>) {
		for (g in gone.sortedByDescending { it.id().first == "entry" }) {
			val type = g.id().first ?: continue
			val uid = g.id().second ?: continue
			if (type == "entry" && store.keepWork(uid)) continue
			store.gone(type, uid)
		}
	}

	/* the master data kept because still used: once the pull is complete what used them may be gone too, or point elsewhere */
	private fun removeKept(store: SyncStore, kept: Set<Pair<String, String>>) {
		var left: Collection<Pair<String, String>> = kept
		while (left.isNotEmpty()) {
			store.kept.clear()
			left.forEach { (type, uid) -> store.gone(type, uid) }
			if (store.kept.size == left.size) return
			left = store.kept.toList()
		}
	}

	private class Realigned(val pulled: Int, val dropped: List<String>, val first: Set<Pair<String, String>>)

	/* the realignment's pull could not apply every record: it is rolled back to its last safe cursor */
	private class Unapplied(val errors: List<String>) : Exception(errors.firstOrNull())

	/*
	 * The realignment after a migration of the data (ACTIVITY-MODEL.md 6,
	 * issue #176): the pull from the cursor (0 at first) to the end, then in
	 * one transaction:
	 * 1. the ghosts of the migration go (dropGhosts; with the server as the
	 *    source of trust the dirty ones too, named for a notice);
	 * 2. the records held aside are retried: those that pointed at a record
	 *    later in the pull, those whose external key a ghost held;
	 * 3. the clashes left on (company, external key) are resolved by
	 *    [authority] (SyncStore.resolveClash), and what hangs from them retried;
	 * 4. a dirty record the server did not send loses its wire-2 base, so it
	 *    goes up whole (unsentBases); what the server lacks is logged (seed).
	 * The cursor never passes a record not applied: while one is held the
	 * cursor stored stays before it, and if it still fails at the end the
	 * transaction is rolled back and the sync stops with the error, to be
	 * tried again at the next one.
	 */
	private suspend fun realign(errors: MutableList<String>, offset: (Long) -> Unit): Realigned {
		var cursor = db.run { it.realignBegin(); it.state().cursor }
		val held = ArrayList<JsonObject>()
		val kept = LinkedHashSet<Pair<String, String>>()
		var count = 0
		for (page in 1..MAX_ROUNDS * 20) {
			val answer = call("GET", "sync/pull?cursor=$cursor&limit=$BATCH")
			offsetOf(answer)?.let(offset)
			val records = answer["records"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
			val gone = answer["gone"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
			val next = answer["cursor"]?.jsonPrimitive?.longOrNull ?: throw SyncFailed("pull answer without cursor")
			/* a record comes again in its own page when another one needed it earlier: the newer version holds */
			val sent = (records + gone).map { it.id() }.toSet()
			held.removeAll { it.id() in sent }
			db.run { store ->
				var left = records
				while (left.isNotEmpty()) {
					val failedNow = ArrayList<JsonObject>()
					for (r in left) {
						/* a clash waits for the whole pull: whether the server's record holds work is known only then */
						if (store.clash(r) != null) {
							store.sent(r)
							failedNow += r
							continue
						}
						val e = store.pulled(r) ?: continue
						/* a record refused for good (an unsafe uid) is skipped, as outside a realignment */
						if (store.retryable(r)) failedNow += r else errors += e
					}
					if (failedNow.size == left.size) {
						held += failedNow
						break
					}
					left = failedNow
				}
				left(store, gone)
				kept += store.kept
				/* never past a record held aside */
				store.setCursor(if (held.isEmpty()) next else minOf(next, safeCursor(held)))
			}
			count += records.size
			cursor = next
			if (answer["more"]?.jsonPrimitive?.booleanOrNull != true)
				break
		}
		val top = cursor
		val first = HashSet<Pair<String, String>>()
		val ghosts = try {
			db.run { store ->
				store.restamp()
				val ghosts = store.dropGhosts(authority)
				var left = retry(store, held)
				val failures = ArrayList<String>()
				for (r in left.filter { store.clash(it) != null }) {
					val local = store.clash(r) ?: continue
					val uid = r["uid"]!!.jsonPrimitive.content
					val children = left.filter { it.field("entryUid") == uid }
					val res = store.resolveClash(r, local, children, authority)
					res.error?.let { failures += it }
					first += res.first
					left = left - r
					if (!res.applyChildren)
						left = left - children.toSet()
				}
				left = retry(store, left)
				failures += left.map { r -> store.pulled(r) ?: "${r["type"]} ${r["uid"]}: not applied" }
				if (failures.isNotEmpty())
					throw Unapplied(failures)
				removeKept(store, kept)
				store.unsentBases()
				store.setCursor(top)
				store.seed()
				store.realigned()
				ghosts
			}
		} catch (e: Unapplied) {
			/* tried again at the next sync, from before the first record not applied; nothing of the above stays */
			db.run { it.setCursor(minOf(top, safeCursor(held))) }
			errors += e.errors
			throw SyncFailed(e.errors.first())
		}
		return Realigned(count, ghosts.edits, first)
	}

	/* applies [records] again while that helps; returns those that still fail (a clash is not tried) */
	private fun retry(store: SyncStore, records: List<JsonObject>): List<JsonObject> {
		var left = records
		while (left.isNotEmpty()) {
			val failedNow = left.filter { r -> store.clash(r) != null || store.pulled(r) != null }
			if (failedNow.size == left.size)
				return failedNow
			left = failedNow
		}
		return left
	}

	/* the cursor just before the earliest of [held]; a record's revision may be past its page's cursor (SYNC.md §5) */
	private fun safeCursor(held: List<JsonObject>): Long =
		(held.mapNotNull { it["rev"]?.jsonPrimitive?.longOrNull }.minOrNull() ?: 1L) - 1

	private fun JsonObject.field(name: String): String? =
		(this["fields"] as? JsonObject)?.get(name)?.let { it as? JsonPrimitive }?.contentOrNull

	/* uploads the files the server lacks, then (when allowed) downloads the ones this phone lacks */
	private suspend fun transferFiles(files: SyncFiles, maxBytes: Long, errors: MutableList<String>) {
		for (f in db.run { it.filesToUpload() }) {
			val bytes = try {
				files.read(f.relPath)
			} catch (e: java.util.concurrent.CancellationException) {
				throw e
			} catch (e: Exception) {
				errors += "attachment ${f.uid}: ${e.message}"
				db.run { it.recordError("attachment", f.uid, e.message ?: "file not read") }
				continue
			}
			if (bytes == null) {
				errors += "attachment ${f.uid}: file missing here"
				db.run { it.recordError("attachment", f.uid, "file missing here") }
				continue
			}
			if (bytes.size > maxBytes) {
				errors += "attachment ${f.uid}: larger than the server accepts"
				db.run { it.recordError("attachment", f.uid, "larger than the server accepts (${maxBytes / 1024 / 1024} MB)") }
				continue
			}
			val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
			val reply = server.upload("files/${f.uid}", bytes, f.mime, sha)
			if (reply.status == 401) throw SyncRevoked()
			if (reply.status == 426) throw SyncIncompatible.of(reply.body)
			if (reply.status != 200) {
				errors += "attachment ${f.uid}: upload HTTP ${reply.status}"
				db.run { it.recordError("attachment", f.uid, "upload HTTP ${reply.status}") }
				continue
			}
			val record = runCatching { json.parseToJsonElement(reply.body).jsonObject["record"]?.jsonObject }.getOrNull() ?: continue
			db.run { it.fileUploaded(record) }
		}
		if (!downloads) return
		var budget = MAX_DOWNLOAD
		for (f in db.run { it.filesToDownload() }) {
			if ((f.size ?: 0) > budget) continue
			if (!SyncIds.isSafe(f.uid)) {
				errors += "attachment: uid refused (not a plain token)"
				continue
			}
			val (status, bytes) = server.download("files/${f.uid}")
			if (status == 401) throw SyncRevoked()
			if (status == 426) throw SyncIncompatible(WireVersion.APP_TOO_OLD)
			if (bytes == null) {
				errors += "attachment ${f.uid}: download HTTP $status"
				continue
			}
			budget -= bytes.size
			val path = try {
				files.write(f.entryId, f.uid, f.mime, bytes)
			} catch (e: java.util.concurrent.CancellationException) {
				throw e
			} catch (e: Exception) {
				/* the data folder refused this one: the others go on */
				errors += "attachment ${f.uid}: ${e.message}"
				db.run { it.recordError("attachment", f.uid, e.message ?: "file not stored") }
				continue
			}
			db.run { it.fileDownloaded(f.uid, path) }
		}
	}

	private companion object {
		/* per sync, so a phone that just paired does not fetch everything at once */
		const val MAX_DOWNLOAD = 200L * 1024 * 1024
		const val BATCH = 500
		const val MAX_ROUNDS = 50
	}
}
