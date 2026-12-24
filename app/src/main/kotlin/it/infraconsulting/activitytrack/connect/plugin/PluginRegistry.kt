/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.connect.plugin

import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
import it.infraconsulting.activitytrack.ActivityTrackApp
import it.infraconsulting.activitytrack.R
import it.infraconsulting.activitytrack.data.db.CompanyEntity
import it.infraconsulting.activitytrack.data.storage.UserDataDir
import it.infraconsulting.activitytrack.domain.plugin.Auth
import it.infraconsulting.activitytrack.domain.plugin.Plugin
import it.infraconsulting.activitytrack.domain.plugin.PluginClient
import it.infraconsulting.activitytrack.domain.plugin.PluginEnv
import it.infraconsulting.activitytrack.domain.plugin.PluginParser
import it.infraconsulting.activitytrack.domain.plugin.PluginResult
import it.infraconsulting.activitytrack.domain.plugin.PluginTrust
import it.infraconsulting.activitytrack.domain.plugin.StaticAuthorizer
import it.infraconsulting.activitytrack.domain.policy.PolicyError
import it.infraconsulting.activitytrack.domain.policy.PolicyGate
import it.infraconsulting.activitytrack.domain.policy.PolicySignature
import it.infraconsulting.activitytrack.policy.PolicyLoader
import it.infraconsulting.activitytrack.policy.TrustPrompts
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/*
 * The integration plugins of the data folder (issue #48 B2): the .json files in plugins/,
 * read with the policy check (start, foreground). A policy listing
 * integrations allows only those, enabled; with a signed policy in force
 * every plugin must carry <file>.sig by the same CN (owner, answer 2).
 * A refused file is notified once, until it changes. An unsigned plugin,
 * new or with other addresses than the version last confirmed, waits for
 * the user's confirmation (PluginTrust, TrustPrompts) and is not used
 * until then.
 */
class PluginRegistry(private val app: ActivityTrackApp) {
	private val _plugins = MutableStateFlow<Map<String, Plugin>>(emptyMap())
	val plugins: StateFlow<Map<String, Plugin>> = _plugins.asStateFlow()

	/* files refused, by fingerprint: notified once */
	private val seen = app.getSharedPreferences("plugins_refused", Context.MODE_PRIVATE)

	/* the user's answers per file: "confirmed/<file>" (PluginTrust.Confirmed), "refused/<file>" and "asked/<file>" (fingerprints) */
	private val trust = app.getSharedPreferences("plugins_trust", Context.MODE_PRIVATE)

	/*
	 * Whether [plugins] says which there are: false in a fresh process until
	 * they are read, and while the data folder or one of the files cannot be.
	 * A plugin missing then may well be there (issue #199).
	 */
	private val _loaded = MutableStateFlow(false)
	val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

	fun plugin(id: String): Plugin? = _plugins.value[id]

	/* For work in the background: the plugins read if they were not yet; false when they cannot be. */
	suspend fun ensureLoaded(): Boolean {
		if (!_loaded.value)
			PolicyLoader.loadPlugins(app)
		return _loaded.value
	}

	suspend fun reload() {
		val c = app.container
		val tree = c.settings.current().rootUri?.toUri()
		if (tree == null || !c.userDataDir.isAccessible(tree)) {
			_plugins.value = emptyMap()
			/* no folder chosen: surely no plugin */
			_loaded.value = tree == null
			return
		}
		var complete = true
		/* a fresh process may not have read the policy yet: the one stored */
		val policy = c.policies.loaded()
		val allowed = policy.integrations.takeIf { it.isNotEmpty() }?.filterValues { it.enabled }?.values?.map { it.plugin }?.toSet()
		val pinned = c.policies.gateState().pinnedCn
		val files = c.userDataDir.list(tree, UserDataDir.Sub.PLUGINS).associateBy { it.name }
		val out = LinkedHashMap<String, Plugin>()
		val asks = ArrayList<TrustPrompts.PluginPrompt>()
		for ((name, file) in files.toSortedMap()) {
			if (!name.endsWith(".json") || (allowed != null && name !in allowed))
				continue
			val bytes = read(file.uri)
			if (bytes == null) {
				complete = false
				continue
			}
			val sig = files["$name.sig"]?.let { read(it.uri) }
			val fingerprint = PolicyGate.fingerprint(bytes, sig)
			/* a broken file is refused, never a crash of the app */
			val errors = try {
				check(name, bytes, sig, pinned)
			} catch (e: kotlinx.coroutines.CancellationException) {
				throw e
			} catch (e: Throwable) {
				Log.e(TAG, "$name: check failed", e)
				listOf(PolicyError("", null, "cannot read the plugin: ${e.javaClass.simpleName} ${e.message.orEmpty()}"))
			}
			if (errors.isNotEmpty()) {
				if (seen.getString(name, null) != fingerprint) {
					seen.edit { putString(name, fingerprint) }
					PolicyLoader.notify(app, app.getString(R.string.plugin_refused_title, name), errors.take(8).joinToString("\n"), name.hashCode())
				}
				Log.w(TAG, "$name refused: ${errors.joinToString("; ")}")
				continue
			}
			seen.edit { remove(name) }
			val text = bytes.toString(Charsets.UTF_8)
			val p = (PluginParser.parse(text, name.removeSuffix(".json")) as PluginResult.Valid).plugin
			/* past check(), a pinned signer means this file is signed by it */
			val endpoints = PluginTrust.endpoints(text)
			when (val d = PluginTrust.decide(fingerprint, endpoints, PluginTrust.decode(trust.getString("confirmed/$name", null)), trust.getString("refused/$name", null), pinned != null)) {
				is PluginTrust.Decision.Use -> {
					if (d.record)
						trust.edit { putString("confirmed/$name", PluginTrust.encode(PluginTrust.Confirmed(fingerprint, endpoints))) }
					out[p.id] = p
				}
				is PluginTrust.Decision.Ask -> {
					asks += TrustPrompts.PluginPrompt(name, p.name.ifEmpty { p.id }, fingerprint, endpoints, d.isNew, d.added, d.removed)
					if (trust.getString("asked/$name", null) != fingerprint) {
						trust.edit { putString("asked/$name", fingerprint) }
						PolicyLoader.notify(app, app.getString(if (d.isNew) R.string.trust_plugin_title_new else R.string.trust_plugin_title_changed, p.name.ifEmpty { p.id }),
							app.getString(R.string.trust_plugin_notice, name, fingerprint.take(16)), name.hashCode())
					}
					Log.i(TAG, "$name waits for confirmation")
				}
				PluginTrust.Decision.Refused -> Log.i(TAG, "$name refused by the user")
			}
		}
		_plugins.value = out
		_loaded.value = complete
		app.trust.plugins.value = asks
		Log.i(TAG, "plugins: ${out.keys.joinToString().ifEmpty { "none" }}")
	}

