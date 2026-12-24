/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.ui.entry

import it.infraconsulting.activitytrack.data.db.SegmentEntity
import it.infraconsulting.activitytrack.data.db.TimeEntryEntity
import it.infraconsulting.activitytrack.data.repo.EntryDetails
import it.infraconsulting.activitytrack.data.repo.SegmentInput
import it.infraconsulting.activitytrack.data.repo.TodoRequest
import it.infraconsulting.activitytrack.ui.common.parseDate
import it.infraconsulting.activitytrack.ui.common.parseHhMm
import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/*
 * What a form saves (issue #199): only the fields the user changed since it
 * opened, the others keep what is stored now, which a sync, a widget or a
 * notification may have changed meanwhile. Fields that make sense together
 * (company, client and contact; a place and its kind; a day and its times) go
 * together.
 */

/* The value to save of one field: [typed] when it is not the [opened] one, else the one stored [now]. */
internal fun <T> changed(opened: T, typed: T, now: T): T = if (typed == opened) now else typed

private fun text(s: String?): String = s?.trim().orEmpty()

internal fun changedText(opened: String?, typed: String?, now: String?): String? = if (text(typed) == text(opened)) now else typed

/*
 * The descriptive fields of the detail. [proposed] is the place the form
 * filled in by itself: it does not replace one stored meanwhile.
 */
internal fun mergedDetails(opened: TimeEntryEntity, typed: EntryDetails, now: TimeEntryEntity, proposed: PlaceProposal? = null): EntryDetails {
	val (company, client) = changed(opened.companyId to opened.clientId, typed.companyId to typed.clientId, now.companyId to now.clientId)
	/* a contact belongs to its client: the one picked goes with the client it was picked for */
	val contact = if (client == typed.clientId) changed(opened.contactId, typed.contactId, now.contactId) else now.contactId
	val openedPlace = text(opened.locality) to opened.locationKind
	val typedPlace = text(typed.locality) to typed.locationKind
	val nowPlace = text(now.locality) to now.locationKind
	val untouched = proposed != null && typedPlace == text(proposed.label) to proposed.kind && nowPlace.first.isNotEmpty()
	val (place, kind) = if (untouched) nowPlace else changed(openedPlace, typedPlace, nowPlace)
	return EntryDetails(
		companyId = company, clientId = client, roleId = changed(opened.roleId, typed.roleId, now.roleId),
		activity = changedText(opened.activity, typed.activity, now.activity), locality = place, locationKind = kind,
		notes = changedText(opened.notes, typed.notes, now.notes), contactId = contact,
	)
}

/* The to-do fields of the detail: the plan and the deadline each as a whole. */
internal fun mergedTodoFields(opened: TodoFields, typed: TodoFields, now: TodoFields): TodoFields {
	val (day, start, length) = changed(opened.plan, typed.plan, now.plan)
	val (due, dueMin) = changed(opened.due, typed.due, now.due)
	return TodoFields(day, start, length, due, dueMin, changed(opened.priority, typed.priority, now.priority))
}

internal fun TimeEntryEntity.todoFields() = TodoFields(planEpochDay, planStartMin, durationMin, dueEpochDay, dueTimeMin, priority)

private val TodoFields.plan get() = Triple(planEpochDay, planStartMin, durationMin)
private val TodoFields.due get() = dueEpochDay to dueTimeMin

/*
 * "Da fare" edited: the request as [typed] over the activity stored [now].
 * [opened] is the request the form gives when nothing is touched, so what it
 * cannot show (a block past midnight) is no change either.
 */
