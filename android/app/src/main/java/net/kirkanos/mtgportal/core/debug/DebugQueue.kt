package net.kirkanos.mtgportal.core.debug

import org.json.JSONObject
import java.io.File

/**
 * Debug events waiting for the server, as files: an event survives a crash,
 * a closed app and a phone without network. Each event is `<name>.json`
 * (the envelope the backend takes) plus an optional `<name>.jpg`. The JSON is
 * written last, by rename, so a JSON file always means a complete event.
 *
 * Bounded: past [maxEvents] or [maxBytes] the oldest events go - crash
 * reports only when nothing else is left to drop.
 */
class DebugQueue(
    private val dir: File,
    private val maxEvents: Int = 200,
    private val maxBytes: Long = 50L * 1024 * 1024,
) {
    data class Entry(val name: String, val kind: String, val json: File, val jpeg: File?) {
        val bytes: Long get() = json.length() + (jpeg?.length() ?: 0)
    }

    /**
     * Stores one event. Synchronous and plain file IO only: the crash
     * handler calls it while the app is going down.
     */
    @Synchronized
    fun add(envelope: JSONObject, jpeg: ByteArray?) {
        dir.mkdirs()
        val at = envelope.optLong("at", System.currentTimeMillis())
        val kind = envelope.optString("kind", "scan")
        // Sorts by time; the uid keeps two events of one millisecond apart.
        val name = "%013d-%s-%s".format(at, kind, envelope.optString("uid").ifEmpty { "x" })
        if (jpeg != null) File(dir, "$name.jpg").writeBytes(jpeg)
        val tmp = File(dir, "$name.json.tmp")
        tmp.writeText(envelope.toString())
        tmp.renameTo(File(dir, "$name.json"))
        trim()
    }

    /** All complete events, oldest first. */
    @Synchronized
    fun pending(): List<Entry> {
        val files = dir.listFiles() ?: return emptyList()
        return files.filter { it.name.endsWith(".json") }.sortedBy { it.name }.map { json ->
            val name = json.name.removeSuffix(".json")
            Entry(name, name.split('-').getOrElse(1) { "scan" }, json, File(dir, "$name.jpg").takeIf { it.exists() })
        }
    }

    @Synchronized
    fun remove(entry: Entry) {
        entry.jpeg?.delete()
        entry.json.delete()
    }

    /** Drops every event of these kinds (debug mode switched off: scans and corrections). */
    @Synchronized
    fun drop(kinds: Set<String>) {
        pending().filter { it.kind in kinds }.forEach(::remove)
        // A picture without its event (crash between the two writes).
        dir.listFiles()?.filter { it.name.endsWith(".jpg") && !File(dir, it.name.removeSuffix(".jpg") + ".json").exists() }?.forEach { it.delete() }
    }

    private fun trim() {
        val all = pending().toMutableList()
        var bytes = all.sumOf { it.bytes }
        while (all.size > maxEvents || bytes > maxBytes) {
            val victim = all.firstOrNull { it.kind != CRASH } ?: all.first()
            bytes -= victim.bytes
            remove(victim)
            all.remove(victim)
        }
    }

    companion object {
        const val CRASH = "crash"
    }
}
