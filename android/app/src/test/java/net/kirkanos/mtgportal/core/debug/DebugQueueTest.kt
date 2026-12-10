package net.kirkanos.mtgportal.core.debug

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DebugQueueTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer().apply { start() }

    @After fun stop() = server.close()

    private fun event(kind: String, at: Long) =
        DebugEvents.envelope(kind, "s1", JSONObject().put("n", at), "0.1.1 (1)", "Test · Android 0", at)

    @Test
    fun eventsAreKeptInOrderWithTheirPicture() {
        val q = DebugQueue(tmp.root)
        q.add(event("scan", 2), byteArrayOf(1, 2, 3))
        q.add(event("crash", 1), null)
        val p = q.pending()
        assertEquals(listOf("crash", "scan"), p.map { it.kind })
        assertEquals(3L, p[1].jpeg!!.length())
        assertEquals(2L, JSONObject(p[1].json.readText()).getLong("at"))
    }

    @Test
    fun theOldestGoFirstButCrashesLast() {
        val q = DebugQueue(tmp.root, maxEvents = 3)
        q.add(event("crash", 1), null)
        for (t in 2L..5L) q.add(event("scan", t), null)
        // Four scans and a crash, room for three: the crash and the two newest stay.
        assertEquals(listOf(1L, 4L, 5L), q.pending().map { JSONObject(it.json.readText()).getLong("at") })
    }

    @Test
    fun theByteCapCountsPictures() {
        val q = DebugQueue(tmp.root, maxBytes = 2_500)
        for (t in 1L..3L) q.add(event("scan", t), ByteArray(1_000))
        assertEquals(2, q.pending().size)
    }

    @Test
    fun switchingOffDropsScansNotCrashes() {
        val q = DebugQueue(tmp.root)
        q.add(event("scan", 1), ByteArray(10))
        q.add(event("correction", 2), null)
        q.add(event("crash", 3), null)
        q.drop(setOf("scan", "correction"))
        assertEquals(listOf("crash"), q.pending().map { it.kind })
        // The scan's picture went with it.
        assertEquals(1, tmp.root.list()!!.size)
    }

    @Test
    fun uploadsMultipartAndSortsOutAnswers() {
        val q = DebugQueue(tmp.root)
        q.add(event("scan", 1), byteArrayOf(9, 9))
        q.add(event("scan", 2), null)
        q.add(event("scan", 3), null)
        server.enqueue(MockResponse.Builder().code(201).body("""{"id":1}""").build())
        server.enqueue(MockResponse.Builder().code(413).build())
        server.enqueue(MockResponse.Builder().code(503).build())
        val up = DebugUploader(q, OkHttpClient(), server.url("/api/debug/events").toString())

        assertEquals(DebugUploader.Outcome.RETRY, up.uploadAll())
        val first = server.takeRequest().body!!.utf8()
        assertTrue(first, "name=\"event\"" in first && "name=\"image\"" in first && "\"kind\":\"scan\"" in first)
        // 201 sent, 413 dropped, 503 kept for later.
        assertEquals(listOf(3L), q.pending().map { JSONObject(it.json.readText()).getLong("at") })

        server.enqueue(MockResponse.Builder().code(403).build())
        assertEquals(DebugUploader.Outcome.AUTH, up.uploadAll())
        assertEquals(1, q.pending().size)

        server.enqueue(MockResponse.Builder().code(200).body("""{"id":3,"duplicate":true}""").build())
        assertEquals(DebugUploader.Outcome.DONE, up.uploadAll())
        assertTrue(q.pending().isEmpty())
    }
}
