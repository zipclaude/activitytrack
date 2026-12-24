/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/* The sync bookkeeping (issue #111); the engine of issue #114 extends it. */
@Dao
interface SyncDao {
	@Query("SELECT * FROM sync_state WHERE id = 1")
	suspend fun state(): SyncStateEntity?

	@Query("SELECT * FROM sync_state WHERE id = 1")
	fun observeState(): Flow<SyncStateEntity?>

	@Query("UPDATE sync_state SET enabled = :enabled WHERE id = 1")
	suspend fun setEnabled(enabled: Boolean)

	/* paired (issue #113): the server; the log stays off until the first sync (issue #114) */
	@Query("UPDATE sync_state SET server_url = :url, enabled = 0, applying = 0, cursor = 0, clock_offset_ms = 0, last_sync_utc_ms = NULL, last_error = NULL WHERE id = 1")
	suspend fun setServer(url: String)

	/*
	 * Paired again with the same server and user (a pairing revoked or lost,
	 * issue #199): the changes not sent yet stay, each with what the server
	 * had of its record, so the first sync that follows pulls everything and
	 * does not put the server's older values over them.
	 */
	@Transaction
	suspend fun resumeServer(url: String) {
		restartState(url)
		clearSettledShadow()
		clearErrors()
	}

	@Query("UPDATE sync_state SET server_url = :url, applying = 0, cursor = 0, clock_offset_ms = 0, last_sync_utc_ms = NULL, last_error = NULL WHERE id = 1")
	suspend fun restartState(url: String)

	@Query("DELETE FROM sync_shadow WHERE NOT EXISTS (SELECT 1 FROM sync_change WHERE sync_change.type = sync_shadow.type AND sync_change.uid = sync_shadow.uid)")
	suspend fun clearSettledShadow()

	/* unpaired: what changes from now on is still logged, for a pairing with the same server and user */
	@Query("UPDATE sync_state SET server_url = NULL, last_error = NULL WHERE id = 1")
	suspend fun detachServer()

	/* another server or user: the phone keeps its data, the bookkeeping of the old server goes */
	@Transaction
	suspend fun forgetServer() {
		clearState()
		clearChanges()
		clearShadow()
		clearErrors()
	}

	@Query("UPDATE sync_state SET server_url = NULL, enabled = 0, applying = 0, cursor = 0, clock_offset_ms = 0, last_sync_utc_ms = NULL, last_error = NULL WHERE id = 1")
	suspend fun clearState()

	@Query("DELETE FROM sync_change")
	suspend fun clearChanges()

	@Query("DELETE FROM sync_shadow")
	suspend fun clearShadow()

	@Query("DELETE FROM sync_error")
	suspend fun clearErrors()

	@Query("SELECT * FROM sync_error ORDER BY at_utc_ms DESC")
	fun observeErrors(): Flow<List<SyncErrorEntity>>

	@Query("SELECT COUNT(*) FROM sync_change")
	fun observePending(): Flow<Int>

	@Query("SELECT * FROM sync_change ORDER BY seq LIMIT :limit")
	suspend fun changes(limit: Int): List<SyncChangeEntity>

	@Query("DELETE FROM sync_change WHERE seq <= :seq")
	suspend fun dropChangesUpTo(seq: Long)
}
