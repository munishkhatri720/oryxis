package dev.oryxisandroid

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import uniffi.oryxis_mobile.ScreenCursorShape
import uniffi.oryxis_mobile.TerminalColors
import uniffi.oryxis_mobile.standardTerminalColors

/** How every shell looks, but one whose host has colours of its own. */
@Composable
fun TerminalLook(ui: UiState, model: AppModel, onBack: () -> Unit) {
    val settings = model.settings
    val size by settings.textSize.collectAsStateWithLifecycle()
    val cursor by settings.cursor.collectAsStateWithLifecycle()
    val theme by settings.terminalTheme.collectAsStateWithLifecycle()
    val standard = remember { standardTerminalColors() }
    val themes = listOf(standard) + ui.library.themes
    val chosen = themes.find { it.name == theme } ?: standard
    Form(R.string.terminal_look, ui, onBack) {
        Preview(chosen, size, cursor)
        FormSection {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.text_size), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Step("−", stringResource(R.string.smaller), size > Settings.SMALLEST) { settings.setTextSize(size - 1) }
                Text("%.0f".format(size), Modifier.padding(horizontal = Space.gap), style = MaterialTheme.typography.titleMedium)
                Step("+", stringResource(R.string.larger), size < Settings.LARGEST) { settings.setTextSize(size + 1) }
            }
            Hint(stringResource(R.string.pinch))
            Text(stringResource(R.string.cursor), style = MaterialTheme.typography.titleMedium)
            val shapes = ScreenCursorShape.entries
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                shapes.forEachIndexed { at, shape ->
                    SegmentedButton(
                        shape == cursor, { settings.setCursor(shape); model.dress() },
                        SegmentedButtonDefaults.itemShape(at, shapes.size), icon = {},
                    ) {
                        Text(
                            stringResource(
                                when (shape) {
                                    ScreenCursorShape.BLOCK -> R.string.cursor_block
                                    ScreenCursorShape.UNDERLINE -> R.string.cursor_underline
                                    ScreenCursorShape.BAR -> R.string.cursor_bar
                                },
                            ),
                        )
                    }
                }
            }
        }
        SectionLabel(stringResource(R.string.colors))
        Hint(stringResource(R.string.colors_text))
        RowGroup {
            themes.forEach { colors ->
                val isChosen = colors == chosen
                ItemRow(
                    themeName(colors),
                    icon = { Sample(colors) },
                    selected = isChosen,
                    onClick = {
                        settings.setTerminalTheme(colors.name)
                        model.dress()
                    },
                    trailing = if (!isChosen) null else {
                        { Box(Modifier.padding(end = Space.gap)) { Glyph(R.drawable.ic_check, stringResource(R.string.chosen)) } }
                    },
                )
            }
        }
    }
}

@Composable
fun themeName(colors: TerminalColors) = colors.name.ifEmpty { stringResource(R.string.standard_colors) }

@Composable
private fun Step(sign: String, name: String, enabled: Boolean, onClick: () -> Unit) =
    FilledTonalIconButton(onClick, Modifier.size(48.dp).semantics { contentDescription = name }, enabled) {
        Text(sign, style = MaterialTheme.typography.titleLarge)
    }

private fun color(argb: UInt) = Color(argb.toInt())

/** The background, and the six colours that programs use most. */
@Composable
private fun Sample(colors: TerminalColors) = Column(
    Modifier.background(color(colors.background), MaterialTheme.shapes.extraSmall).padding(7.dp),
    Arrangement.spacedBy(4.dp),
) {
    for (row in listOf(1..3, 4..6)) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            row.forEach { Box(Modifier.size(10.dp).background(color(colors.ansi[it]), CircleShape)) }
        }
    }
}

@Composable
private fun Preview(colors: TerminalColors, size: Float, cursor: ScreenCursorShape) {
    val assets = LocalContext.current.assets
    val font = remember { FontFamily(Font("SauceCodeProNerdFont-Regular.ttf", assets)) }
    val text = buildAnnotatedString {
        fun part(at: Int, words: String) = withStyle(SpanStyle(color(colors.ansi[at]))) { append(words) }
        part(10, "me@server")
        append(":")
        part(12, "~")
        append("$ ls\n")
        part(12, "projects  ")
        part(10, "deploy.sh  ")
        part(9, "backup.tgz\n")
        part(11, "warning")
        append(": 2 updates")
    }
    val line = size * 1.3f
    val look = MaterialTheme.typography.bodyMedium.copy(color(colors.foreground), size.sp, lineHeight = line.sp, fontFamily = font)
    Column(Modifier.fillMaxWidth().background(color(colors.background), MaterialTheme.shapes.large).padding(Space.page)) {
        Text(text, style = look)
        Row(verticalAlignment = Alignment.Bottom) {
            Text("$ ", style = look)
            val cell = (size * 0.6f).dp
            Box(
                when (cursor) {
                    ScreenCursorShape.BLOCK -> Modifier.size(cell, line.dp)
                    ScreenCursorShape.UNDERLINE -> Modifier.size(cell, 2.dp)
                    ScreenCursorShape.BAR -> Modifier.size(2.dp, line.dp)
                }.background(color(colors.cursor)),
            )
        }
    }
}
