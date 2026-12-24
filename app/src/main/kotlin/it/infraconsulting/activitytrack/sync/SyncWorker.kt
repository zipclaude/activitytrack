/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.sync

import it.infraconsulting.activitytrack.domain.sync.WireVersion
import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import it.infraconsulting.activitytrack.ActivityTrackApp
import it.infraconsulting.activitytrack.R
import it.infraconsulting.activitytrack.domain.model.QuickAction
import it.infraconsulting.activitytrack.data.repo.isActive
import it.infraconsulting.activitytrack.domain.policy.Feature
import it.infraconsulting.activitytrack.notify.NotificationChannels
import it.infraconsulting.activitytrack.data.sync.SyncEngine
import it.infraconsulting.activitytrack.data.sync.SyncFailed
import it.infraconsulting.activitytrack.data.sync.SyncRevoked
import it.infraconsulting.activitytrack.data.sync.SyncAuthority
import it.infraconsulting.activitytrack.data.sync.SyncTransport
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/*
 * One sync with ActivityTrack Web (issue #114) in WorkManager: network
 * required, retried with backoff on network errors; a revoked phone stops.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
	override suspend fun doWork(): Result = try {
		sync()
	} catch (e: kotlinx.coroutines.CancellationException) {
		throw e
	} catch (e: Exception) {
		/* never a sync that stops without saying why (issue #199): Settings shows it, and it is tried again */
		Log.w(TAG, "sync", e)
		(applicationContext as ActivityTrackApp).container.sync.run { it.failed("${e.javaClass.simpleName}: ${e.message}") }
		Result.retry()
	}

	private suspend fun sync(): Result {
		val app = applicationContext as ActivityTrackApp
		val account = app.syncAccount
		val http = account.http() ?: return Result.success()
		if (account.revoked.value) return Result.success()
		val token = account.token()
		if (token == null) {
			/* the phone's Keystore no longer opens it: only a new pairing helps */
			app.container.sync.run { it.failed(app.getString(R.string.sync_token_lost)) }
			return Result.success()
		}
		/* the plugin holder may have moved (issue #118); a server that no longer speaks this app's schema says so (SYNC.md §12) */
		val before = account.incompatible.value
		account.head()
		if (account.revoked.value) return Result.success()
		account.incompatible.value?.let { code ->
			if (code != before) incompatible(app, code)
			return Result.success()
		}
		/* a new version the server announces (issue #1): at the first sync that reaches it */
		runCatching { app.updates.fromServer(account.updateManifest) }
			.onFailure { x -> if (x is kotlinx.coroutines.CancellationException) throw x else Log.w(TAG, "update announcement", x) }
		val transport = object : SyncTransport {
			override suspend fun send(method: String, path: String, body: String?): SyncTransport.Reply {
				val r = http.send(method, "api/v1/$path", body, token)
				return SyncTransport.Reply(r.status, r.body)
			}

			override suspend fun upload(path: String, bytes: ByteArray, mime: String, sha256: String): SyncTransport.Reply {
				val (status, body) = http.exchange("PUT", "api/v1/$path", bytes, mime, token, mapOf("X-Sha256" to sha256))
				return SyncTransport.Reply(status, body.toString(Charsets.UTF_8))
			}

			override suspend fun download(path: String): Pair<Int, ByteArray?> {
				val (status, body) = http.exchange("GET", "api/v1/$path", null, null, token)
				return status to body.takeIf { status == 200 }
			}
		}
		/* files come down on Wi-Fi (unmetered), or when an attachment was opened */
		val connectivity = applicationContext.getSystemService(android.net.ConnectivityManager::class.java)
		val downloads = inputData.getBoolean(FILES, false) || !connectivity.isActiveNetworkMetered
		return try {
			/* the source of trust of a realignment (issue #176): the server when a policy it signed is in force here */
			val authority = if (account.serverPolicyInForce() && app.container.policies.inForceSigner() != null) SyncAuthority.SERVER else SyncAuthority.PHONE
			val r = SyncEngine(app.container.sync, transport, files = AttachmentFiles(app), downloads = downloads, authority = authority).sync()
			if (r.dropped.isNotEmpty())
				dropped(app, r.dropped)
			Log.i(TAG, "sync: ${r.pushed} pushed, ${r.pulled} pulled, ${r.errors.size} errors")
			r.errors.take(5).forEach { Log.w(TAG, it) }
			concurrent(app)
			policy(app, http, token)
			/* the offline maps the server offers (issue #155): fetched when the head's fingerprint changed, on Wi-Fi */
			account.mapsRev?.let { rev ->
				runCatching { app.container.offlineMaps.syncFromServer(http, token, rev, downloads) }
					.onFailure { x -> if (x is kotlinx.coroutines.CancellationException) throw x else Log.w(TAG, "maps", x) }
			}
			Result.success()
		} catch (e: SyncRevoked) {
			account.markRevoked()
			Result.success()
		} catch (e: it.infraconsulting.activitytrack.data.sync.SyncIncompatible) {
			/* the periodic sync keeps asking: it goes on once the versions match again */
			if (account.markIncompatible(e.code)) incompatible(app, e.code)
			Result.success()
		} catch (e: IOException) {
			Result.retry()
		} catch (e: SyncFailed) {
			Result.retry()
		}
	}

	/* the server's policy for this user (issue #117): applied when new, through the policy checks */
	private suspend fun policy(app: ActivityTrackApp, http: SyncHttp, token: String) {
		val r = runCatching { http.send("GET", "api/v1/policy", token = token) }.getOrNull() ?: return
		if (r.status != 200) return
		val o = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(r.body) as kotlinx.serialization.json.JsonObject }.getOrNull() ?: return
		val text = (o["policy"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return
		val sig = (o["signature"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.content
		it.infraconsulting.activitytrack.policy.PolicyLoader.fromServer(app, text.toByteArray(Charsets.UTF_8), sig?.toByteArray(Charsets.UTF_8))
	}

	/* a local change the realignment could not apply (a ghost of the migration, issue #176): the user is told which */
	private fun dropped(app: ActivityTrackApp, titles: List<String>) {
		val text = titles.joinToString("\n") { app.getString(R.string.sync_edit_dropped, it) }
		val n = android.app.Notification.Builder(app, NotificationChannels.SYNC)
			.setSmallIcon(R.drawable.ic_stat_timer)
			.setContentTitle(app.getString(R.string.ch_sync))
			.setContentText(text)
			.setStyle(android.app.Notification.BigTextStyle().bigText(text))
			.setAutoCancel(true)
			.build()
		app.getSystemService(android.app.NotificationManager::class.java).notify(DROPPED_NOTICE, n)
	}

	/* the sync stops until the app or the server is updated: once per change */
	private fun incompatible(app: ActivityTrackApp, code: String) {
		val text = app.getString(
			when (code) {
				WireVersion.SERVER_TOO_OLD -> R.string.sync_incompatible_server
				/* a schema 3 server to an app of an older schema (activity model 1.0) */
				WireVersion.UPGRADE_REQUIRED -> R.string.sync_upgrade_required
				else -> R.string.sync_incompatible_app
			},
		)
		val n = android.app.Notification.Builder(app, NotificationChannels.SYNC)
			.setSmallIcon(R.drawable.ic_stat_timer)
			.setContentTitle(app.getString(R.string.sync_incompatible_title))
			.setContentText(text)
			.setStyle(android.app.Notification.BigTextStyle().bigText(text))
			.setAutoCancel(true)
			.build()
		app.getSystemService(android.app.NotificationManager::class.java).notify(INCOMPATIBLE_NOTICE, n)
	}

	/*
	 * Two activities running after a sync (one started on the web while the
	 * phone was offline, issue #119): without concurrent activities (policy)
	 * the older ones are suspended, as when a second one starts here.
	 */
	private suspend fun concurrent(app: ActivityTrackApp) {
		if (app.container.policies.current.value.enabled(Feature.CONCURRENT_ENTRIES)) return
		val active = app.container.entries.openEntries.first().filter { it.isActive() }
		if (active.size < 2) return
		/* one that cannot be suspended stays running: the sync and the policy go on */
		val older = active.sortedByDescending { it.createdUtcMs }.drop(1).filter { e ->
			runCatching { app.container.entries.suspend(e.id) }
				.onFailure { x -> if (x is kotlinx.coroutines.CancellationException) throw x else Log.w(TAG, "suspend ${e.id}", x) }
				.isSuccess
		}
		if (older.isEmpty()) return
		val names = older.joinToString { it.activity ?: "#${it.id}" }
		val n = android.app.Notification.Builder(app, NotificationChannels.SYNC)
			.setSmallIcon(R.drawable.ic_stat_timer)
			.setContentTitle(app.getString(R.string.sync_concurrent_title))
			.setContentText(app.getString(R.string.sync_concurrent_text, names))
			.setStyle(android.app.Notification.BigTextStyle().bigText(app.getString(R.string.sync_concurrent_text, names)))
			.setAutoCancel(true)
			.build()
		app.getSystemService(android.app.NotificationManager::class.java).notify(CONCURRENT_NOTICE, n)
	}

	companion object {
		private const val TAG = "SyncWorker"
		private const val CONCURRENT_NOTICE = 7301
		private const val INCOMPATIBLE_NOTICE = 7302
		private const val DROPPED_NOTICE = 7303
		private const val NOW = "sync-now"
		private const val PERIODIC = "sync-periodic"
		private const val FILES = "files"

		private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

		/* soon, once: after a change, at the app's start, on "Sync now" */
		fun now(context: Context, delaySec: Long = 0, files: Boolean = false) {
			val request = OneTimeWorkRequestBuilder<SyncWorker>()
				.setConstraints(network)
				.setInputData(androidx.work.workDataOf(FILES to files))
				.setInitialDelay(delaySec, TimeUnit.SECONDS)
				.setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
				.build()
			/* a sync already waiting covers this change too */
			WorkManager.getInstance(context).enqueueUniqueWork(NOW, if (delaySec == 0L) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request)
		}

		/*
		 * While paired: every 15 minutes (WorkManager's minimum) and a few
		 * seconds after any local change; nothing once unpaired or revoked.
		 */
		@OptIn(FlowPreview::class)
		fun start(app: ActivityTrackApp, scope: CoroutineScope) {
			scope.launch {
				combine(app.syncAccount.info, app.syncAccount.revoked) { info, revoked -> info != null && !revoked }
					.distinctUntilChanged()
					.collect { active ->
						val wm = WorkManager.getInstance(app)
						if (active) {
							wm.enqueueUniquePeriodicWork(
								PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
								PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(network).build(),
							)
							now(app)
						} else {
							wm.cancelUniqueWork(PERIODIC)
							wm.cancelUniqueWork(NOW)
						}
					}
			}
			scope.launch {
				app.container.sync.observePending().debounce(3_000).filter { it > 0 && app.syncAccount.info.value != null }
					.collect { now(app, 5) }
			}
		}
	}
}
