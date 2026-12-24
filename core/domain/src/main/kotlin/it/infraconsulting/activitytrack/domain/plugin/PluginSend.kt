/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.domain.plugin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/* The roots @block and @remote of the export's expressions: what the call under way is about. */
class SendRoots {
	var block: JsonElement = JsonNull
	var remote: JsonElement = JsonNull
}

/* Where the records sent are kept, one per block of the entry. */
interface SentLog {
	suspend fun sent(key: String, remoteId: String, hash: String)

	suspend fun gone(key: String)
}

/*
 * One action of the plan on the remote service, recorded in [log] as soon as
 * it is done. A record no longer there (404: deleted on the remote side) is
 * not an error that would stop every later send (issue #199): an update
 * creates it again, a deletion has nothing left to do.
 */
class PluginSend(private val client: PluginClient, private val spec: ExportSpec, private val env: EvalEnv, private val roots: SendRoots, private val log: SentLog) {
	suspend fun apply(a: ExportAction) = when (a) {
		is ExportAction.Create -> create(a.block, a.body, a.hash)
		is ExportAction.Update -> {
			val there = if (spec.update == null) {
				/* no update in the descriptor: a new record replaces the old one */
				delete(a.sent)
				/* known to be gone: should the creation fail, the next sync only creates */
				log.gone(a.sent.key)
				false
			} else
				update(spec.update, a)
			if (!there)
				create(a.block, a.body, a.hash)
			Unit
		}
		is ExportAction.Delete -> {
			delete(a.sent)
			log.gone(a.sent.key)
		}
	}

	private suspend fun create(block: ExportBlock, body: JsonObject, hash: String) {
		roots.block = block.asJson()
		roots.remote = JsonNull
		val reply = client.call(spec.create.method, spec.create.path, env, body)
		val id = spec.create.id?.eval(reply, env)?.let { (it as? JsonArray)?.firstOrNull() ?: it }?.let(::text)
			?: throw PluginUnsureException(PluginDataException("no id in the reply to ${spec.create.method}"))
		log.sent(block.key, id, hash)
	}

	/* false: no longer there */
	private suspend fun update(u: Call, a: ExportAction.Update): Boolean {
		roots.block = a.block.asJson()
		roots.remote = remote(a.sent)
		return there {
			if (u.fetchFirst) {
				val current = client.call("GET", u.path, env) as? JsonObject ?: JsonObject(emptyMap())
				roots.remote = JsonObject(current + remote(a.sent))
			}
			client.call(u.method, u.path, env, JsonObject(a.body + PluginExport.body(u.add, env)))
			log.sent(a.block.key, a.sent.remoteId, a.hash)
		}
	}

	private suspend fun delete(sent: SentRecord) {
		roots.remote = remote(sent)
		spec.delete?.let { d -> there { client.call(d.method, d.path, env) } }
	}

	private fun remote(sent: SentRecord) = JsonObject(mapOf("id" to JsonPrimitive(sent.remoteId)))

	private suspend fun there(call: suspend () -> Unit): Boolean = try {
		call()
		true
	} catch (x: PluginHttpException) {
		if (x.status != 404)
			throw x
		false
	}
}

/*
 * The service refused this one record (a wrong value, a ticket no longer
 * there): the others can still go. Not a refusal of the login, a timeout or
 * a limit, which hold for all of them.
 */
val PluginHttpException.aboutTheRecord: Boolean get() = status in 400..499 && status !in setOf(401, 403, 407, 408, 429)
