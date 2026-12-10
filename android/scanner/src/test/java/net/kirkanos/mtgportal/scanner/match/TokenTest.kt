package net.kirkanos.mtgportal.scanner.match

import net.kirkanos.mtgportal.scanner.MatchSource
import net.kirkanos.mtgportal.scanner.catalog.CatalogIndex
import net.kirkanos.mtgportal.scanner.ocr.CardReading
import net.kirkanos.mtgportal.scanner.ocr.NumberCandidate
import org.junit.Assert.assertEquals
import org.junit.Test

/** Tokens print their main set's code; the catalog keeps them in the token set. */
class TokenTest {
    private val index = CatalogIndex.parse(
        """
        {"sets":[["fra","Reality Fracture","2026-10-02",462,"expansion"],["tfra","Reality Fracture Tokens","2026-10-02",18,"token"]],
         "cards":[["fra","5","Enlightened Confidant","id-1",13],["tfra","5","Jace","id-2",13],["tfra","1","Cadet","id-3",13]]}
        """.trimIndent(),
    )

    private fun reading(name: String?, rarity: Char?, number: String = "5") =
        CardReading(name, "fra", "en", listOf(NumberCandidate(number)), rarity, null)

    private fun CardMatcher.found(r: CardReading) = match(r)!!.let { "${it.printing.setCode}/${it.printing.collectorNumber}" to it.source }

    @Test
    fun theRarityTPointsToTheTokenSet() {
        val m = CardMatcher(index)
        // No name read: the T alone says token.
        assertEquals("tfra/5" to MatchSource.OCR_SET_NUMBER, m.found(reading(null, 'T')))
        // Without the T the regular card stays the answer ...
        assertEquals("fra/5" to MatchSource.OCR_SET_NUMBER, m.found(reading(null, null)))
        // ... unless the name says otherwise.
        assertEquals("tfra/5" to MatchSource.OCR_SET_NUMBER, m.found(reading("Jace", null)))
        assertEquals("fra/5" to MatchSource.OCR_SET_NUMBER, m.found(reading("Enlightened Confidant", 'T')))
    }

    @Test
    fun aSetFilterKeepsItsTokens() {
        val m = CardMatcher(index).apply { restrictTo(setOf("FRA")) }
        assertEquals("tfra/1" to MatchSource.OCR_SET_NUMBER, m.found(reading("Cadet", 'T', "1")))
        assertEquals("Jace", m.search("jace").single().first().name)
    }
}
