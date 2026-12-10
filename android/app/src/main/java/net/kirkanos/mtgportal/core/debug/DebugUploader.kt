package net.kirkanos.mtgportal.core.debug

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * Sends the queued debug events to POST /api/debug/events, oldest first, one
 * multipart request each ("event" JSON, optional "image" JPEG). The event's
 * uid makes a retry after a lost answer harmless: the server answers 200
 * "duplicate" and the event is done.
 */
class DebugUploader(
    private val queue: DebugQueue,
    private val client: OkHttpClient,
    private val url: String,
) {
    enum class Outcome {
        /** Nothing left. */
        DONE,
        /** Offline, server error or endpoint missing: try again later. */
        RETRY,
        /** No write access: waits until the user unlocks. */
        AUTH,
    }

    /** Blocking; call off the main thread. */
    fun uploadAll(): Outcome {
        for (entry in queue.pending()) {
            val code = try {
                send(entry)
            } catch (e: IOException) {
                return Outcome.RETRY
            }
            when {
                code in 200..299 -> queue.remove(entry)
                code == 401 || code == 403 -> return Outcome.AUTH
                // The server will never take this one: malformed or too big.
                code == 400 || code == 413 || code == 422 -> queue.remove(entry)
                else -> return Outcome.RETRY
            }
        }
        return Outcome.DONE
    }

    private fun send(entry: DebugQueue.Entry): Int {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("event", null, entry.json.readText().toRequestBody(JSON))
            .apply { entry.jpeg?.let { addFormDataPart("image", "${entry.name}.jpg", it.asRequestBody(JPEG)) } }
            .build()
        return client.newCall(Request.Builder().url(url).post(body).build()).execute().use { it.code }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        val JPEG = "image/jpeg".toMediaType()
    }
}
