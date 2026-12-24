/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.ui.masterdata

import it.infraconsulting.activitytrack.data.db.ActivityPresetEntity
import it.infraconsulting.activitytrack.data.db.ClientEntity
import it.infraconsulting.activitytrack.data.db.ClientSiteEntity
import it.infraconsulting.activitytrack.data.db.CompanyEntity
import it.infraconsulting.activitytrack.data.db.CompanySiteEntity
import it.infraconsulting.activitytrack.data.db.ContactEntity
import it.infraconsulting.activitytrack.data.db.EntryMaterialEntity
import it.infraconsulting.activitytrack.data.db.MaterialEntity
import it.infraconsulting.activitytrack.data.db.PlaceEntity
import it.infraconsulting.activitytrack.data.db.RoleEntity
import it.infraconsulting.activitytrack.data.db.TagEntity
import it.infraconsulting.activitytrack.data.db.WorkScheduleEntity
import it.infraconsulting.activitytrack.ui.entry.changed
import it.infraconsulting.activitytrack.ui.entry.changedText
import it.infraconsulting.activitytrack.ui.entry.mergedJson

/*
 * The dialogs of the master data save as the forms do (FormMerge.kt, issue
 * #199): only the fields changed since the dialog opened, over the record
 * stored [now]. A point with its radius and an interval go as a whole.
 */
internal fun merged(opened: CompanyEntity, typed: CompanyEntity, now: CompanyEntity) = now.copy(
	name = changed(opened.name, typed.name, now.name), archived = changed(opened.archived, typed.archived, now.archived),
	color = changed(opened.color, typed.color, now.color), externalCode = changedText(opened.externalCode, typed.externalCode, now.externalCode),
	connectorId = changed(opened.connectorId, typed.connectorId, now.connectorId),
	connectorConfig = when {
		/* another connector starts from its own options; those typed for one replaced meanwhile mean nothing */
		typed.connectorId != opened.connectorId -> typed.connectorConfig
		now.connectorId != opened.connectorId || typed.connectorConfig == opened.connectorConfig -> now.connectorConfig
		else -> mergedJson(opened.connectorConfig, typed.connectorConfig, now.connectorConfig)
	},
)

internal fun merged(opened: CompanySiteEntity, typed: CompanySiteEntity, now: CompanySiteEntity): CompanySiteEntity {
	val (lat, lon, radius) = changed(Triple(opened.lat, opened.lon, opened.radiusM), Triple(typed.lat, typed.lon, typed.radiusM), Triple(now.lat, now.lon, now.radiusM))
	return now.copy(label = changed(opened.label, typed.label, now.label), lat = lat, lon = lon, radiusM = radius, address = changedText(opened.address, typed.address, now.address))
}

internal fun merged(opened: ClientEntity, typed: ClientEntity, now: ClientEntity) = now.copy(
	name = changed(opened.name, typed.name, now.name), companyId = changed(opened.companyId, typed.companyId, now.companyId),
	archived = changed(opened.archived, typed.archived, now.archived), color = changed(opened.color, typed.color, now.color),
)

internal fun merged(opened: ClientSiteEntity, typed: ClientSiteEntity, now: ClientSiteEntity): ClientSiteEntity {
	val (lat, lon, radius) = changed(Triple(opened.lat, opened.lon, opened.radiusM), Triple(typed.lat, typed.lon, typed.radiusM), Triple(now.lat, now.lon, now.radiusM))
	return now.copy(label = changed(opened.label, typed.label, now.label), lat = lat, lon = lon, radiusM = radius, address = changedText(opened.address, typed.address, now.address))
}

internal fun merged(opened: PlaceEntity, typed: PlaceEntity, now: PlaceEntity): PlaceEntity {
	val (lat, lon, radius) = changed(Triple(opened.lat, opened.lon, opened.radiusM), Triple(typed.lat, typed.lon, typed.radiusM), Triple(now.lat, now.lon, now.radiusM))
	return now.copy(kind = changed(opened.kind, typed.kind, now.kind), label = changed(opened.label, typed.label, now.label), lat = lat, lon = lon, radiusM = radius)
}

internal fun merged(opened: RoleEntity, typed: RoleEntity, now: RoleEntity) =
	now.copy(name = changed(opened.name, typed.name, now.name), archived = changed(opened.archived, typed.archived, now.archived))

internal fun merged(opened: TagEntity, typed: TagEntity, now: TagEntity) = now.copy(
	name = changed(opened.name, typed.name, now.name), color = changed(opened.color, typed.color, now.color), archived = changed(opened.archived, typed.archived, now.archived),
)

internal fun merged(opened: ActivityPresetEntity, typed: ActivityPresetEntity, now: ActivityPresetEntity) = now.copy(
	text = changed(opened.text, typed.text, now.text), defaultRoleId = changed(opened.defaultRoleId, typed.defaultRoleId, now.defaultRoleId),
	companyId = changed(opened.companyId, typed.companyId, now.companyId),
)

internal fun merged(opened: WorkScheduleEntity, typed: WorkScheduleEntity, now: WorkScheduleEntity): WorkScheduleEntity {
	val (start, end) = changed(opened.startMin to opened.endMin, typed.startMin to typed.endMin, now.startMin to now.endMin)
	return now.copy(startMin = start, endMin = end)
}

internal fun merged(opened: ContactEntity, typed: ContactEntity, now: ContactEntity) = now.copy(
	name = changed(opened.name, typed.name, now.name), clientId = changed(opened.clientId, typed.clientId, now.clientId), email = changedText(opened.email, typed.email, now.email),
)

/* the numbers one by one: those added and removed in the dialog, over the stored ones */
internal fun mergedNumbers(opened: List<String>, typed: List<String>, now: List<String>): List<String> {
	val t = typed.map { it.trim() }.filter { it.isNotEmpty() }
	return now.filter { it in t || it !in opened } + t.filter { it !in opened && it !in now }
}

internal fun merged(opened: MaterialEntity, typed: MaterialEntity, now: MaterialEntity) = now.copy(
	name = changed(opened.name, typed.name, now.name), unit = changedText(opened.unit, typed.unit, now.unit),
	unitCostCents = changed(opened.unitCostCents, typed.unitCostCents, now.unitCostCents), companyId = changed(opened.companyId, typed.companyId, now.companyId),
	archived = changed(opened.archived, typed.archived, now.archived),
)

internal fun merged(opened: EntryMaterialEntity, typed: EntryMaterialEntity, now: EntryMaterialEntity) = now.copy(
	materialId = changed(opened.materialId, typed.materialId, now.materialId), description = changed(opened.description, typed.description, now.description),
	quantity = changed(opened.quantity, typed.quantity, now.quantity), unit = changedText(opened.unit, typed.unit, now.unit),
	unitCostCents = changed(opened.unitCostCents, typed.unitCostCents, now.unitCostCents),
)
