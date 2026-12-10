package net.kirkanos.mtgportal.core.debug

import org.json.JSONObject

/**
 * Writes every crash into the [DebugQueue] before the app goes down, then
 * hands over to the handler that was there (the system's "app has stopped").
 * The report goes out with the next start - whether or not debug mode is on:
 * a crash is always worth knowing, and it carries no camera pictures.
 */
object CrashHandler {
    fun install(queue: DebugQueue, app: String, device: String = DebugEvents.device) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // Never let the report hide the crash itself.
            runCatching { queue.add(DebugEvents.envelope(DebugQueue.CRASH, "", report(thread, error), app, device), null) }
            previous?.uncaughtException(thread, error)
        }
    }

    fun report(thread: Thread, error: Throwable): JSONObject = JSONObject()
        .put("thread", thread.name)
        .put("exception", error.javaClass.name)
        .put("message", error.message ?: JSONObject.NULL)
        .put("stack", error.stackTraceToString().take(64 * 1024))
}
