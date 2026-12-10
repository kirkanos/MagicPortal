package net.kirkanos.mtgportal.core.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

private val Context.settingsStore by preferencesDataStore(name = "settings")

/**
 * Persistent settings: the server address and the encrypted upload password.
 *
 * The values are mirrored into StateFlows because the HTTP interceptors read
 * them synchronously on every request. The file is read once at start - a few
 * bytes, before the first screen exists.
 */
class SettingsRepository(
    private val context: Context,
    private val defaultBaseUrl: String,
    private val secrets: SecretStore,
) {
    private val baseUrlKey = stringPreferencesKey("base_url")
    private val secretKey = stringPreferencesKey("upload_password")
    private val editionTypesKey = stringPreferencesKey("editions_type_filter")
    private val lastBinderKey = stringPreferencesKey("last_scan_binder")
    private val pendingExportKey = stringPreferencesKey("pending_export")
    private val debugModeKey = booleanPreferencesKey("debug_mode")

    private val _baseUrl: MutableStateFlow<String>
    private val _secret: MutableStateFlow<String?>
    private val _editionTypes: MutableStateFlow<String?>
    private val _lastBinder: MutableStateFlow<String?>
    private val _pendingExport: MutableStateFlow<String?>
    private val _debugMode: MutableStateFlow<Boolean>
    private val sorts: MutableMap<String, String>

    init {
        val prefs = runBlocking { context.settingsStore.data.first() }
        _baseUrl = MutableStateFlow(prefs[baseUrlKey] ?: defaultBaseUrl)
        _secret = MutableStateFlow(prefs[secretKey]?.let(secrets::decrypt))
        _editionTypes = MutableStateFlow(prefs[editionTypesKey])
        _lastBinder = MutableStateFlow(prefs[lastBinderKey])
        _pendingExport = MutableStateFlow(prefs[pendingExportKey])
        _debugMode = MutableStateFlow(prefs[debugModeKey] ?: false)
        sorts = prefs.asMap().entries
            .filter { it.key.name.startsWith(SORT_PREFIX) }
            .associate { it.key.name.removePrefix(SORT_PREFIX) to it.value.toString() }
            .toMutableMap()
    }

    /** The server address; empty until the first-run setup has stored one. */
    val baseUrl: StateFlow<String> = _baseUrl.asStateFlow()

    val hasServer: Boolean get() = _baseUrl.value.isNotEmpty()

    /** The upload password in clear, only in memory. */
    val secret: StateFlow<String?> = _secret.asStateFlow()

    suspend fun setBaseUrl(url: String) {
        val clean = normalizeUrl(url).ifEmpty { defaultBaseUrl }
        if (clean.isEmpty()) return
        context.settingsStore.edit { it[baseUrlKey] = clean }
        _baseUrl.value = clean
    }

    suspend fun setSecret(pw: String?) {
        context.settingsStore.edit {
            if (pw.isNullOrEmpty()) it.remove(secretKey) else it[secretKey] = secrets.encrypt(pw)
        }
        _secret.value = pw?.takeIf { it.isNotEmpty() }
    }

    /** The editions page's set-type filter, like localStorage['mtg_editions_type'] on the web. */
    val editionTypes: StateFlow<String?> = _editionTypes.asStateFlow()

    suspend fun setEditionTypes(encoded: String) {
        context.settingsStore.edit { it[editionTypesKey] = encoded }
        _editionTypes.value = encoded
    }

    /** The binder the last scan went into ("type|name"), offered first next time. */
    val lastBinder: StateFlow<String?> = _lastBinder.asStateFlow()

    suspend fun setLastBinder(encoded: String) {
        context.settingsStore.edit { it[lastBinderKey] = encoded }
        _lastBinder.value = encoded
    }

    /** An export for ManaBox that is not confirmed yet; "" when none. */
    val pendingExport: StateFlow<String?> = _pendingExport.asStateFlow()

    suspend fun setPendingExport(encoded: String) {
        context.settingsStore.edit { it[pendingExportKey] = encoded }
        _pendingExport.value = encoded
    }

    /** Debug mode: the scanner sends what it saw (with pictures) to the server. Off by default. */
    val debugMode: StateFlow<Boolean> = _debugMode.asStateFlow()

    suspend fun setDebugMode(on: Boolean) {
        context.settingsStore.edit { it[debugModeKey] = on }
        _debugMode.value = on
    }

    /** A screen's last sort order, like localStorage['mtg_sort_<page>'] on the web. */
    fun sortFor(page: String): String? = sorts[page]

    suspend fun setSort(page: String, sort: String) {
        if (sorts[page] == sort) return
        sorts[page] = sort
        context.settingsStore.edit { it[stringPreferencesKey(SORT_PREFIX + page)] = sort }
    }

    companion object {
        private const val SORT_PREFIX = "sort_"

        /**
         * What someone types into the address field, as a base URL: trimmed,
         * no trailing slash, https:// when no scheme is given - the release
         * build talks HTTPS only.
         */
        fun normalizeUrl(input: String): String {
            val s = input.trim().trimEnd('/')
            if (s.isEmpty() || "://" in s) return s
            return "https://$s"
        }
    }
}