internal fun mergedTodo(opened: TodoRequest, typed: TodoRequest, now: TodoRequest, defaults: Set<String> = emptySet()): TodoRequest {
	val (company, client) = changed(opened.companyId to opened.clientId, typed.companyId to typed.clientId, now.companyId to now.clientId)
	val t = mergedTodoFields(opened.fields(), typed.fields(), now.fields())
	return typed.copy(
		companyId = company, clientId = client, activity = changedText(opened.activity, typed.activity, now.activity),
		notes = changedText(opened.notes, typed.notes, now.notes), roleId = now.roleId,
		planEpochDay = t.planEpochDay, planStartMin = t.planStartMin, durationMin = t.durationMin,
		dueEpochDay = t.dueEpochDay, dueTimeMin = t.dueTimeMin, priority = t.priority,
		planned = changed(opened.planned, typed.planned, now.planned),
		pluginFields = mergedJson(opened.pluginFields, typed.pluginFields, now.pluginFields, defaults),
		locality = changedText(opened.locality, typed.locality, now.locality),
	)
}

private fun TodoRequest.fields() = TodoFields(planEpochDay, planStartMin, durationMin, dueEpochDay, dueTimeMin, priority)

/*
 * The management system's fields, key by key; null (no form shown) leaves the
 * stored ones. [defaults] are the keys the form filled in by itself: they do
 * not replace a value stored meanwhile.
 */
internal fun mergedJson(opened: String?, typed: String?, now: String?, defaults: Set<String> = emptySet()): String? {
	val t = json(typed) ?: return null
	val o = json(opened).orEmpty()
	val n = json(now).orEmpty()
	val out = LinkedHashMap<String, JsonElement>()
	for (k in n.keys + t.keys)
		(if (k in defaults && k in n) n[k] else changed(o[k], t[k], n[k]))?.let { out[k] = it }
	return if (out.isEmpty() && n.isEmpty()) null else JsonObject(out).toString()
}

/* The request that saves a TODO activity as it is stored. */
internal fun todoRequestOf(e: TimeEntryEntity, segments: List<SegmentEntity>) = TodoRequest(
	companyId = e.companyId, clientId = e.clientId, activity = e.activity, notes = e.notes, roleId = e.roleId,
	dueEpochDay = e.dueEpochDay, dueTimeMin = e.dueTimeMin, planEpochDay = e.planEpochDay, planStartMin = e.planStartMin,
	durationMin = e.durationMin, priority = e.priority, planned = plannedOf(segments), externalKey = e.externalKey, pluginFields = e.pluginFields,
)

internal fun plannedOf(segments: List<SegmentEntity>): List<SegmentInput> =
	segments.mapNotNull { s -> s.endUtcMs?.takeIf { s.planned }?.let { SegmentInput(s.kind, s.startUtcMs, it, s.kmDeclared) } }

private fun json(s: String?): JsonObject? = s?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }

/* The plan, deadline and priority as typed, or the first one that does not read. */
internal sealed interface TypedTodo {
	data class Read(val fields: TodoFields) : TypedTodo
	data object BadDate : TypedTodo
	data object BadTime : TypedTodo
	data object BadLength : TypedTodo
}

/*
 * The to-do fields from the texts of the detail. A duration without a start
 * and a due time without a day are not shown by the form (their field goes
 * with the one it hangs on), so what is left in them counts for nothing: it
 * made Salva fail with no field to correct.
 */
internal fun typedTodo(planDate: String, planTime: String, duration: String, dueDate: String, dueTime: String, priority: Int): TypedTodo {
	fun date(s: String): Result<LocalDate?> = if (s.isBlank()) Result.success(null) else runCatching { parseDate(s)!! }
	fun time(s: String): Result<Int?> = if (s.isBlank()) Result.success(null) else runCatching { parseHhMm(s)!!.also { require(it < 1440) } }
	val pd = date(planDate)
	val dd = date(dueDate)
	if (pd.isFailure || dd.isFailure)
		return TypedTodo.BadDate
	val pt = time(planTime)
	val dt = if (dueDate.isBlank()) Result.success(null) else time(dueTime)
	if (pt.isFailure || dt.isFailure)
		return TypedTodo.BadTime
	val length = duration.trim().takeIf { it.isNotEmpty() && pt.getOrNull() != null }
	val min = length?.let { it.toIntOrNull() ?: return TypedTodo.BadLength }
	return TypedTodo.Read(TodoFields(pd.getOrNull()?.toEpochDay(), pt.getOrNull(), min, dd.getOrNull()?.toEpochDay(), dt.getOrNull(), priority))
}
