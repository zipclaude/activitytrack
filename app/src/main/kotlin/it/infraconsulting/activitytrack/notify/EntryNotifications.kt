/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.notify

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import it.infraconsulting.activitytrack.MainActivity
import it.infraconsulting.activitytrack.R
import it.infraconsulting.activitytrack.data.db.SegmentEntity
import it.infraconsulting.activitytrack.data.db.TimeEntryEntity
import it.infraconsulting.activitytrack.domain.model.QuickAction
import it.infraconsulting.activitytrack.ui.common.displayName
import it.infraconsulting.activitytrack.ui.common.displayStyle
import androidx.compose.ui.graphics.toArgb
import it.infraconsulting.activitytrack.domain.model.SegmentKind
import it.infraconsulting.activitytrack.ui.common.style

/* An open entry as notifications need it. */
data class EntryInfo(
	val entry: TimeEntryEntity,
	val title: String,
	val segments: List<SegmentEntity>,
) {
	val id: Long get() = entry.id
	val openSince: Long? get() = segments.lastOrNull { it.endUtcMs == null }?.startUtcMs
}

/*
 * Notification ids: entryId * 16 + slot (DESIGN §7), so every entry owns a
 * small range and per-entry notifications never collide.
 */
object NotificationIds {
	const val ONGOING = 0
	const val CONFIRM = 1
	const val PAUSE = 2
	const val MOVEMENT = 3
	const val ARRIVAL = 4
	const val TO_COMPLETE = 6
	const val DAY_SUMMARY = 5	/* global, entry 0 */
	const val DAY_START = 7		/* global, entry 0 */
	/* to-do ids, not entry ids: entry notifications use slots 0..7 only */
	const val PLANNED = 8
	/* "finished?" at the planned end (M22), per entry */
	const val PLANNED_END = 9
	/* planned to-dos of the day not worked (issue #52), global, entry 0 */
	const val UNWORKED = 10

	fun of(entryId: Long, slot: Int): Int = (entryId * 16 + slot).toInt()

	/* the slots of a running activity's own notices, and the channel each is posted on */
	private val ENTRY_SLOTS = mapOf(
		ONGOING to NotificationChannels.ONGOING, CONFIRM to NotificationChannels.CONFIRM, PAUSE to NotificationChannels.PAUSE,
		MOVEMENT to NotificationChannels.MOVEMENT, ARRIVAL to NotificationChannels.ARRIVAL, TO_COMPLETE to NotificationChannels.TO_COMPLETE,
		PLANNED_END to NotificationChannels.CONFIRM,
	)

	/*
	 * The activities the notices on show ([shown]: id and channel) belong to.
	 * The other notices (sync, plugins, updates, policy) have ids of their own
	 * which read as an entry's: the channel tells them apart.
	 */
	fun entriesOf(shown: List<Pair<Int, String>>): Set<Long> =
		shown.filter { (id, channel) -> id >= 16 && ENTRY_SLOTS[id % 16] == channel }.map { it.first / 16L }.toSet()

	/*
	 * The reminders of planned to-dos on show that no longer hold; [holding]
	 * the to-dos whose plan is the one they were reminded of.
	 */
	fun stalePlanned(shown: List<Pair<Int, String>>, holding: Set<Long>): List<Int> =
		shown.filter { (id, channel) -> channel == NotificationChannels.PLANNED && id % 16 == PLANNED && id / 16L !in holding }.map { it.first }
}

/* The notices on show, as id and channel; those with a tag (calls) are never an activity's. */
internal fun NotificationManager.shown(): List<Pair<Int, String>> =
	activeNotifications.filter { it.tag == null }.map { it.id to it.notification.channelId.orEmpty() }

object EntryNotifications {
	fun openAppIntent(context: Context, requestCode: Int = 0): PendingIntent =
		PendingIntent.getActivity(
			context,
			requestCode,
			Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
			PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
		)

