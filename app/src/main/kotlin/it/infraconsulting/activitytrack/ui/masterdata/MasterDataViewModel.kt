/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.ui.masterdata

import kotlinx.coroutines.flow.map
import it.infraconsulting.activitytrack.domain.settings.OrderedList
import it.infraconsulting.activitytrack.domain.settings.ListOrders
import it.infraconsulting.activitytrack.domain.settings.ListOrder
import it.infraconsulting.activitytrack.data.settings.SettingsRepository
import it.infraconsulting.activitytrack.data.db.ActivityPresetEntity
import it.infraconsulting.activitytrack.data.db.ClientEntity
import it.infraconsulting.activitytrack.data.db.ClientSiteEntity
import it.infraconsulting.activitytrack.data.db.CompanyEntity
import it.infraconsulting.activitytrack.data.db.CompanySiteEntity
import it.infraconsulting.activitytrack.data.db.DayOffEntity
import it.infraconsulting.activitytrack.data.db.PlaceEntity
import it.infraconsulting.activitytrack.data.db.RoleEntity
import it.infraconsulting.activitytrack.data.db.WorkScheduleEntity
import it.infraconsulting.activitytrack.data.repo.MasterDataRepository
import it.infraconsulting.activitytrack.data.repo.ValidationException
import it.infraconsulting.activitytrack.ui.ActionViewModel
import it.infraconsulting.activitytrack.ui.common.parseDate
import kotlinx.coroutines.flow.StateFlow

/*
 * Shared by the master-data screens: they are small CRUD lists over the same
 * repository, so one ViewModel per feature instead of one per screen.
 */
class MasterDataViewModel(private val repo: MasterDataRepository, private val settings: SettingsRepository) : ActionViewModel() {
	/* list orders (M16) */
	val orders = settings.settings.map { it.listOrders }.state(ListOrders())

	fun setOrder(list: OrderedList, order: ListOrder) = run { settings.update { it.copy(listOrders = it.listOrders.with(list, order)) } }
	fun reorder(list: OrderedList, ids: List<Long>) = run { repo.reorder(list, ids) }

	val companies = repo.companies.state(emptyList())
	val clients = repo.clients.state(emptyList())
	val roles = repo.roles.state(emptyList())
	val tags = repo.tags.state(emptyList())
	val presets = repo.presets.state(emptyList())
	val places = repo.places.state(emptyList())
	val schedule = repo.schedule.state(emptyList())
	val lunchBreaks = repo.lunchBreaks.state(emptyList())
	val daysOff = repo.daysOff.state(emptyList())

	private val companySiteFlows = HashMap<Long, StateFlow<List<CompanySiteEntity>>>()
	private val clientSiteFlows = HashMap<Long, StateFlow<List<ClientSiteEntity>>>()

	fun companySites(companyId: Long) =
		companySiteFlows.getOrPut(companyId) { repo.companySites(companyId).state(emptyList()) }

	fun clientSites(clientId: Long) =
		clientSiteFlows.getOrPut(clientId) { repo.clientSites(clientId).state(emptyList()) }

	/* a new record (id 0) as [typed]; an existing one: only what differs from the one [opened] (MasterMerge.kt) */
	fun save(opened: CompanyEntity, typed: CompanyEntity, done: () -> Unit) = runOnce(done) {
		if (typed.id == 0L) repo.saveCompany(typed) else repo.edit({ repo.company(typed.id) }) { repo.saveCompany(merged(opened, typed, it)) }
	}
	fun delete(c: CompanyEntity, done: () -> Unit) = run(done) { repo.deleteCompany(c) }
	fun save(opened: CompanySiteEntity, typed: CompanySiteEntity, done: () -> Unit) = runOnce(done) {
		if (typed.id == 0L) repo.saveCompanySite(typed) else repo.edit({ repo.companySite(typed.id) }) { repo.saveCompanySite(merged(opened, typed, it)) }
	}
	fun delete(s: CompanySiteEntity, done: () -> Unit) = run(done) { repo.deleteCompanySite(s) }
	fun save(opened: ClientEntity, typed: ClientEntity, done: () -> Unit) = runOnce(done) {
		if (typed.id == 0L) repo.saveClient(typed) else repo.edit({ repo.client(typed.id) }) { repo.saveClient(merged(opened, typed, it)) }
	}
	fun delete(c: ClientEntity, done: () -> Unit) = run(done) { repo.deleteClient(c) }
	fun save(opened: ClientSiteEntity, typed: ClientSiteEntity, done: () -> Unit) = runOnce(done) {
		if (typed.id == 0L) repo.saveClientSite(typed) else repo.edit({ repo.clientSite(typed.id) }) { repo.saveClientSite(merged(opened, typed, it)) }
	}
	fun delete(s: ClientSiteEntity, done: () -> Unit) = run(done) { repo.deleteClientSite(s) }
	fun save(opened: RoleEntity, typed: RoleEntity, done: () -> Unit) = runOnce(done) {
		if (typed.id == 0L) repo.saveRole(typed) else repo.edit({ repo.role(typed.id) }) { repo.saveRole(merged(opened, typed, it)) }
	}
	fun delete(r: RoleEntity, done: () -> Unit) = run(done) { repo.deleteRole(r) }
	fun save(opened: it.infraconsulting.activitytrack.data.db.TagEntity, typed: it.infraconsulting.activitytrack.data.db.TagEntity, done: () -> Unit) = runOnce(done) {
		if (typed.id == 0L) repo.saveTag(typed) else repo.edit({ repo.tag(typed.id) }) { repo.saveTag(merged(opened, typed, it)) }
	}
	fun delete(t: it.infraconsulting.activitytrack.data.db.TagEntity, done: () -> Unit) = run(done) { repo.deleteTag(t) }
	fun save(opened: ActivityPresetEntity, typed: ActivityPresetEntity, done: () -> Unit) = runOnce(done) {
		if (typed.id == 0L) repo.savePreset(typed) else repo.edit({ repo.preset(typed.id) }) { repo.savePreset(merged(opened, typed, it)) }
	}
	fun delete(p: ActivityPresetEntity, done: () -> Unit) = run(done) { repo.deletePreset(p) }
	fun save(opened: PlaceEntity, typed: PlaceEntity, done: () -> Unit) = runOnce(done) {
		if (typed.id == 0L) repo.savePlace(typed) else repo.edit({ repo.place(typed.id) }) { repo.savePlace(merged(opened, typed, it)) }
	}
	fun delete(p: PlaceEntity, done: () -> Unit) = run(done) { repo.deletePlace(p) }
	fun save(opened: WorkScheduleEntity, typed: WorkScheduleEntity, done: () -> Unit) = runOnce(done) {
		if (typed.id == 0L) repo.saveSchedule(typed) else repo.edit({ repo.schedule(typed.id) }) { repo.saveSchedule(merged(opened, typed, it)) }
	}
	fun delete(s: WorkScheduleEntity, done: () -> Unit) = run(done) { repo.deleteSchedule(s) }
	fun setLunch(day: Int, start: Int, end: Int, done: () -> Unit) = run(done) { repo.setLunchBreak(day, start, end) }
	fun clearLunch(day: Int, done: () -> Unit) = run(done) { repo.clearLunchBreak(day) }
	fun saveDayOff(date: String, note: String, done: () -> Unit) = run(done) {
		repo.saveDayOff(parseDate(date) ?: throw ValidationException(ValidationException.Reason.INVALID_DATE), note)
	}
	fun delete(d: DayOffEntity, done: () -> Unit) = run(done) { repo.deleteDayOff(d) }
}
