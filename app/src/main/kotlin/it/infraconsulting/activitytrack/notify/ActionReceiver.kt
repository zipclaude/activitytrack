/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.notify

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import it.infraconsulting.activitytrack.ActivityTrackApp
import it.infraconsulting.activitytrack.data.repo.plan
import it.infraconsulting.activitytrack.data.repo.ValidationException
import it.infraconsulting.activitytrack.domain.activity.IllegalActivityCommandException
import it.infraconsulting.activitytrack.domain.model.QuickAction
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/*
 * Notification actions (DESIGN §6.1): applied straight to the repository,
 * without starting an Activity. Notifications are refreshed by
 * NotificationSync when the database changes.
 */
class ActionReceiver : BroadcastReceiver() {
	override fun onReceive(context: Context, intent: Intent) {
		val app = context.applicationContext as ActivityTrackApp
		if (intent.action == ACTION_ABSENT) {
			absent(context, app, intent, goAsync())
			return
		}
		if (intent.action == ACTION_POSTPONE_TODO) {
			postpone(context, app, intent, goAsync())
			return
		}
		if (intent.action == ACTION_REPLAN_UNWORKED) {
			replan(context, app, intent, goAsync())
			return
		}
		val entryId = intent.getLongExtra(EXTRA_ENTRY, -1)
		if (entryId < 0)
			return
		val entries = app.container.entries
		val pending = goAsync()
		scope.launch {
			try {
				when (intent.action) {
					ACTION_COMMAND -> {
						val cmd = QuickAction.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_COMMAND) } ?: return@launch
						entries.quick(entryId, cmd, intent.at())
					}
					ACTION_CONFIRM -> entries.confirm(entryId)
					ACTION_STOP_AT_LAST -> entries.stopAtLastConfirmation(entryId)
					ACTION_IGNORE_MOVEMENT ->
						app.tracking.ignoreMovement(intent.getLongExtra(EXTRA_SEGMENT, -1), System.currentTimeMillis())
					ACTION_ARRIVE_CLIENT ->
						entries.arriveAtClient(entryId, intent.getLongExtra(EXTRA_CLIENT, -1), intent.at() ?: System.currentTimeMillis())
					ACTION_DISMISS -> {}
				}
				/* the answered reminder or prompt goes away; ongoing/to-complete are re-synced */
				answered(context, entryId)
			} catch (e: IllegalActivityCommandException) {
				/* stale notification: the entry already changed state */
				Log.i(TAG, "ignored: ${e.message}")
				answered(context, entryId)
			} catch (e: ValidationException) {
				Log.w(TAG, "rejected: ${e.message}")
				/* the same, as the repository tells it: left there, its buttons would do nothing again */
				if (e.reason == ValidationException.Reason.NOT_ALLOWED || e.reason == ValidationException.Reason.NOT_FOUND)
					answered(context, entryId)
			} finally {
				pending.finish()
			}
		}
	}

	private fun answered(context: Context, entryId: Long) {
		val nm = context.getSystemService(NotificationManager::class.java)
		for (slot in ANSWERED)
			nm.cancel(NotificationIds.of(entryId, slot))
	}

	/* Day-start prompt answered "absent today": FULL_DAY absence, prompt dismissed. */
	private fun absent(context: Context, app: ActivityTrackApp, intent: Intent, pending: PendingResult) {
		val epochDay = intent.getLongExtra(EXTRA_DAY, Long.MIN_VALUE)
		if (epochDay == Long.MIN_VALUE) {
			pending.finish()
			return
		}
		val day = LocalDate.ofEpochDay(epochDay)
		scope.launch {
			try {
				once.withLock {
					/* a second tap, or something recorded since the prompt: no absence on top of it */
					if (day !in app.container.entries.handledDays(day, day, ZoneId.systemDefault()))
						app.container.entries.createAbsence(it.infraconsulting.activitytrack.data.repo.AbsenceRequest(fromEpochDay = day.toEpochDay()))
				}
				context.getSystemService(NotificationManager::class.java).cancel(NotificationIds.of(0, NotificationIds.DAY_START))
			} catch (e: ValidationException) {
				Log.w(TAG, "rejected: ${e.message}")
			} finally {
				pending.finish()
			}
		}
	}

	/* Planned to-do reminder answered "postpone": the plan moves on, the reminder comes again before it. */
	private fun postpone(context: Context, app: ActivityTrackApp, intent: Intent, pending: PendingResult) {
		val todoId = intent.getLongExtra(EXTRA_TODO, -1)
		val start = intent.getLongExtra(EXTRA_START, -1)
		scope.launch {
			try {
				if (todoId >= 0) {
					once.withLock {
						/* only the plan the notice is about: a second tap would postpone it again */
						if (app.container.entries.find(todoId)?.plan()?.start(ZoneId.systemDefault())?.toEpochMilli() == start)
							app.container.entries.postpone(todoId, app.container.settings.current().planSnoozeMin)
					}
					context.getSystemService(NotificationManager::class.java).cancel(NotificationIds.of(todoId, NotificationIds.PLANNED))
				}
			} catch (e: ValidationException) {
				Log.w(TAG, "rejected: ${e.message}")
			} finally {
				pending.finish()
			}
		}
	}

	/* "Re-plan" on the end-of-day notice (issue #52): the to-dos not worked move to the next working day. */
	private fun replan(context: Context, app: ActivityTrackApp, intent: Intent, pending: PendingResult) {
		val ids = intent.getLongArrayExtra(EXTRA_REPLAN_TODOS)?.toList().orEmpty()
		val day = intent.getLongExtra(EXTRA_REPLAN_DAY, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }?.let(java.time.LocalDate::ofEpochDay)
		scope.launch {
			try {
				if (day != null)
					app.container.entries.replan(ids, day)
				context.getSystemService(NotificationManager::class.java).cancel(NotificationIds.of(0, NotificationIds.UNWORKED))
			} finally {
				pending.finish()
			}
		}
	}

	companion object {
		private const val TAG = "ActionReceiver"
		private const val ACTION_REPLAN_UNWORKED = "it.infraconsulting.activitytrack.action.REPLAN_UNWORKED"
		private const val EXTRA_REPLAN_TODOS = "replan_todos"
		private const val EXTRA_REPLAN_DAY = "replan_day"
		private const val ACTION_POSTPONE_TODO = "it.infraconsulting.activitytrack.action.POSTPONE_TODO"
		private const val EXTRA_TODO = "todo"
		private const val EXTRA_START = "start"
		private const val ACTION_ABSENT = "it.infraconsulting.activitytrack.action.ABSENT"
		private const val EXTRA_DAY = "day"
		private const val ACTION_COMMAND = "it.infraconsulting.activitytrack.action.COMMAND"
		private const val ACTION_CONFIRM = "it.infraconsulting.activitytrack.action.CONFIRM"
		private const val ACTION_STOP_AT_LAST = "it.infraconsulting.activitytrack.action.STOP_AT_LAST"
		private const val ACTION_IGNORE_MOVEMENT = "it.infraconsulting.activitytrack.action.IGNORE_MOVEMENT"
		private const val ACTION_ARRIVE_CLIENT = "it.infraconsulting.activitytrack.action.ARRIVE_CLIENT"
		private const val ACTION_DISMISS = "it.infraconsulting.activitytrack.action.DISMISS"
		private const val EXTRA_ENTRY = "entry"
		private const val EXTRA_COMMAND = "command"
		private const val EXTRA_AT = "at"
		private const val EXTRA_CLIENT = "client"
		private const val EXTRA_SEGMENT = "segment"

		/* any answer settles the reminders and prompts of the entry */
		private val ANSWERED = listOf(
			NotificationIds.CONFIRM, NotificationIds.PAUSE, NotificationIds.MOVEMENT, NotificationIds.ARRIVAL,
			NotificationIds.PLANNED_END,
		)

		private fun Intent.at(): Long? = getLongExtra(EXTRA_AT, -1).takeIf { it >= 0 }

		/* Receivers have ~10 s; repository calls are short single transactions. */
		private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

		/* one answer at a time, where a second tap would find the first one not stored yet */
		private val once = Mutex()

		private fun intent(
			context: Context,
			action: String,
			entryId: Long,
			requestCode: Int,
			extras: Intent.() -> Unit = {},
		) =
			PendingIntent.getBroadcast(
				context,
				requestCode,
				Intent(context, ActionReceiver::class.java)
					.setAction(action)
					.putExtra(EXTRA_ENTRY, entryId)
					.apply(extras),
				PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
			)

		/*
		 * request codes: entryId * 16 + slot; 0..6 command ordinals, 7 dismiss,
		 * 8 confirm, 9 stop at last confirmation, 10..15 movement/arrival answers
		 */
		fun command(context: Context, entryId: Long, cmd: QuickAction): PendingIntent =
			intent(context, ACTION_COMMAND, entryId, (entryId * 16 + cmd.ordinal).toInt()) { putExtra(EXTRA_COMMAND, cmd.name) }

		/* Backdated command: departure (TRAVEL, STOP) or arrival (WORK, STOP at home). */
		fun commandAt(context: Context, entryId: Long, cmd: QuickAction, atMs: Long, arrival: Boolean = false): PendingIntent {
			val slot = when (cmd) {
				QuickAction.TRAVEL -> 10
				QuickAction.WORK -> 13
				else -> if (arrival) 14 else 11
			}
			return intent(context, ACTION_COMMAND, entryId, (entryId * 16 + slot).toInt()) {
				putExtra(EXTRA_COMMAND, cmd.name)
				putExtra(EXTRA_AT, atMs)
			}
		}

		fun ignoreMovement(context: Context, entryId: Long, segmentId: Long): PendingIntent =
			intent(context, ACTION_IGNORE_MOVEMENT, entryId, (entryId * 16 + 12).toInt()) { putExtra(EXTRA_SEGMENT, segmentId) }

		fun arriveAtClient(context: Context, entryId: Long, clientId: Long, atMs: Long): PendingIntent =
			intent(context, ACTION_ARRIVE_CLIENT, entryId, (entryId * 16 + 15).toInt()) {
				putExtra(EXTRA_CLIENT, clientId)
				putExtra(EXTRA_AT, atMs)
			}

		/* global action (entry 0); request code outside every entry range */
		fun absentAllDay(context: Context, day: LocalDate): PendingIntent =
			PendingIntent.getBroadcast(
				context,
				-1,
				Intent(context, ActionReceiver::class.java).setAction(ACTION_ABSENT).putExtra(EXTRA_DAY, day.toEpochDay()),
				PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
			)

		/* to-do actions: negative request codes, apart from the entry ranges and -1 */
		fun replanUnworked(context: Context, todoIds: List<Long>, day: java.time.LocalDate): PendingIntent =
			PendingIntent.getBroadcast(
				context,
				-7,
				Intent(context, ActionReceiver::class.java).setAction(ACTION_REPLAN_UNWORKED)
					.putExtra(EXTRA_REPLAN_TODOS, todoIds.toLongArray()).putExtra(EXTRA_REPLAN_DAY, day.toEpochDay()),
				PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
			)

		fun postponeTodo(context: Context, todoId: Long, startMs: Long): PendingIntent =
			PendingIntent.getBroadcast(
				context,
				-(todoId * 4 + 2).toInt(),
				Intent(context, ActionReceiver::class.java).setAction(ACTION_POSTPONE_TODO).putExtra(EXTRA_TODO, todoId).putExtra(EXTRA_START, startMs),
				PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
			)

		/*
		 * The planned-end prompt (M22): stop at that time, or go on. Negative
		 * request codes keep them apart from the movement prompt's.
		 */
		fun stopAtPlannedEnd(context: Context, entryId: Long, atMs: Long): PendingIntent =
			intent(context, ACTION_COMMAND, entryId, -(entryId * 16 + 1).toInt()) {
				putExtra(EXTRA_COMMAND, QuickAction.STOP.name)
				putExtra(EXTRA_AT, atMs)
			}

		fun goOn(context: Context, entryId: Long): PendingIntent =
			intent(context, ACTION_DISMISS, entryId, -(entryId * 16 + 2).toInt())

		fun dismissArrival(context: Context, entryId: Long): PendingIntent =
			intent(context, ACTION_DISMISS, entryId, (entryId * 16 + 7).toInt())

		fun confirm(context: Context, entryId: Long): PendingIntent =
			intent(context, ACTION_CONFIRM, entryId, (entryId * 16 + 8).toInt())

		fun stopAtLastConfirmation(context: Context, entryId: Long): PendingIntent =
			intent(context, ACTION_STOP_AT_LAST, entryId, (entryId * 16 + 9).toInt())
	}
}
