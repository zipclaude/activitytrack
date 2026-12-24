/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.data.repo

import androidx.room.withTransaction
import it.infraconsulting.activitytrack.data.db.ActivityTrackDatabase
import it.infraconsulting.activitytrack.data.db.PluginDao

/* The plugins' data (issue #48): remote lists and the records their imports match by external code. */
class PluginRepository(private val db: ActivityTrackDatabase) : PluginDao by db.pluginDao() {
	/* a record read, changed and written with nothing in between: the user may be changing it too */
	suspend fun <T> atomically(block: suspend () -> T): T = db.withTransaction { block() }

	/* the plugin fields of [entryId] as they are now, changed by [edit]; the rest of the row is not touched */
	suspend fun editFields(entryId: Long, edit: (String?) -> String?) = atomically {
		db.entryDao().entry(entryId)?.let { setEntryFields(entryId, edit(it.pluginFields)) }
	}
}
