package dev.oryxisandroid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.util.LruCache
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.PathParser
import androidx.core.graphics.createBitmap
import uniffi.oryxis_mobile.HostBrand

/** What a thing around the camera is about, told by its colour. All are dark
 *  enough for the white signs on them. */
enum class LiveColor(val argb: Int) {
    Calm(0xFF12966A.toInt()),
    Done(0xFF1E9E3E.toInt()),
    Busy(0xFF2F6FED.toInt()),
    Upload(0xFF8B4DF0.toInt()),
    Download(0xFF0A86B0.toInt()),
    Ask(0xFFD97706.toInt()),
    Files(0xFFB4690E.toInt()),
    Trouble(0xFFDC3545.toInt());

    companion object {
        /** Of a part of a whole that is in use, in percent. */
        fun ofLoad(percent: Int) = if (percent >= 90) Trouble else if (percent >= 70) Ask else Calm
    }
}

/** The pictures of the notification. The small icon beside the camera is
 *  Android's to colour; these keep their own. */
class LiveIcons(private val context: Context) {
    private val drawn = LruCache<List<Any?>, Bitmap>(24)

    /** The server's own logo with the sign on its corner, or the sign alone
     *  for a server that is not known or not to be told. */
    fun picture(@DrawableRes sign: Int, color: LiveColor, brand: HostBrand?): Bitmap =
        draw(listOf(sign, color, brand?.icon, brand?.color)) {
            val logo = brand?.let { brandShape(context, it.icon) }
            if (logo == null) {
                ground(color.argb, 0f, SIZE)
                sign(sign, SIZE * 0.22f, SIZE * 0.56f)
            } else {
                val base = Color.BLACK or brand.color.toInt()
                ground(base, 0f, SIZE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                // As everywhere in the app: white until it would be hard to see.
                paint.color = if (ColorUtils.calculateLuminance(base) > 0.3) Color.BLACK else Color.WHITE
                val scale = SIZE * 0.56f / maxOf(logo.width, logo.height)
                val place = Matrix().apply {
                    setScale(scale, scale)
                    postTranslate(SIZE * 0.44f - logo.width * scale / 2, SIZE * 0.44f - logo.height * scale / 2)
                }
                for (path in logo.paths) {
                    val outline = PathParser.createPathFromPathData(path) ?: continue
                    outline.transform(place)
                    drawPath(outline, paint)
                }
                corner(sign, color)
            }
        }

    /** What moves along a progress bar. */
    fun tracker(@DrawableRes sign: Int, color: LiveColor): Bitmap = draw(listOf(sign, color)) {
        circle(SIZE / 2, SIZE / 2, SIZE / 2, color.argb)
        sign(sign, SIZE * 0.2f, SIZE * 0.6f)
    }

    private fun draw(key: List<Any?>, how: Canvas.() -> Unit): Bitmap =
        drawn[key] ?: createBitmap(SIZE.toInt(), SIZE.toInt()).also {
            Canvas(it).how()
            drawn.put(key, it)
        }

    private fun Canvas.ground(color: Int, from: Float, size: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val light = ColorUtils.blendARGB(color, Color.WHITE, 0.16f)
        paint.shader = LinearGradient(from, from, from + size, from + size, light, color, Shader.TileMode.CLAMP)
        drawRoundRect(from, from, from + size, from + size, size * 0.28f, size * 0.28f, paint)
    }

    private fun Canvas.corner(@DrawableRes sign: Int, color: LiveColor) {
        val at = SIZE * 0.77f
        circle(at, at, SIZE * 0.23f, Color.WHITE)
        circle(at, at, SIZE * 0.2f, color.argb)
        sign(sign, at - SIZE * 0.14f, SIZE * 0.28f)
    }

    private fun Canvas.circle(x: Float, y: Float, radius: Float, color: Int) =
        drawCircle(x, y, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color })

    private fun Canvas.sign(@DrawableRes sign: Int, from: Float, size: Float) {
        val drawable = ContextCompat.getDrawable(context, sign)?.mutate() ?: return
        drawable.setTint(Color.WHITE)
        drawable.setBounds(from.toInt(), from.toInt(), (from + size).toInt(), (from + size).toInt())
        drawable.draw(this)
    }

    private companion object {
        /** Pixels: enough for the largest place it is shown in. */
        const val SIZE = 192f
    }
}
