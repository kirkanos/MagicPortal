package net.kirkanos.mtgportal.di

import android.content.Context
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.svg.SvgDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import net.kirkanos.mtgportal.BuildConfig
import net.kirkanos.mtgportal.core.data.AuthRepository
import net.kirkanos.mtgportal.core.data.BinderTarget
import net.kirkanos.mtgportal.core.data.CollectionWriteRepository
import net.kirkanos.mtgportal.core.data.ConfigRepository
import net.kirkanos.mtgportal.core.data.SecretStore
import net.kirkanos.mtgportal.core.data.SettingsRepository
import net.kirkanos.mtgportal.core.data.UpdateRepository
import net.kirkanos.mtgportal.core.data.WishlistRepository
import net.kirkanos.mtgportal.core.debug.DebugQueue
import net.kirkanos.mtgportal.core.debug.DebugReporter
import net.kirkanos.mtgportal.core.debug.DebugUploader
import net.kirkanos.mtgportal.core.network.HttpClients
import net.kirkanos.mtgportal.core.network.ApiResult
import net.kirkanos.mtgportal.core.network.PLACEHOLDER_BASE
import net.kirkanos.mtgportal.core.network.dto.SetDto
import net.kirkanos.mtgportal.core.network.safeCall
import net.kirkanos.mtgportal.core.model.ImageUrls
import net.kirkanos.mtgportal.core.ui.components.CardImage
import net.kirkanos.mtgportal.core.ui.components.HelpButton
import net.kirkanos.mtgportal.core.ui.components.SetSymbol
import net.kirkanos.mtgportal.scanner.CameraScanner
import net.kirkanos.mtgportal.scanner.CardPrice
import net.kirkanos.mtgportal.scanner.ScanSessionResult
import net.kirkanos.mtgportal.scanner.ScannerEntry
import net.kirkanos.mtgportal.scanner.catalog.CatalogStore
import java.io.File

/**
 * Manual dependency injection: everything the app needs, built once.
 * Small enough that a framework would cost more than it saves.
 */
class AppContainer(context: Context, debugQueue: DebugQueue = DebugQueue(File(context.noBackupFilesDir, "debug-events"))) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settings = SettingsRepository(context, BuildConfig.DEFAULT_BASE_URL, SecretStore())

    val http = HttpClients(
        cacheDir = context.cacheDir,
        baseUrl = { settings.baseUrl.value },
        secret = { settings.secret.value },
        debug = BuildConfig.DEBUG,
        userAgent = "MagicPortal-Android/${BuildConfig.VERSION_NAME} (+https://github.com/kirkanos/MagicPortal)",
    )

    val api = http.portalApi
    val auth = AuthRepository(api, settings)
    val config = ConfigRepository(api, settings, appScope)
    val wishlist = WishlistRepository(api, auth)
    val collectionWrite = CollectionWriteRepository(api)

    /** Newer APK on the portal? Plain client: the password stays out of it. */
    val updates = UpdateRepository(http.images, http.json, { settings.baseUrl.value }, BuildConfig.VERSION_CODE)

    /**
     * Debug mode and crash reports: queued on the phone, sent through the
     * API client (it carries the password) to /api/debug/events.
     */
    val debug = DebugReporter(
        queue = debugQueue,
        uploader = DebugUploader(debugQueue, http.api, PLACEHOLDER_BASE + "debug/events"),
        mode = settings.debugMode,
        canSend = { settings.hasServer },
        app = APP_VERSION,
        scope = appScope,
    )

    /** The camera scanner; its catalog comes through the API client like everything else. */
    val scanner: ScannerEntry = CameraScanner(
        CatalogStore(
            File(context.noBackupFilesDir, "catalog"),
            http.api,
            PLACEHOLDER_BASE + "catalog/index",
            PLACEHOLDER_BASE + "catalog/hashes",
        ),
        dumpDir = if (BuildConfig.DEBUG) context.getExternalFilesDir("scans") else null,
        isWanted = { wishlist.contains(it) },
        setSymbol = { code ->
            LaunchedEffect(Unit) { loadScannerSets() }
            val sets by scannerSets.collectAsState()
            val images by config.imageUrls.collectAsState()
            val url = images.setIcon(sets[code]?.iconSvgUri)
            SetSymbol(url, null, 22.dp)
            url != null
        },
        cardImage = { id, large, modifier ->
            val images by config.imageUrls.collectAsState()
            CardImage(images.card(id, if (large) ImageUrls.Size.NORMAL else ImageUrls.Size.SMALL), "", modifier)
        },
        help = { HelpButton(it) },
        price = { set, number ->
            (safeCall { api.catalogCard(set, number) } as? ApiResult.Success)?.data?.let { CardPrice(it.priceEur, it.priceEurFoil) }
        },
        debug = debug,
    )

    /** /api/sets for the symbols in the scanner's set picker, loaded on first use. */
    private val scannerSets = MutableStateFlow<Map<String, SetDto>>(emptyMap())

    private fun loadScannerSets() {
        if (scannerSets.value.isNotEmpty()) return
        appScope.launch { (safeCall { api.sets() } as? ApiResult.Success)?.let { scannerSets.value = it.data } }
    }

    /** The last finished scan session, until it is taken into the collection. */
    var lastScan: ScanSessionResult? = null

    /** Set by a deck before it opens the scanner: the scanned cards go there. */
    var scanTarget: BinderTarget? = null

    /** Coil with SVG support (set and mana symbols) on the image-only client. */
    val imageLoader: ImageLoader = ImageLoader.Builder(context)
        .components {
            add(OkHttpNetworkFetcherFactory(callFactory = { http.images }))
            add(SvgDecoder.Factory())
        }
        // Why an image stays empty is otherwise invisible.
        .apply { if (BuildConfig.DEBUG) logger(coil3.util.DebugLogger()) }
        .build()

    init {
        appScope.launch { refreshServerState() }
        // Crash reports of the last run, and whatever else is still waiting.
        debug.send(force = true)
        // A different server is a different world: probe and reload config.
        appScope.launch { settings.baseUrl.drop(1).collect { refreshServerState() } }
        // Unlocked now: events held back for lack of write access can go.
        appScope.launch { settings.secret.drop(1).collect { debug.send(force = true) } }
    }

    suspend fun refreshServerState() {
        // Before the first-run setup there is nobody to ask.
        if (!settings.hasServer) return
        auth.probe()
        config.refresh()
        wishlist.load()
        // Local debug builds are version 1 - every release would look newer.
        if (!BuildConfig.DEBUG) updates.check()
    }

    companion object {
        /** "0.1.229 (229)": what the debug events say about the app. */
        val APP_VERSION = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
    }
}
