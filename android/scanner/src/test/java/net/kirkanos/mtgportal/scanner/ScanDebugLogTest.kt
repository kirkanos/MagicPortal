package net.kirkanos.mtgportal.scanner

import net.kirkanos.mtgportal.scanner.catalog.Printing
import net.kirkanos.mtgportal.scanner.match.Match
import net.kirkanos.mtgportal.scanner.ocr.CardReading
import net.kirkanos.mtgportal.scanner.ocr.NumberCandidate
import net.kirkanos.mtgportal.scanner.ocr.OcrLine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanDebugLogTest {
    private class Sink(override var enabled: Boolean = true) : ScanDebugSink {
        val events = mutableListOf<Triple<String, JSONObject, ByteArray?>>()
        override fun event(kind: String, session: String, data: JSONObject, jpeg: ByteArray?) {
            events += Triple(kind, data, jpeg)
        }
    }

    private var clock = 0L
    private val sink = Sink()
    private val log = ScanDebugLog(sink) { clock }

    private val jace = Printing(1, "tfra", "5", "Jace", "id-1", true)
    private val confidant = Printing(2, "fra", "5", "Enlightened Confidant", "id-2", true)
    private val reading = CardReading(null, "fra", "en", listOf(NumberCandidate("5", null)), 'T', null)
    private val lines = listOf(OcrLine("T 0005", 0.05f, 0.95f, 0.02f))
    private val picture = byteArrayOf(1)

    private fun frame(match: Match?, outline: Boolean = true, added: SessionItem? = null) =
        log.frame(lines, reading, reading, match, outline, added, setOf("fra"), "normal", null) { picture }

    @Test
    fun anAcceptedScanCarriesReadingMatchAndPicture() {
        val m = Match(jace, 0.9f, MatchSource.OCR_SET_NUMBER, listOf(confidant))
        frame(m, added = SessionItem(7, jace, emptyList(), m.source, m.confidence))
        val (kind, data, jpeg) = sink.events.single()
        assertEquals("scan", kind)
        assertEquals("accepted", data.getString("outcome"))
        assertEquals(7, data.getInt("item"))
        assertEquals("T", data.getJSONObject("raw").getString("rarity"))
        assertEquals("5", data.getJSONObject("fused").getJSONArray("numbers").getJSONObject(0).getString("number"))
        assertEquals("tfra", data.getJSONObject("match").getString("set"))
        assertEquals("OCR_SET_NUMBER", data.getJSONObject("match").getString("source"))
        assertEquals("Enlightened Confidant", data.getJSONArray("alternatives").getJSONObject(0).getString("name"))
        assertEquals("T 0005", data.getJSONArray("lines").getJSONObject(0).getString("text"))
        assertTrue(picture === jpeg)
    }

    @Test
    fun unknownCardsAreThrottled() {
        frame(null)
        clock += 1_000
        frame(null)
        // No card under the camera is not worth a report.
        clock += 5_000
        frame(null, outline = false)
        assertEquals(1, sink.events.size)
        frame(null)
        assertEquals(listOf("unmatched", "unmatched"), sink.events.map { it.second.getString("outcome") })
        repeat(100) { clock += 3_000; frame(null) }
        assertEquals(ScanDebugLog.MAX_UNMATCHED, sink.events.size)
    }

    @Test
    fun aManualPickGetsTheRecentPicture() {
        frame(null, outline = true)
        sink.events.clear()
        clock += 2_000
        log.manual(SessionItem(3, jace, emptyList(), MatchSource.MANUAL, 1f), "jace", null)
        val (kind, data, jpeg) = sink.events.single()
        assertEquals("correction" to "manual", kind to data.getString("action"))
        assertEquals("jace", data.getString("query"))
        assertTrue(picture === jpeg)
        // Too long ago: the card in view was another one.
        clock += 10_000
        log.manual(SessionItem(4, jace, emptyList(), MatchSource.MANUAL, 1f), "jace", null)
        assertNull(sink.events.last().third)
    }

    @Test
    fun switchedOffNothingIsBuilt() {
        sink.enabled = false
        var encoded = false
        log.frame(lines, reading, reading, null, true, null, emptySet(), "normal", null) { encoded = true; picture }
        log.removed(SessionItem(1, jace, emptyList(), MatchSource.HASH, 0.5f))
        assertTrue(sink.events.isEmpty())
        assertTrue(!encoded)
    }

    @Test
    fun aPrintingCorrectionNamesBoth() {
        log.printing(SessionItem(5, confidant, emptyList(), MatchSource.OCR_SET_NUMBER, 0.9f), jace)
        val data = sink.events.single().second
        assertEquals("printing", data.getString("action"))
        assertEquals("fra", data.getJSONObject("from").getString("set"))
        assertEquals("tfra", data.getJSONObject("to").getString("set"))
    }
}
