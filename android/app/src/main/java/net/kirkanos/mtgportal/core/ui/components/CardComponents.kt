package net.kirkanos.mtgportal.core.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import net.kirkanos.mtgportal.R
import net.kirkanos.mtgportal.core.model.Grading
import net.kirkanos.mtgportal.core.model.Language
import net.kirkanos.mtgportal.core.network.dto.VariantDto
import net.kirkanos.mtgportal.core.ui.theme.PortalColors
import net.kirkanos.mtgportal.core.ui.theme.PortalFonts

/** Rarity colours of the web UI (.rarity-* in style.css), as on a real card's set symbol. */
fun rarityColor(rarity: String?): Color = when (rarity?.lowercase()) {
    "common" -> Color(0xFF9A9CAE)
    "uncommon" -> Color(0xFFC9C9D4)
    "rare" -> Color(0xFFC9A24D)
    "mythic" -> Color(0xFFE0743D)
    "special" -> Color(0xFF7B5CFF)
    else -> PortalColors.TextDim
}

/** RARITY_LABEL in grid.js. */
fun rarityLabel(rarity: String?): String = when (rarity?.lowercase()) {
    "common" -> "Common"
    "uncommon" -> "Uncommon"
    "rare" -> "Rare"
    "mythic" -> "Mythic"
    "special" -> "Special"
    "bonus" -> "Bonus"
    else -> rarity.orEmpty()
}

/**
 * A card image with the 63:88 shape of a real card, or the "Kein Bild"
 * placeholder when no image exists.
 */
@Composable
fun CardImage(url: String?, contentDescription: String, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(6.dp)
    Box(modifier.aspectRatio(63f / 88f).clip(shape).background(PortalColors.BgCard)) {
        if (url != null) {
            AsyncImage(
                model = url,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                stringResource(R.string.cards_no_image),
                color = PortalColors.TextDim,
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

/**
 * The set symbol tinted in the rarity colour - the CSS mask trick of the web
 * UI. Scryfall's set SVGs are monochrome, so SrcIn paints them in one colour.
 */
@Composable
fun SetSymbol(url: String?, rarity: String?, size: Dp = 14.dp) {
    if (url == null) return
    AsyncImage(
        model = url,
        contentDescription = null,
        colorFilter = ColorFilter.tint(rarityColor(rarity), BlendMode.SrcIn),
        modifier = Modifier.size(size),
    )
}

@Composable
fun Badge(text: String, background: Color, modifier: Modifier = Modifier, foreground: Color = PortalColors.Bg) {
    Text(
        text,
        color = foreground,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        modifier = modifier.clip(RoundedCornerShape(4.dp)).background(background).padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

/** The stat tiles above several pages of the web UI. */
@Composable
fun StatTile(value: String, label: String, modifier: Modifier = Modifier) {
    Column(
        modifier.clip(RoundedCornerShape(10.dp)).background(PortalColors.BgCard).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(value, style = MaterialTheme.typography.titleMedium, color = PortalColors.Accent, maxLines = 1)
        Text(label, fontSize = 11.sp, color = PortalColors.TextDim, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** Two tiles per row - four in a row are unreadable on a phone. */
@Composable
fun StatGrid(tiles: List<Pair<String, String>>, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        tiles.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { (v, l) -> StatTile(v, l, Modifier.weight(1f)) }
                if (row.size == 1) Box(Modifier.weight(1f))
            }
        }
    }
}

/** Card prices from here on are shown in gold on the tiles (HIGH_PRICE_EUR in shared.js). */
const val HIGH_PRICE_EUR = 50.0

/** The slab label of a tile: the best grade among the copies, and whether one is signed. */
data class TileGrading(val grader: String, val grade: Double, val signed: Boolean) {
    companion object {
        fun of(variants: List<VariantDto>): TileGrading? {
            val best = variants.filter { it.grader.isNotEmpty() }.maxByOrNull { it.grade }
            val signed = variants.any { it.signed }
            if (best == null && !signed) return null
            return TileGrading(best?.grader.orEmpty(), best?.grade ?: 0.0, signed)
        }
    }
}

/**
 * The picture of a card tile, as on the web: languages and count in one label
 * bottom left, "Foil" bottom right plus a sheen that follows the tilt of the
 * phone, and graded copies built like a slab - the label on top, the card a
 * little smaller beneath it, so nothing of the card is covered. The size stays
 * the same either way, rows stay aligned.
 */
@Composable
fun CardThumb(
    url: String?,
    name: String,
    modifier: Modifier = Modifier,
    langs: List<String> = emptyList(),
    quantity: Int = 1,
    foil: Boolean = false,
    grading: TileGrading? = null,
) {
    val signedLabel = stringResource(R.string.tile_signed)
    Box(modifier.fillMaxWidth().aspectRatio(63f / 88f)) {
        if (grading != null) {
            Box(
                Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFF3A3D4C), Color(0xFF22242F), Color(0xFF2C2F3C)))),
            )
            CardImage(
                url, name,
                Modifier.align(Alignment.BottomCenter).padding(start = 6.dp, end = 6.dp, top = 26.dp, bottom = 6.dp)
                    .fillMaxHeight().foilSheen(foil),
            )
            Row(
                Modifier.align(Alignment.TopCenter).padding(horizontal = 6.dp, vertical = 3.dp).fillMaxWidth()
                    .clip(RoundedCornerShape(3.dp))
                    .background(Brush.verticalGradient(listOf(Color(0xFFF4EFE1), Color(0xFFDCD4BF))))
                    .padding(horizontal = 6.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    grading.grader,
                    color = Color(0xFF1D1A12), fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                )
                if (grading.signed) {
                    Text(
                        (if (grading.grader.isEmpty()) "" else " ") + signedLabel,
                        color = Color(0xFF6B4F12), fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                    )
                }
                Spacer(Modifier.weight(1f))
                if (grading.grader.isNotEmpty()) {
                    Text(
                        Grading.format(grading.grade),
                        color = Color(0xFF1D1A12), fontSize = 15.sp, fontFamily = PortalFonts.Serif, fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.End,
                    )
                }
            }
        } else {
            CardImage(url, name, Modifier.fillMaxSize().foilSheen(foil))
        }
        val flags = langs.joinToString(" ") { Language.flag(it).ifEmpty { it.uppercase() } }
        if (flags.isNotEmpty() || quantity > 1) {
            Text(
                listOf(flags, if (quantity > 1) "×$quantity" else "").filter { it.isNotEmpty() }.joinToString(" "),
                color = PortalColors.Text, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.BottomStart).padding(5.dp)
                    .clip(RoundedCornerShape(4.dp)).background(Color(0xD10A0A0E)).padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
        if (foil) {
            Text(
                "Foil",
                color = Color(0xFF1B1400), fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFFFFD76A), Color(0xFFB57BFF))))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
    }
}