	fun modeText(context: Context, mode: SegmentKind?): String = context.getString(
		when (mode) {
			SegmentKind.TRAVEL -> R.string.mode_travel
			SegmentKind.PAUSE -> R.string.mode_pause
			else -> R.string.mode_work
		},
	)

	/*
	 * Icon of a command action. Standard templates show action text only
	 * (Android 7+); Wear OS and some launchers show the icon.
	 */
	fun commandIcon(context: Context, cmd: QuickAction): Icon =
		Icon.createWithResource(context, cmd.style().icon)

	/* Ongoing notification of a running activity: its displayed state, chronometer of the open segment, commands. */
	fun ongoing(context: Context, info: EntryInfo): Notification {
		val e = info.entry
		val state = displayedState(e, info.segments).state
		val nowMs = System.currentTimeMillis()
		/*
		 * a segment opened a little ahead (a switch rounded to the nearest,
		 * issue #179): its start shown as a time, not a chronometer counting
		 * a negative time, until it comes
		 */
		val ahead = info.openSince?.let { it > nowMs } == true
		val b = Notification.Builder(context, NotificationChannels.ONGOING)
			.setSmallIcon(R.drawable.ic_stat_timer)
			.setContentTitle(info.title)
			.setContentText(context.getString(displayName(state)))
			.setColor(displayStyle(state).container.toArgb())
			.setOngoing(true)
			.setOnlyAlertOnce(true)
			.setShowWhen(true)
			.setUsesChronometer(!ahead)
			.setWhen(info.openSince ?: nowMs)
			.setCategory(Notification.CATEGORY_STOPWATCH)
			.setContentIntent(openAppIntent(context))
		e.activity?.let { b.setSubText(it) }
		val resume = resumeAction(e, info.segments)
		for (cmd in ongoingActions(e))
			b.addAction(
				Notification.Action.Builder(
					commandIcon(context, cmd),
					context.getString(commandLabel(cmd, resume)),
					ActionReceiver.command(context, e.id, cmd),
				).build(),
			)
		return b.build()
	}

	/*
	 * Brings the posted notifications in line with the open entries:
	 * ongoing for a running activity with a segment open, everything else
	 * cancelled (including reminders of activities no longer ticking).
	 */
	fun sync(context: Context, infos: List<EntryInfo>, previous: Set<Long>) {
		val nm = context.getSystemService(NotificationManager::class.java)
		if (!nm.areNotificationsEnabled())
			return
		val current = infos.associateBy { it.id }
		for (id in previous - current.keys)
			cancelAll(nm, id)
		for (info in infos) {
			val id = info.id
			when {
				info.entry.isTicking -> {
					nm.notify(NotificationIds.of(id, NotificationIds.ONGOING), ongoing(context, info))
					/* a mode change answers the pending reminder of the other kind */
					if (info.entry.mode == SegmentKind.PAUSE)
						nm.cancel(NotificationIds.of(id, NotificationIds.CONFIRM))
					else
						nm.cancel(NotificationIds.of(id, NotificationIds.PAUSE))
					/* movement prompts belong to WORK, arrival prompts to TRAVEL */
					if (info.entry.mode != SegmentKind.WORK)
						nm.cancel(NotificationIds.of(id, NotificationIds.MOVEMENT))
					if (info.entry.mode != SegmentKind.TRAVEL)
						nm.cancel(NotificationIds.of(id, NotificationIds.ARRIVAL))
				}
				else -> cancelAll(nm, id)
			}
		}
	}

	private fun cancelAll(nm: NotificationManager, entryId: Long) {
		for (slot in listOf(
			NotificationIds.ONGOING, NotificationIds.CONFIRM, NotificationIds.PAUSE,
			NotificationIds.MOVEMENT, NotificationIds.ARRIVAL, NotificationIds.TO_COMPLETE, NotificationIds.PLANNED_END,
		))
			nm.cancel(NotificationIds.of(entryId, slot))
	}
}
