/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.notify

import androidx.annotation.StringRes
import it.infraconsulting.activitytrack.R
import it.infraconsulting.activitytrack.data.db.SegmentEntity
import it.infraconsulting.activitytrack.data.db.TimeEntryEntity
import it.infraconsulting.activitytrack.domain.activity.ActivityCommand
import it.infraconsulting.activitytrack.domain.activity.ActivityDisplay
import it.infraconsulting.activitytrack.domain.activity.ActivityState
import it.infraconsulting.activitytrack.domain.activity.ActivityStateMachine
import it.infraconsulting.activitytrack.domain.activity.Displayed
import it.infraconsulting.activitytrack.domain.model.QuickAction
import it.infraconsulting.activitytrack.domain.model.SegmentKind
import it.infraconsulting.activitytrack.ui.common.snapshot
import it.infraconsulting.activitytrack.ui.home.resumeKindOf
import java.time.Instant
import java.time.ZoneId

/*
 * What notifications, widgets and the tile know about a running activity
 * (ACTIVITY-MODEL.md 2 and 3): the displayed state from ActivityDisplay and
 * the buttons from ActivityStateMachine.allowed. There is no "suspend"
 * button: it is internal (another activity started).
 */

/* An activity with an open segment, the one that counts as "running" for the toggle, the tile and the ongoing notification. */
val TimeEntryEntity.isTicking: Boolean
	get() = status == it.infraconsulting.activitytrack.domain.activity.ActivityStatus.RUNNING && mode != null && deletedUtcMs == null

fun TimeEntryEntity.activityState() = ActivityState(
	kind, status, mode, closedUtcMs?.let(Instant::ofEpochMilli), deletedUtcMs?.let(Instant::ofEpochMilli),
)

/*
 * "In <state> dalle <since>" of a stored activity and its segments. Its
 * callers (notification, widgets, tile) show running activities only, whose
 * state no plugin field changes: missingRequired (issue #178) matters for a
 * closed one alone, and goes through RequiredFields where one can be shown.
 */
fun displayedState(e: TimeEntryEntity, segments: List<SegmentEntity>, now: Instant = Instant.now()): Displayed =
	ActivityDisplay.display(e.snapshot(segments), now, ZoneId.systemDefault())

/*
 * The buttons a notification or widget offers for [e], in order: the
 * commands the state machine allows, without suspend. TRAVEL while WORK is
 * open is a switch within the same activity: a widget cannot ask "Hai
 * completato l'attivita lavorativa?" (the Home does).
 */
fun ongoingActions(e: TimeEntryEntity): List<QuickAction> {
	val allowed = ActivityStateMachine.allowed(e.activityState())
	val found = allowed.mapNotNull { c ->
		when (c) {
			is ActivityCommand.Switch -> when (c.kind) {
				SegmentKind.PAUSE -> QuickAction.PAUSE
				SegmentKind.WORK -> QuickAction.WORK
				SegmentKind.TRAVEL -> QuickAction.TRAVEL
				SegmentKind.ABSENCE -> null
			}
			is ActivityCommand.Resume -> if (c.kind == SegmentKind.WORK) QuickAction.WORK else QuickAction.TRAVEL
			is ActivityCommand.Stop -> QuickAction.STOP
			else -> null
		}
	}.toSet()
	/* travel left of work, as on the Home (issue #180) */
	return listOf(QuickAction.PAUSE, QuickAction.TRAVEL, QuickAction.WORK, QuickAction.STOP).filter { it in found }
}

/* What "Riprendi" goes back to: the kind open before the pause, or before the activity was suspended; null while it works or travels. */
internal fun resumeAction(e: TimeEntryEntity, segments: List<SegmentEntity>): QuickAction? = when {
	e.mode != null && e.mode != SegmentKind.PAUSE -> null
	resumeKindOf(e, segments) == SegmentKind.TRAVEL -> QuickAction.TRAVEL
	else -> QuickAction.WORK
}

/* The label of [cmd] on a notification or widget; [resume] is the one to call "Riprendi" ([resumeAction]). */
@StringRes
internal fun commandLabel(cmd: QuickAction, resume: QuickAction?): Int = when (cmd) {
	resume -> R.string.cmd_resume
	QuickAction.WORK -> R.string.cmd_work
	QuickAction.TRAVEL -> R.string.cmd_travel
	QuickAction.PAUSE -> R.string.cmd_pause
	QuickAction.STOP -> R.string.cmd_stop
}

/*
 * The one activity a widget or the tile shows: one with a segment open
 * before a suspended one, then the last that started or ended a segment, as
 * the Home's big card. Not the last updated: an edit or a sync of another
 * activity would swap it, and "Ferma" would close the wrong one.
 */
internal fun mostRecent(open: List<TimeEntryEntity>, segments: List<SegmentEntity>): TimeEntryEntity? {
	val byEntry = segments.groupBy { it.entryId }
	return open.maxWithOrNull(
		compareBy({ it.isTicking }, { e -> byEntry[e.id].orEmpty().maxOfOrNull { maxOf(it.startUtcMs, it.endUtcMs ?: 0L) } ?: e.updatedUtcMs }, { it.id }),
	)
}
