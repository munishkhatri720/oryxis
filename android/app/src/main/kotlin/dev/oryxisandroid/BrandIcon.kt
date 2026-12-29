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
import androidx.compose.ui.unit.dp
import uniffi.oryxis_mobile.Host
import java.io.IOException

private val box = Regex("""viewBox="0 0 ([\d.]+) ([\d.]+)"""")
private val outline = Regex("""<path[^>]*?\sd="([^"]+)"""")
private val icons = HashMap<String, ImageVector?>()

/** One of the desktop's icons: each is a single path. `null` when it is not. */
fun brandIcon(context: Context, name: String): ImageVector? = icons.getOrPut(name) {
    val svg = try {
        context.assets.open("brand/$name.svg").use { it.readBytes().decodeToString() }
    } catch (_: IOException) {
        return@getOrPut null
    }
    val (width, height) = box.find(svg)?.destructured?.let { (w, h) -> w.toFloat() to h.toFloat() } ?: return@getOrPut null
    val path = outline.find(svg)?.groupValues?.get(1) ?: return@getOrPut null
    val scale = 24f / maxOf(width, height)
    ImageVector.Builder(name, (width * scale).dp, (height * scale).dp, width, height)
        .addPath(PathParser().parsePathString(path).toNodes(), fill = SolidColor(Color.White))
        .build()
}

/** The host's system, on its colour; Tux before it is known. */
@Composable
fun HostIcon(host: Host) {
    val context = LocalContext.current
    val brand = host.brand
    val icon = remember(brand?.icon) { brandIcon(context, brand?.icon ?: "linux") }
    val color = brand?.let { Color(0xFF000000 or it.color.toLong()) } ?: MaterialTheme.colorScheme.surfaceVariant
    Box(Modifier.size(40.dp).background(color, RoundedCornerShape(10.dp)), Alignment.Center) {
        val tint = if (color.luminance() > 0.5f) Color.Black else Color.White
        if (icon != null) Icon(icon, null, Modifier.size(24.dp), tint)
    }
}
