/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.quick

import android.app.PendingIntent
import android.content.Context
import it.infraconsulting.activitytrack.AppContainer
import it.infraconsulting.activitytrack.data.db.SegmentEntity
import it.infraconsulting.activitytrack.data.db.TimeEntryEntity
import it.infraconsulting.activitytrack.domain.model.QuickAction
import it.infraconsulting.activitytrack.domain.model.SegmentKind
import it.infraconsulting.activitytrack.notify.EntryLinks
import it.infraconsulting.activitytrack.notify.isTicking
import it.infraconsulting.activitytrack.notify.mostRecent
import it.infraconsulting.activitytrack.ui.Screen
import it.infraconsulting.activitytrack.ui.home.resumeKindOf
import kotlinx.coroutines.flow.first

/*
 * One-tap toggle shared by the Quick Settings tile and the 1×1 widget
 * (DESIGN §10): PAUSE <-> WORK on the most recent running activity (one with a segment open) (TRAVEL goes
 * to PAUSE, a pause resumes the kind it interrupted). Without one the caller opens the start screen
 * (provisional choice 2026-10-17).
 */
object QuickToggle {
	/* The most recent running activity with a segment open. */
	internal fun target(open: List<TimeEntryEntity>, segments: List<SegmentEntity>): TimeEntryEntity? =
		mostRecent(open.filter { it.isTicking }, segments)

	/* The command a tap gives now and its activity, null when there is none to toggle. */
	internal suspend fun offered(container: AppContainer): Pair<TimeEntryEntity, QuickAction>? {
		val segments = container.entries.openEntrySegments.first()
		val e = target(container.entries.openEntries.first(), segments) ?: return null
		return e to action(e, segments.filter { it.entryId == e.id })
	}

	/* the tap's command: from a pause "Riprendi", the kind open before it (ACTIVITY-MODEL.md 3), else a pause */
	internal fun action(e: TimeEntryEntity, segments: List<SegmentEntity>): QuickAction =
		if (e.mode == SegmentKind.PAUSE) QuickAction.valueOf(resumeKindOf(e, segments).name) else QuickAction.PAUSE

	fun startScreen(context: Context): PendingIntent = EntryLinks.openScreen(context, Screen.Start, START_REQUEST)

	private const val START_REQUEST = 5
}
