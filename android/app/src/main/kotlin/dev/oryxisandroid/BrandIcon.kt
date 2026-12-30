package dev.oryxisandroid

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import uniffi.oryxis_mobile.Host
import uniffi.oryxis_mobile.HostBrand
import java.io.IOException

private val box = Regex("""viewBox="0 0 ([\d.]+) ([\d.]+)"""")
private val outline = Regex("""<path[^>]*?\sd="([^"]+)"""")
private val arcs = Regex("""([aA])([^a-df-zA-DF-Z]*)""")
private val number = Regex("""[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?""")
private val icons = HashMap<String, ImageVector?>()

/** Every arc as a command of its own, its numbers apart. An SVG may leave out
 *  both, down to `0 00-.4`, which Compose reads only for the first of a row. */
fun spellOutArcs(path: String): String = arcs.replace(path) { found ->
    val text = found.groupValues[2]
    var at = 0
    val values = ArrayList<String>()
    while (true) {
        while (at < text.length && (text[at].isWhitespace() || text[at] == ',')) at++
        if (at == text.length) break
        // The fourth and fifth of seven are flags, one digit each.
        val value = if (values.size % 7 in 3..4) text[at].toString() else number.matchAt(text, at)?.value ?: break
        values += value
        at += value.length
    }
    values.chunked(7).joinToString("") { found.groupValues[1] + it.joinToString(" ") + " " }
}

class BrandShape(val width: Float, val height: Float, val paths: List<String>)

/** One of the desktop's icons, `null` when there is none of that name. */
fun brandShape(context: Context, name: String): BrandShape? {
    val svg = try {
        context.assets.open("brand/$name.svg").use { it.readBytes().decodeToString() }
    } catch (_: IOException) {
        return null
    }
    val (width, height) = box.find(svg)?.destructured ?: return null
    return BrandShape(width.toFloat(), height.toFloat(), outline.findAll(svg).map { spellOutArcs(it.groupValues[1]) }.toList())
}

fun brandIcon(context: Context, name: String): ImageVector? = icons.getOrPut(name) {
    val shape = brandShape(context, name) ?: return@getOrPut null
    val (width, height) = shape.width to shape.height
    val scale = 24f / maxOf(width, height)
    ImageVector.Builder(name, (width * scale).dp, (height * scale).dp, width, height)
        .apply {
            for (path in shape.paths) {
                addPath(PathParser().parsePathString(path).toNodes(), fill = SolidColor(Color.White))
            }
        }
        .build()
}

/** The host's system, on its colour; Tux before it is known. */
@Composable
fun HostIcon(host: Host, size: Dp = 44.dp) = BrandTile(host.brand, host.desktop != null, size)

@Composable
fun BrandTile(brand: HostBrand?, isDesktop: Boolean = false, size: Dp = 44.dp) {
    val context = LocalContext.current
    val icon = remember(brand?.icon) { brandIcon(context, brand?.icon ?: "linux") }
    val color = brand?.let { Color(0xFF000000 or it.color.toLong()) } ?: MaterialTheme.colorScheme.secondaryContainer
    Box(Modifier.size(size).background(color, RoundedCornerShape(size * 0.28f)), Alignment.Center) {
        // White until it would be hard to see (a contrast under 3).
        val tint = if (color.luminance() > 0.3f) Color.Black else Color.White
        if (brand == null && isDesktop) {
            Glyph(R.drawable.ic_desktop, size = size * 0.55f, tint = MaterialTheme.colorScheme.onSecondaryContainer)
        } else if (icon != null) {
            Icon(icon, null, Modifier.size(size * 0.58f), tint)
        }
    }
}
