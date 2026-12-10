package net.kirkanos.mtgportal.core.debug

import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import net.kirkanos.mtgportal.scanner.ScanDebugSink
import org.json.JSONObject
import java.util.UUID

/** The event envelope the backend takes (POST /api/debug/events, part "event"). */
object DebugEvents {
    val device: String get() = "${Build.MODEL} · Android ${Build.VERSION.RELEASE}"

    fun envelope(kind: String, session: String, data: JSONObject, app: String, device: String, at: Long = System.currentTimeMillis()): JSONObject =
        JSONObject()
            .put("uid", UUID.randomUUID().toString())
            .put("kind", kind)
            .put("at", at)
            .put("device", device)
            .put("app", app)
            .put("session", session)
            .put("data", data)
}

/**
 * Debug mode, the app's half: takes the scanner's events while the mode is
 * on, queues them and sends them in the background. Crash reports (queued by
 * [CrashHandler]) go out whatever the mode.
 *
 * Sending runs in one loop at a time: right away, then every
 * [RETRY_MS] while events are left. Without write access it pauses for
 * [AUTH_PAUSE_MS] instead of asking again for each event.
 */
class DebugReporter(
    private val queue: DebugQueue,
    private val uploader: DebugUploader,
    private val mode: StateFlow<Boolean>,
    private val canSend: () -> Boolean,
    private val app: String,
    private val scope: CoroutineScope,
    private val device: String = DebugEvents.device,
    private val now: () -> Long = System::currentTimeMillis,
) : ScanDebugSink {
    override val enabled: Boolean get() = mode.value

    private var loop: Job? = null
    @Volatile private var pausedUntil = 0L

    override fun event(kind: String, session: String, data: JSONObject, jpeg: ByteArray?) {
        if (!enabled) return
        val envelope = DebugEvents.envelope(kind, session, data, app, device, now())
        scope.launch(Dispatchers.IO) {
            queue.add(envelope, jpeg)
            send()
        }
    }

    override fun flush() = send(force = true)

    /** Debug mode switched off: scans and corrections not sent yet are dropped, crashes stay. */
    fun disabled() {
        scope.launch(Dispatchers.IO) { queue.drop(setOf("scan", "correction")) }
    }

    /** Starts sending if anything is waiting. [force] ignores a pause after an auth error. */
    @Synchronized
    fun send(force: Boolean = false) {
        if (loop?.isActive == true) return
        if (!force && now() < pausedUntil) return
        loop = scope.launch(Dispatchers.IO) {
            while (canSend() && queue.pending().isNotEmpty()) {
                when (uploader.uploadAll()) {
                    DebugUploader.Outcome.DONE -> break
                    DebugUploader.Outcome.AUTH -> {
                        pausedUntil = now() + AUTH_PAUSE_MS
                        break
                    }
                    DebugUploader.Outcome.RETRY -> delay(RETRY_MS)
                }
            }
        }
    }

    companion object {
        const val RETRY_MS = 30_000L
        const val AUTH_PAUSE_MS = 5 * 60_000L
    }
}