	/* The user confirmed [p]: its addresses become the ones confirmed for the file. */
	suspend fun confirm(p: TrustPrompts.PluginPrompt) {
		trust.edit {
			putString("confirmed/${p.file}", PluginTrust.encode(PluginTrust.Confirmed(p.fingerprint, p.endpoints)))
			remove("refused/${p.file}")
		}
		app.getSystemService(NotificationManager::class.java).cancel(p.file.hashCode())
		Log.i(TAG, "${p.file} ${p.fingerprint} confirmed by the user")
		PolicyLoader.reloadPlugins(app)
	}

	/* The user refused [p]: not used, not asked again until the file changes. */
	suspend fun decline(p: TrustPrompts.PluginPrompt) {
		trust.edit { putString("refused/${p.file}", p.fingerprint) }
		app.getSystemService(NotificationManager::class.java).cancel(p.file.hashCode())
		Log.i(TAG, "${p.file} ${p.fingerprint} refused by the user")
		PolicyLoader.reloadPlugins(app)
	}

	private fun check(name: String, bytes: ByteArray, sig: ByteArray?, pinned: String?): List<PolicyError> {
		if (bytes.size > MAX_BYTES)
			return listOf(PolicyError("", null, app.getString(R.string.policy_too_large)))
		if (pinned != null) {
			if (sig == null)
				return listOf(PolicyError("", null, "$name must be signed by \"$pinned\", like the policy in force ($name.sig)"))
			val cn = try {
				PolicySignature.verify(bytes, sig, PolicyLoader.trustAnchors())
			} catch (e: PolicySignature.Invalid) {
				return listOf(PolicyError("", null, e.message.orEmpty()))
			}
			if (cn != pinned)
				return listOf(PolicyError("", null, "signed by \"$cn\", but must be signed by \"$pinned\""))
		}
		return when (val r = PluginParser.parse(bytes.toString(Charsets.UTF_8), name.removeSuffix(".json"))) {
			is PluginResult.Invalid -> r.errors
			is PluginResult.Valid -> emptyList()
		}
	}

	private suspend fun read(uri: android.net.Uri): ByteArray? = runCatching {
		withContext(Dispatchers.IO) { app.container.userDataDir.openInput(uri).use { it.readNBytes(MAX_BYTES + 1) } }
	}.getOrNull()

	/*
	 * The expressions' values for [company]: its options (company
	 * connector_config JSON), its secrets (keystore), the phone's zone.
	 */
	fun env(company: CompanyEntity, plugin: Plugin): PluginEnv {
		val values = runCatching { Json.parseToJsonElement(company.connectorConfig ?: "{}") as? JsonObject }.getOrNull()
			?.let { (it["options"] as? JsonObject) ?: it } ?: emptyMap<String, JsonElement>()
		return PluginEnv(plugin, values, { key -> app.secrets.get(company.id, secretField(plugin.id, key)) }, ZoneId.systemDefault())
	}

	/* The HTTP client of [plugin] for [company], with its credentials. */
	fun client(company: CompanyEntity, plugin: Plugin, env: PluginEnv = env(company, plugin)): PluginClient {
		val auth = when (plugin.auth) {
			is Auth.OAuth2Pkce -> app.oauth.authorizer(OAuthPkce.Client.of(company.id, env))
			else -> StaticAuthorizer(plugin.auth, env)
		}
		return PluginClient(plugin, HttpTransport(plugin.http.timeoutSec, app.container.userAgent), auth, { delay(it) })
	}

	companion object {
		private const val TAG = "PluginRegistry"
		private const val MAX_BYTES = 1 shl 20

		/* a secret option of a plugin in the SecretStore */
		fun secretField(pluginId: String, key: String) = "plugin.$pluginId.$key"
	}
}
