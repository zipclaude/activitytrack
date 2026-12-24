/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.domain.plugin

import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.JsonObject

/* Issue #199: a record is never created twice without the user knowing, and one gone on the remote side stops nothing. */
class PluginSendTest {
	/* the fakes never suspend, so a coroutine runs to its end at once */
	private fun <T> run(block: suspend () -> T): T {
		var result: Result<T>? = null
		block.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
		return result!!.getOrThrow()
	}

	private fun plugin(update: String) = (PluginParser.parse(
		"""{ "format": "activitytrack-plugin", "schema": 1, "id": "demo", "name": "Demo",
			"http": { "baseUrl": "https://x.example" },
			"import": { "clients": { "request": { "path": "/customers" }, "key": "$.Id", "map": { "name": "$.Name" } } },
			"export": { "entries": "closed", "group": { "by": "day" }, "body": { "minutes": "@block.workMinutes" },
				"create": { "method": "POST", "path": "/logs", "id": "$.id" }, $update
				"delete": { "method": "DELETE", "path": "/logs/${'$'}{remote.id}" } } }""",
	) as PluginResult.Valid).plugin

	private val putting = plugin(""""update": { "method": "PUT", "path": "/logs/${'$'}{remote.id}" },""")

	private val calls = ArrayList<String>()
	private val log = ArrayList<String>()
	private val block = ExportBlock("d#0", LocalDate.of(2026, 10, 14), 0, Instant.EPOCH, Instant.EPOCH.plusSeconds(3600), 60, 0, 0)
	private val old = SentRecord("d#0", "R1", "old")

	private fun apply(p: Plugin, a: ExportAction, vararg replies: () -> HttpReply) = run {
		val left = replies.toMutableList()
		val roots = SendRoots()
		val env = PluginEnv(p, emptyMap(), { null }, ZoneId.of("UTC")).with { r -> if (r.root == "remote") PluginEnv.dig(roots.remote, r.path) else null }
		val transport = Transport { call ->
			calls += "${call.method} ${call.url.removePrefix("https://x.example")}"
			left.removeAt(0)()
		}
		val sent = object : SentLog {
			override suspend fun sent(key: String, remoteId: String, hash: String) { log += "sent $key $remoteId $hash" }
			override suspend fun gone(key: String) { log += "gone $key" }
		}
		PluginSend(PluginClient(p, transport, StaticAuthorizer(p.auth, env), { }), p.export!!, env, roots, sent).apply(a)
	}

	private fun reply(status: Int, body: String = "") = { HttpReply(status, body) }
	private val create = ExportAction.Create(block, JsonObject(emptyMap()), "h")
	private val update = ExportAction.Update(block, JsonObject(emptyMap()), "h", old)

	@Test
	fun aLostAnswerDoesNotCreateTwice() {
		val lost = { throw IOException("timeout") }
		assertFailsWith<PluginUnsureException> { apply(putting, create, lost, reply(200, """{ "id": "R2" }""")) }
		assertFailsWith<PluginUnsureException> { apply(putting, create, reply(504), reply(200, """{ "id": "R2" }""")) }
		/* taken, but its id cannot be read */
		assertFailsWith<PluginUnsureException> { apply(putting, create, reply(200, "<html>")) }
		assertFailsWith<PluginUnsureException> { apply(putting, create, reply(200, "{}")) }
		assertEquals(List(4) { "POST /logs" }, calls)
		assertEquals(emptyList(), log)
	}

	@Test
	fun whatSurelyDidNotArriveIsTriedAgain() {
		apply(putting, create, { throw NotSentException(IOException("no route")) }, reply(503), reply(200, """{ "id": "R2" }"""))
		apply(putting, create, reply(429), reply(200, """{ "id": "R3" }"""))
		assertEquals(listOf("sent d#0 R2 h", "sent d#0 R3 h"), log)
	}

	@Test
	fun anUpdateIsRepeatedSafely() {
		apply(putting, update, { throw IOException("timeout") }, reply(200))
		assertEquals(listOf("sent d#0 R1 h"), log)
	}

	@Test
	fun aRecordGoneThereIsCreatedAgainOrForgotten() {
		apply(putting, update, reply(404), reply(200, """{ "id": "R2" }"""))
		assertEquals(listOf("PUT /logs/R1", "POST /logs"), calls)
		assertEquals(listOf("sent d#0 R2 h"), log)
		log.clear()
		apply(putting, ExportAction.Delete(old), reply(404))
		assertEquals(listOf("gone d#0"), log)
	}

	/* replaced by a new record: once the old one is deleted the next sync only creates */
	@Test
	fun withoutAnUpdateTheOldRecordIsForgottenBeforeTheNewOne() {
		assertFailsWith<PluginHttpException> { apply(plugin(""), update, reply(404), reply(400)) }
		assertEquals(listOf("gone d#0"), log)
	}
}
