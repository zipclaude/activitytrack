/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.data.settings

import it.infraconsulting.activitytrack.domain.policy.Policy
import it.infraconsulting.activitytrack.domain.update.UpdateCheck
import it.infraconsulting.activitytrack.domain.update.UpdateSource
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import it.infraconsulting.activitytrack.domain.settings.EntrySwipe
import it.infraconsulting.activitytrack.domain.settings.OrderedList
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import it.infraconsulting.activitytrack.domain.rounding.ReportRounding
import it.infraconsulting.activitytrack.domain.rounding.RoundingMode
import it.infraconsulting.activitytrack.domain.rounding.RoundingRule
import it.infraconsulting.activitytrack.domain.settings.AppSettings
import it.infraconsulting.activitytrack.domain.settings.GestureSettings
import it.infraconsulting.activitytrack.domain.settings.OnlineService
import it.infraconsulting.activitytrack.domain.settings.UiLanguage
import it.infraconsulting.activitytrack.domain.policy.UiPolicy
import java.io.IOException
import java.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/* One DataStore per process: the delegate must stay top-level. */
private val Context.settingsStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/*
 * Settings persisted in Preferences DataStore. Missing keys fall back to the
 * AppSettings defaults; every write is validated. Key names are persisted:
 * never rename them.
 */
