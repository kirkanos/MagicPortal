package net.kirkanos.mtgportal.scanner

import android.graphics.Bitmap
import net.kirkanos.mtgportal.scanner.catalog.Printing
import net.kirkanos.mtgportal.scanner.match.Match
import net.kirkanos.mtgportal.scanner.ocr.CardReading
import net.kirkanos.mtgportal.scanner.ocr.OcrLine
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Where the scanner reports, in the app's debug mode, what it saw and what
 * the user changed afterwards. The app owns storing and sending; the scanner
 * only describes. A correction next to the scan it corrects shows exactly
 * where recognition goes wrong - the reason this exists.
 */
interface ScanDebugSink {
    /** Read before any work is done: switched off, debugging costs nothing. */
    val enabled: Boolean

    /**
     * One event. [kind] is "scan" or "correction", [session] the scanner
     * session it belongs to, [jpeg] an optional picture of the card. Must
     * return quickly: it is called from the frame pipeline and the UI thread.
     */
    fun event(kind: String, session: String, data: JSONObject, jpeg: ByteArray?)

    /** The scanner was closed: a good moment to send what has piled up. */
    fun flush() {}
}

/**
 * The scanner's side of debug mode: builds the events, throttles the
 * unmatched frames (a card the scanner does not know is seen many times a
 * second) and keeps the last card picture for a card searched by hand.
 */
internal class ScanDebugLog(
    private val sink: ScanDebugSink?,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** One id per scanner screen, so scans and their corrections can be put together. */
    val session: String = UUID.randomUUID().toString()

    val enabled: Boolean get() = sink?.enabled == true

    private var lastUnmatched = Long.MIN_VALUE / 2
    private var unmatched = 0

    /** The last card picture and when it was taken. */
    @Volatile private var lastCrop: Pair<Long, ByteArray>? = null

    /** A camera frame was read; reports it when it added a card or found an unknown one. */
    fun frame(
        lines: List<OcrLine>,
        raw: CardReading,
        fused: CardReading,
        match: Match?,
        outline: Boolean,
        added: SessionItem?,
        sets: Set<String>,
        defaultFoil: String,
        defaultLanguage: String?,
        jpeg: () -> ByteArray?,
    ) {
        if (!enabled) return
        val outcome = when {
            added != null -> "accepted"
            // A card lies there, but nothing came of it: what we want to see.
            outline && match == null && unmatchedAllowed() -> "unmatched"
            else -> null
        }
        // The picture is taken for every card in view: a card searched by
        // hand afterwards is one the camera did not get.
        val picture = if (outline || outcome != null) jpeg() else null
        if (picture != null) lastCrop = now() to picture
        outcome ?: return
        val data = JSONObject()
            .put("outcome", outcome)
            .put("raw", reading(raw))
            .put("fused", reading(fused))
            .put("lines", JSONArray(lines.map { JSONObject().put("text", it.text).put("x", it.x.round()).put("y", it.y.round()).put("h", it.h.round()) }))
            .put("match", match?.let(::match) ?: JSONObject.NULL)
            .put("alternatives", JSONArray(match?.alternatives.orEmpty().take(5).map(::printing)))
            .put("outline", outline)
            .put("sets", JSONArray(sets.sorted()))
            .put("defaults", JSONObject().put("foil", defaultFoil).put("language", defaultLanguage ?: JSONObject.NULL))
        if (added != null) {
            data.put("item", added.id).put("quantity", added.quantity).put("language", added.language).put("foil", added.foil)
        }
        sink?.event("scan", session, data, picture)
    }

    private fun unmatchedAllowed(): Boolean {
        val t = now()
        if (unmatched >= MAX_UNMATCHED || t - lastUnmatched < UNMATCHED_EVERY_MS) return false
        lastUnmatched = t
        unmatched++
        return true
    }

    /** The user took another printing than the scanner. */
    fun printing(item: SessionItem, to: Printing) = correction(
        "printing", item,
        JSONObject().put("from", printing(item.printing)).put("to", printing(to)).put("source", item.source.name).put("confidence", item.confidence.round()),
    )

    fun removed(item: SessionItem) = correction(
        "remove", item,
        JSONObject().put("card", printing(item.printing)).put("source", item.source.name).put("confidence", item.confidence.round()),
    )

    fun language(item: SessionItem, to: String) = correction("language", item, JSONObject().put("from", item.language).put("to", to))

    fun foil(item: SessionItem, to: String) = correction("foil", item, JSONObject().put("from", item.foil).put("to", to))

    /**
     * A card searched by hand: the camera did not get it. [seeing] is what
     * the camera made of the last frame; the picture is the card in view
     * if it was there a moment ago.
     */
    fun manual(item: SessionItem, query: String?, seeing: String?) {
        if (!enabled) return
        val crop = lastCrop?.takeIf { now() - it.first <= CROP_FRESH_MS }?.second
        val data = JSONObject()
            .put("action", "manual")
            .put("item", item.id)
            .put("query", query ?: JSONObject.NULL)
            .put("picked", printing(item.printing))
            .put("seeing", seeing ?: JSONObject.NULL)
        sink?.event("correction", session, data, crop)
    }

    private fun correction(action: String, item: SessionItem, data: JSONObject) {
        if (!enabled) return
        sink?.event("correction", session, data.put("action", action).put("item", item.id), null)
    }

    fun closed() {
        if (enabled) sink?.flush()
    }

    companion object {
        const val UNMATCHED_EVERY_MS = 3_000L
        const val MAX_UNMATCHED = 50
        const val CROP_FRESH_MS = 5_000L

        /** The card, at most 500 px on its long side: enough to read, small to send. */
        fun jpeg(card: Bitmap): ByteArray {
            val long = maxOf(card.width, card.height)
            val scaled = if (long > 500) {
                Bitmap.createScaledBitmap(card, card.width * 500 / long, card.height * 500 / long, true)
            } else {
                card
            }
            return ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                if (scaled !== card) scaled.recycle()
                out.toByteArray()
            }
        }

        fun reading(r: CardReading): JSONObject = JSONObject()
            .put("name", r.name ?: JSONObject.NULL)
            .put("set", r.setCode ?: JSONObject.NULL)
            .put("language", r.language ?: JSONObject.NULL)
            .put("numbers", JSONArray(r.numbers.map { JSONObject().put("number", it.number).put("total", it.total ?: JSONObject.NULL) }))
            .put("rarity", r.rarity?.toString() ?: JSONObject.NULL)
            .put("year", r.year ?: JSONObject.NULL)

        fun printing(p: Printing): JSONObject = JSONObject().put("set", p.setCode).put("number", p.collectorNumber).put("name", p.name)

        fun match(m: Match): JSONObject = printing(m.printing)
            .put("source", m.source.name)
            .put("confidence", m.confidence.round())
            .put("language", m.language ?: JSONObject.NULL)

        private fun Float.round(): Double = Math.round(this * 1000) / 1000.0
    }
}
