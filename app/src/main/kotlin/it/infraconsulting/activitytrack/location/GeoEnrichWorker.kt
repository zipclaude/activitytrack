/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.location

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import it.infraconsulting.activitytrack.ActivityTrackApp
import it.infraconsulting.activitytrack.domain.geo.KmEstimate
import java.io.IOException
import java.util.concurrent.TimeUnit
import org.json.JSONException

/*
 * Network enrichment of recorded samples (DESIGN §6.3), never blocking the
 * tracking itself:
 * - km of closed TRAVEL segments ([KmEstimate]): the straight line between
 *   fixes at most 2 min apart, the OSRM road distance (when enabled) or the
 *   straight line times the factor where they are farther apart; stray
 *   fixes are left out. Once, after the update that changed this (0.9.7),
 *   the km of the trips still holding their fixes are computed again;
 * - locality proposal for entries without one: Nominatim at the first WORK
 *   sample.
 * One travel the service has no route for, or fails on, does not hold back
 * the others: no route takes the straight line, a network failure repeats the
 * pass later, [MAX_ATTEMPTS] times at most.
 */
class GeoEnrichWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
	override suspend fun doWork(): Result {
		val c = (applicationContext as ActivityTrackApp).container
		val s = c.settings.current()
		val locations = c.locations
		val last = runAttemptCount >= MAX_ATTEMPTS
		/* network failures in a row: past a few the service is taken as unreachable for this pass */
		var down = 0
		/* the travel or locality at hand did not get its answer; and any of the pass */
		var missed = false
		var failed = false

		/* one request; one that fails leaves the others to go on, and the pass to be repeated */
		suspend fun <T> ask(request: suspend () -> T?): T? {
			if (down >= MAX_DOWN) {
				missed = true
				return null
			}
			try {
				return request().also { down = 0 }
			} catch (e: IOException) {
				Log.w(TAG, "network", e)
				if (refused(e)) {
					down = 0
					return null
				}
			} catch (e: JSONException) {
				Log.w(TAG, "unexpected answer", e)
			}
			down++
			missed = true
			return null
		}

		val again = !prefs.getBoolean(KM_AGAIN, false)
		for (seg in if (again) locations.travelWithFixes() else locations.travelWithoutKm()) {
			val fixes = KmEstimate.plausible(locations.fixesOfSegment(seg.id))
			val road = HashMap<Int, Double>()
			missed = false
			if (s.osrm.enabled)
				for (run in KmEstimate.roadRuns(fixes)) {
					val legs = ask { c.osrm.legsM(s.osrm.endpoint, fixes.subList(run.first, run.last + 2).map { it.point }) } ?: continue
					for ((k, leg) in legs.withIndex())
						road[run.first + k] = leg
				}
			/*
			 * without its road distance the travel waits for the next pass; at the
			 * last one the straight line stands in, unless it has an estimate already
			 */
			if (!missed || (last && seg.kmEstimated == null))
				locations.setKmEstimated(seg.id, KmEstimate.km(fixes, s.kmFactor, road))
			failed = failed || missed
		}
		if (again && (!failed || last))
			prefs.edit().putBoolean(KM_AGAIN, true).apply()
		if (s.nominatim.enabled) {
			/* another server */
			down = 0
			missed = false
			for (entryId in locations.entriesWithoutLocality()) {
				val p = locations.localityPoint(entryId) ?: continue
				ask { c.nominatim.locality(s.nominatim.endpoint, p) }
					?.let { locations.proposeLocality(entryId, it, System.currentTimeMillis()) }
			}
			failed = failed || missed
		}
		return if (failed && !last) Result.retry() else Result.success()
	}

	private val prefs get() = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

	companion object {
		private const val TAG = "GeoEnrichWorker"
		private const val NAME = "geo-enrich"
		private const val PREFS = "geo"
		private const val KM_AGAIN = "km_again_0_9_7"
		/* with the exponential delay of WorkManager, about two hours */
		private const val MAX_ATTEMPTS = 8
		private const val MAX_DOWN = 3

		/*
		 * The service answered and will not answer otherwise: OSRM gives HTTP
		 * 400 when it finds no route (a ferry, a point off its map). Too many
		 * requests and a timeout are worth another try. The status is only in
		 * the message of getJson (GeoServices).
		 */
		internal fun refused(e: IOException): Boolean =
			Regex("HTTP (4\\d\\d) ").find(e.message.orEmpty())?.groupValues?.get(1)?.let { it != "408" && it != "429" && it != "401" && it != "403" } == true

		/* the one-off pass of the update is still due: the app asks for it when it starts */
		fun kmAgainDue(context: Context) = !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KM_AGAIN, false)

		/*
		 * After a travel closes or tracking stops; the delay lets the stop fix
		 * arrive. A pass already queued or running is followed by this one.
		 */
		fun enqueue(context: Context) {
			val request = OneTimeWorkRequestBuilder<GeoEnrichWorker>()
				.setInitialDelay(2, TimeUnit.MINUTES)
				.setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
				.build()
			WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
		}
	}
}