class SettingsRepository(
	context: Context,
	private val policy: StateFlow<Policy> = MutableStateFlow(Policy.NONE),
	/* the policy in force even before [policy] has it (a cold start, issue #199) */
	private val loaded: suspend () -> Policy = { policy.value },
) {
	private val store = context.applicationContext.settingsStore

	/* the values a policy fixes (issue #48) win over the stored ones */
	private val own: Flow<AppSettings> = store.data
		.catch { if (it is IOException) emit(emptyPreferences()) else throw it }
		.map(::read)

	val settings: Flow<AppSettings> = own
		.combine(policy.map { if (it === Policy.NONE) loaded() else it }) { s, p -> p.enforce(s).validated() }
		.distinctUntilChanged()

	suspend fun current(): AppSettings = own.first().let { loaded().enforce(it).validated() }

	/*
	 * Once, at the first start with the language setting: the [system]'s per-app language becomes the user's
	 * choice (UiLanguage.adopted; not under a policy that forces one, [ui]). A marker of its own says it was
	 * done: every write stores the language, so the key being there says nothing.
	 * At every later start a per-app language changed in the system settings while the app was not running
	 * becomes the choice (UiLanguage.atStart): without this the app would put its stored one back.
	 */
	suspend fun adoptLanguage(system: String, ui: UiPolicy) {
		store.edit { p ->
			if (p[K.languageAdopted] != true) {
				p[K.languageAdopted] = true
				p[K.language] = UiLanguage.adopted(p[K.language].orEmpty(), system, ui)
			} else
				p[K.language] = UiLanguage.atStart(p[K.language].orEmpty(), system, ui)
		}
	}

	suspend fun update(transform: (AppSettings) -> AppSettings) {
		val policy = loaded()
		store.edit { p -> write(p, policy.enforce(transform(read(p))).validated()) }
	}

	private object K {
		val confirmInterval = intPreferencesKey("confirm_interval_min")
		val maxConfirmations = intPreferencesKey("max_confirmations")
		val pauseInterval = intPreferencesKey("pause_interval_min")
		val dayStartDelay = intPreferencesKey("day_start_delay_min")
		val planLead = intPreferencesKey("plan_lead_min")
		val planSnooze = intPreferencesKey("plan_snooze_min")
		val movementThreshold = intPreferencesKey("movement_threshold_m")
		val stationaryRadius = intPreferencesKey("stationary_radius_m")
		val stationaryMin = intPreferencesKey("stationary_min")
		val carryOver = intPreferencesKey("carry_over_min")
		val kmFactor = doublePreferencesKey("km_factor")
		val backupRetention = intPreferencesKey("backup_retention")
		val backupEveryHours = intPreferencesKey("backup_every_hours")
		val backupHour = intPreferencesKey("backup_hour")
		val homeFilterEntries = booleanPreferencesKey("home_filter_entries")
		val rootUri = stringPreferencesKey("root_uri")
		val dictationLanguage = stringPreferencesKey("dictation_language")
		val language = stringPreferencesKey("ui_language")
		val languageAdopted = booleanPreferencesKey("ui_language_adopted")
		val calendarId = longPreferencesKey("calendar_id")
		/* "companyId:calendarId,..." */
		val companyCalendars = stringPreferencesKey("company_calendars")
		val todoToStart = stringPreferencesKey("swipe_todo_to_start")
		val todoToEnd = stringPreferencesKey("swipe_todo_to_end")
		val entryToStart = stringPreferencesKey("swipe_entry_to_start")
		val entryToEnd = stringPreferencesKey("swipe_entry_to_end")
		val fullSwipe = booleanPreferencesKey("swipe_full")
		val pastToStart = stringPreferencesKey("swipe_past_to_start")
		val pastToEnd = stringPreferencesKey("swipe_past_to_end")
		val compact = booleanPreferencesKey("display_compact")
		val todoCompany = longPreferencesKey("todo_company_filter")
		/* persisted name kept from the former "today only" filter */
		/* until 0.5.0: a 24-hour switch; read once as 24 h or all */
		val todoNext24h = booleanPreferencesKey("todo_today_only")
		val todoWindow = intPreferencesKey("todo_window_hours")
		val homeTodoWindow = intPreferencesKey("home_todo_window_hours")
		val homeTab = stringPreferencesKey("home_tab")
		val homeClosedWindow = intPreferencesKey("home_closed_window_hours")
		val homeShow = stringSetPreferencesKey("home_show")
		val homeWindow = intPreferencesKey("home_window")
		val widgetTodoWindow = intPreferencesKey("widget_todo_window_hours")
		val agendaView = stringPreferencesKey("agenda_view")
		val todoShowIgnored = booleanPreferencesKey("todo_show_ignored")
		val gestureHintSeen = booleanPreferencesKey("gesture_hint_seen")
		val swipeLearned = booleanPreferencesKey("swipe_learned")
		val suspendHintSeen = booleanPreferencesKey("suspend_hint_seen")
		val lastCompany = longPreferencesKey("last_company_id")
		val lastClient = longPreferencesKey("last_client_id")
		val callsIncoming = booleanPreferencesKey("calls_incoming")
		val callsOutgoing = booleanPreferencesKey("calls_outgoing")
		val callAutoPause = booleanPreferencesKey("call_auto_pause")
		val callProposeEntry = booleanPreferencesKey("call_propose_entry")
		val callsAlways = booleanPreferencesKey("calls_always")
		val trackMapEnabled = booleanPreferencesKey("track_map_enabled")
		val proposeNavigation = booleanPreferencesKey("propose_navigation")
		val offlineMapsEnabled = booleanPreferencesKey("offline_maps_enabled")
		val workSampleMin = intPreferencesKey("work_sample_min")
		val travelSampleSec = intPreferencesKey("travel_sample_sec")
		fun order(list: OrderedList) = stringPreferencesKey("order_${list.name.lowercase()}")
		val editableTimes = booleanPreferencesKey("editable_times")
		val roundStoredTimes = booleanPreferencesKey("round_stored_times")
		val tagsFreeText = booleanPreferencesKey("tags_free_text")
		val updateCheck = booleanPreferencesKey("update_check")
		/* before 0.9.9 only a switch for the betas: read as the beta channel */
		val updateBetas = booleanPreferencesKey("update_betas")
		val updateSource = stringPreferencesKey("update_source")
		val updateUrl = stringPreferencesKey("update_url")
		val updateChannels = stringPreferencesKey("update_channels")

		fun enabled(name: String) = booleanPreferencesKey("${name}_enabled")
		fun endpoint(name: String) = stringPreferencesKey("${name}_endpoint")
		fun mode(name: String) = stringPreferencesKey("round_${name}_mode")
		fun quantum(name: String) = longPreferencesKey("round_${name}_quantum_min")
		fun minimum(name: String) = longPreferencesKey("round_${name}_minimum_min")
	}

	private fun read(p: Preferences): AppSettings {
		val d = AppSettings()
		return AppSettings(
			confirmIntervalMin = p[K.confirmInterval] ?: d.confirmIntervalMin,
			maxConfirmations = p[K.maxConfirmations] ?: d.maxConfirmations,
			pauseIntervalMin = p[K.pauseInterval] ?: d.pauseIntervalMin,
			dayStartDelayMin = p[K.dayStartDelay] ?: d.dayStartDelayMin,
			planLeadMin = p[K.planLead] ?: d.planLeadMin,
			planSnoozeMin = p[K.planSnooze] ?: d.planSnoozeMin,
			movementThresholdM = p[K.movementThreshold] ?: d.movementThresholdM,
			stationaryRadiusM = p[K.stationaryRadius] ?: d.stationaryRadiusM,
			stationaryMin = p[K.stationaryMin] ?: d.stationaryMin,
			carryOverMin = p[K.carryOver] ?: d.carryOverMin,
			kmFactor = p[K.kmFactor] ?: d.kmFactor,
			backupRetention = p[K.backupRetention] ?: d.backupRetention,
			backupEveryHours = p[K.backupEveryHours] ?: d.backupEveryHours,
			backupHour = p[K.backupHour] ?: d.backupHour,
			homeFilterEntries = p[K.homeFilterEntries] ?: d.homeFilterEntries,
			dictationLanguage = p[K.dictationLanguage] ?: d.dictationLanguage,
			language = p[K.language] ?: d.language,
			calendarId = p[K.calendarId],
			companyCalendars = p[K.companyCalendars].orEmpty().split(',').mapNotNull { pair ->
				pair.split(':').takeIf { it.size == 2 }?.let { (c, cal) -> c.toLongOrNull()?.let { k -> cal.toLongOrNull()?.let { k to it } } }
			}.toMap(),
			rootUri = p[K.rootUri],
			gestures = GestureSettings(
				todoToStart = enumOr(p[K.todoToStart], d.gestures.todoToStart),
				todoToEnd = enumOr(p[K.todoToEnd], d.gestures.todoToEnd),
				entryToStart = EntrySwipe.parse(p[K.entryToStart]) ?: d.gestures.entryToStart,
				entryToEnd = EntrySwipe.parse(p[K.entryToEnd]) ?: d.gestures.entryToEnd,
				pastToStart = enumOr(p[K.pastToStart], d.gestures.pastToStart),
				pastToEnd = enumOr(p[K.pastToEnd], d.gestures.pastToEnd),
				fullSwipe = p[K.fullSwipe] ?: d.gestures.fullSwipe,
			),
			compactDisplay = p[K.compact] ?: d.compactDisplay,
			todoCompanyFilter = p[K.todoCompany],
			todoWindowHours = p[K.todoWindow] ?: if (p[K.todoNext24h] == true) 24 else d.todoWindowHours,
			homeTodoWindowHours = p[K.homeTodoWindow] ?: d.homeTodoWindowHours,
			homeTab = p[K.homeTab] ?: d.homeTab,
			homeClosedWindow = p[K.homeClosedWindow] ?: d.homeClosedWindow,
			homeShow = p[K.homeShow] ?: d.homeShow,
			homeWindow = p[K.homeWindow] ?: d.homeWindow,
			widgetTodoWindowHours = p[K.widgetTodoWindow] ?: d.widgetTodoWindowHours,
			agendaView = p[K.agendaView] ?: d.agendaView,
			todoShowIgnored = p[K.todoShowIgnored] ?: d.todoShowIgnored,
			gestureHintSeen = p[K.gestureHintSeen] ?: d.gestureHintSeen,
			swipeLearned = p[K.swipeLearned] ?: d.swipeLearned,
			suspendHintSeen = p[K.suspendHintSeen] ?: d.suspendHintSeen,
			lastCompanyId = p[K.lastCompany],
			lastClientId = p[K.lastClient],
			listOrders = OrderedList.entries.fold(d.listOrders) { o, l -> o.with(l, enumOr(p[K.order(l)], d.listOrders.of(l))) },
			editableTimes = p[K.editableTimes] ?: d.editableTimes,
			roundStoredTimes = p[K.roundStoredTimes] ?: d.roundStoredTimes,
			tagsFreeText = p[K.tagsFreeText] ?: d.tagsFreeText,
			updateCheck = p[K.updateCheck] ?: d.updateCheck,
			updateSource = p[K.updateSource]?.let { n -> runCatching { UpdateSource.valueOf(n) }.getOrNull() } ?: d.updateSource,
			updateUrl = p[K.updateUrl] ?: d.updateUrl,
			updateChannels = p[K.updateChannels]?.let(UpdateCheck::channelsOf)
				?: if (p[K.updateBetas] == true) setOf("prod", "beta") else d.updateChannels,
			callsIncoming = p[K.callsIncoming] ?: d.callsIncoming,
			callsOutgoing = p[K.callsOutgoing] ?: d.callsOutgoing,
			callAutoPause = p[K.callAutoPause] ?: d.callAutoPause,
			callProposeEntry = p[K.callProposeEntry] ?: d.callProposeEntry,
			callsAlways = p[K.callsAlways] ?: d.callsAlways,
			trackMapEnabled = p[K.trackMapEnabled] ?: d.trackMapEnabled,
			proposeNavigation = p[K.proposeNavigation] ?: d.proposeNavigation,
			workSampleMin = p[K.workSampleMin] ?: d.workSampleMin,
			travelSampleSec = p[K.travelSampleSec] ?: d.travelSampleSec,
			nominatim = readService(p, "nominatim", d.nominatim),
			osrm = readService(p, "osrm", d.osrm),
			tiles = readService(p, "tiles", d.tiles),
			offlineMapsEnabled = p[K.offlineMapsEnabled] ?: d.offlineMapsEnabled,
			rounding = ReportRounding(
				readRule(p, "work", d.rounding.work),
				readRule(p, "travel", d.rounding.travel),
				readRule(p, "pause", d.rounding.pause),
			),
		).validated()
	}

	private fun write(p: MutablePreferences, s: AppSettings) {
		p[K.confirmInterval] = s.confirmIntervalMin
		p[K.maxConfirmations] = s.maxConfirmations
		p[K.pauseInterval] = s.pauseIntervalMin
		p[K.dayStartDelay] = s.dayStartDelayMin
		p[K.planLead] = s.planLeadMin
		p[K.planSnooze] = s.planSnoozeMin
		p[K.movementThreshold] = s.movementThresholdM
		p[K.stationaryRadius] = s.stationaryRadiusM
		p[K.stationaryMin] = s.stationaryMin
		p[K.carryOver] = s.carryOverMin
		p[K.kmFactor] = s.kmFactor
		p[K.backupRetention] = s.backupRetention
		p[K.backupEveryHours] = s.backupEveryHours
		p[K.backupHour] = s.backupHour
		p[K.homeFilterEntries] = s.homeFilterEntries
		p[K.dictationLanguage] = s.dictationLanguage
		p[K.language] = s.language
		s.calendarId?.let { p[K.calendarId] = it } ?: p.remove(K.calendarId)
		p[K.companyCalendars] = s.companyCalendars.entries.joinToString(",") { "${it.key}:${it.value}" }
		s.rootUri.let { if (it != null) p[K.rootUri] = it else p.remove(K.rootUri) }
		p[K.todoToStart] = s.gestures.todoToStart.name
		p[K.todoToEnd] = s.gestures.todoToEnd.name
		p[K.entryToStart] = s.gestures.entryToStart.name
		p[K.entryToEnd] = s.gestures.entryToEnd.name
		p[K.fullSwipe] = s.gestures.fullSwipe
		p[K.pastToStart] = s.gestures.pastToStart.name
		p[K.pastToEnd] = s.gestures.pastToEnd.name
		p[K.compact] = s.compactDisplay
		s.todoCompanyFilter?.let { p[K.todoCompany] = it } ?: p.remove(K.todoCompany)
		p[K.todoWindow] = s.todoWindowHours
		p[K.homeTodoWindow] = s.homeTodoWindowHours
		p[K.homeTab] = s.homeTab
		p[K.homeClosedWindow] = s.homeClosedWindow
		p[K.homeShow] = s.homeShow
		p[K.homeWindow] = s.homeWindow
		p[K.widgetTodoWindow] = s.widgetTodoWindowHours
		p[K.agendaView] = s.agendaView
		p.remove(K.todoNext24h)
		p[K.todoShowIgnored] = s.todoShowIgnored
		p[K.gestureHintSeen] = s.gestureHintSeen
		p[K.swipeLearned] = s.swipeLearned
		p[K.suspendHintSeen] = s.suspendHintSeen
		s.lastCompanyId?.let { p[K.lastCompany] = it } ?: p.remove(K.lastCompany)
		s.lastClientId?.let { p[K.lastClient] = it } ?: p.remove(K.lastClient)
		OrderedList.entries.forEach { p[K.order(it)] = s.listOrders.of(it).name }
		p[K.editableTimes] = s.editableTimes
		p[K.roundStoredTimes] = s.roundStoredTimes
		p[K.tagsFreeText] = s.tagsFreeText
		p[K.updateCheck] = s.updateCheck
		p[K.updateSource] = s.updateSource.name
		p[K.updateUrl] = s.updateUrl
		p[K.updateChannels] = s.updateChannels.joinToString(",")
		p[K.callsIncoming] = s.callsIncoming
		p[K.callsOutgoing] = s.callsOutgoing
		p[K.callAutoPause] = s.callAutoPause
		p[K.callProposeEntry] = s.callProposeEntry
		p[K.callsAlways] = s.callsAlways
		p[K.trackMapEnabled] = s.trackMapEnabled
		p[K.proposeNavigation] = s.proposeNavigation
		p[K.workSampleMin] = s.workSampleMin
		p[K.travelSampleSec] = s.travelSampleSec
		writeService(p, "nominatim", s.nominatim)
		writeService(p, "osrm", s.osrm)
		writeService(p, "tiles", s.tiles)
		p[K.offlineMapsEnabled] = s.offlineMapsEnabled
		writeRule(p, "work", s.rounding.work)
		writeRule(p, "travel", s.rounding.travel)
		writeRule(p, "pause", s.rounding.pause)
	}

	/* an unknown stored name (renamed constant, newer app) falls back to the default */
	private inline fun <reified E : Enum<E>> enumOr(name: String?, default: E): E =
		name?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: default

	private fun readService(p: Preferences, name: String, d: OnlineService) =
		OnlineService(p[K.enabled(name)] ?: d.enabled, p[K.endpoint(name)] ?: d.endpoint)

	private fun writeService(p: MutablePreferences, name: String, s: OnlineService) {
		p[K.enabled(name)] = s.enabled
		p[K.endpoint(name)] = s.endpoint
	}

	private fun readRule(p: Preferences, name: String, d: RoundingRule): RoundingRule {
		val mode = p[K.mode(name)]?.let { runCatching { RoundingMode.valueOf(it) }.getOrNull() } ?: d.mode
		val q = p[K.quantum(name)]?.takeIf { it > 0 }?.let(Duration::ofMinutes) ?: d.quantum
		val m = p[K.minimum(name)]?.takeIf { it >= 0 }?.let(Duration::ofMinutes) ?: d.minimum
		return RoundingRule(mode, q, m)
	}

	private fun writeRule(p: MutablePreferences, name: String, r: RoundingRule) {
		p[K.mode(name)] = r.mode.name
		p[K.quantum(name)] = r.quantum.toMinutes()
		p[K.minimum(name)] = r.minimum.toMinutes()
	}
}
