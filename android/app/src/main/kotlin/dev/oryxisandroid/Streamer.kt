package dev.oryxisandroid

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow

/**
 * Streamer mode: covers the addresses of servers wherever text is shown, for
 * a screen that others watch. Every covered character stays one character, so
 * what is around it keeps its place.
 *
 * [names]: addresses that do not look like one, which are those of the hosts.
 */
class Streamer(names: Collection<String>) {
    private val known = names.map { it.trim() }.filter { it.length > 3 && !it.equals("localhost", true) }
        // The longest first: one may be a part of another.
        .distinct().sortedByDescending { it.length }.takeIf { it.isNotEmpty() }
        ?.joinToString("|", """(?<![\w-])(?:""", """)(?![\w-])""") { Regex.escape(it) }
        ?.toRegex(RegexOption.IGNORE_CASE)

    fun hide(text: String): String {
        if (text.length < 4) return text
        val hidden = CharArray(text.length) { text[it] }
        var any = false
        fun cover(range: IntRange) {
            any = true
            for (at in range) hidden[at] = COVER
        }
        known?.findAll(text)?.forEach { cover(it.range) }
        four.findAll(text).forEach { if (!isEverywhere(it.value)) cover(it.range) }
        tailnet.findAll(text).forEach { cover(it.range) }
        dashed.findAll(text).forEach { cover(it.range) }
        six.findAll(text).forEach { if (isSix(it.value)) cover(it.range) }
        return if (any) String(hidden) else text
    }

    /** Covers them on a shell's screen, also where a line goes on in the next. */
    fun hide(cells: IntArray, cols: Int) {
        val text = StringBuilder()
        val place = ArrayList<Int>()
        for (cell in 0 until cells.size / 3) {
            val code = cells[cell * 3] and CHARACTER
            text.append(if (code in 1..0xffff) code.toChar() else ' ')
            place += cell
            if (cell % cols == cols - 1 && code <= ' '.code) {
                text.append('\n')
                place += -1
            }
        }
        val shown = text.toString()
        val hidden = hide(shown)
        if (hidden === shown) return
        for (at in hidden.indices) {
            val cell = place[at]
            if (cell >= 0 && hidden[at] == COVER) cells[cell * 3] = cells[cell * 3] and CHARACTER.inv() or COVER.code
        }
    }

    private companion object {
        const val COVER = '•'

        /** The bits of a cell that hold its character. */
        const val CHARACTER = 0x1fffff

        const val PART = """(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)"""

        /** Also while the last part is still to come. */
        val four = Regex("""(?<![\d.])(?:$PART\.){3}(?:$PART(?!\d))?(?!\.?\d)""")

        /** As the names of rented servers have them: `ip-203-0-113-7`. */
        val dashed = Regex("""(?<!\d)(?<!\d-)(?:$PART-){3}$PART(?!-?\d)""")

        /** The names of the devices of a tailnet. */
        val tailnet = Regex("""(?<![\w-])(?:[\w-]+\.)+ts\.net(?![\w-])""", RegexOption.IGNORE_CASE)
        val six = Regex("""(?<![\w:.])[0-9a-fA-F:]{3,}(?!\w)""")

        /** The same on every machine, and useful to see. */
        fun isEverywhere(address: String) =
            address.startsWith("127.") || address.startsWith("255.") || address.startsWith("0.0.0.0")

        /** Not a time or a network card's number, nor `::1`. */
        fun isSix(text: String): Boolean {
            val parts = text.trimEnd(':').split(':')
            if (text == "::1" || parts.count { it.isNotEmpty() } == 0 || parts.any { it.length > 4 }) return false
            return "::" in text || parts.size == 8
        }
    }
}

/** `null` while streamer mode is off. */
val LocalStreamer = compositionLocalOf<Streamer?> { null }

/** All text of the app goes through here, so that no screen can forget. */
@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontFamily: FontFamily? = null,
    fontWeight: FontWeight? = null,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    overflow: TextOverflow = TextOverflow.Clip,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    style: TextStyle = androidx.compose.material3.LocalTextStyle.current,
) {
    val streamer = LocalStreamer.current
    val shown = if (streamer == null) text else remember(streamer, text) { streamer.hide(text) }
    androidx.compose.material3.Text(
        shown, modifier, color, fontFamily = fontFamily, fontWeight = fontWeight, textDecoration = textDecoration,
        textAlign = textAlign, overflow = overflow, maxLines = maxLines, minLines = minLines, style = style,
    )
}

/** The same length covered, so the colours stay on what they are of. */
@Composable
fun Text(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    softWrap: Boolean = true,
    style: TextStyle = androidx.compose.material3.LocalTextStyle.current,
) {
    val streamer = LocalStreamer.current
    val shown = if (streamer == null) text else remember(streamer, text) {
        AnnotatedString(streamer.hide(text.text), text.spanStyles, text.paragraphStyles)
    }
    androidx.compose.material3.Text(shown, modifier, color, softWrap = softWrap, style = style)
}

/** In the menus too, because it is needed all of a sudden. */
@Composable
fun streamerEntry(model: AppModel) = (LocalStreamer.current != null).let { on ->
    MenuEntry(if (on) R.string.streamer_end else R.string.streamer_start, R.drawable.ic_eye) { model.settings.setStreamer(!on) }
}

/** What a field shows of what is typed; [isAddress]: all of it is one. */
@Composable
fun covered(isAddress: Boolean): VisualTransformation {
    val streamer = LocalStreamer.current ?: return VisualTransformation.None
    return remember(streamer, isAddress) {
        if (isAddress) PasswordVisualTransformation()
        else VisualTransformation { TransformedText(AnnotatedString(streamer.hide(it.text)), OffsetMapping.Identity) }
    }
}
