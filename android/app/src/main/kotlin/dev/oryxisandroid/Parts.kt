package dev.oryxisandroid

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// What the screens are built from.

/** One of the app's own icons. */
@Composable
fun Glyph(
    @DrawableRes icon: Int,
    description: String? = null,
    size: Dp = 24.dp,
    tint: Color = LocalContentColor.current,
) = Icon(painterResource(icon), description, Modifier.size(size), tint)

/** An icon on a tile, before the name of a thing. */
@Composable
fun IconTile(
    @DrawableRes icon: Int,
    container: Color = MaterialTheme.colorScheme.secondaryContainer,
    content: Color = MaterialTheme.colorScheme.onSecondaryContainer,
) = Box(Modifier.size(40.dp).background(container, RoundedCornerShape(12.dp)), Alignment.Center) {
    Glyph(icon, size = 22.dp, tint = content)
}

/** The app's mark. */
@Composable
fun Mark(size: Dp) = Box(
    Modifier
        .size(size)
        .background(MaterialTheme.colorScheme.primaryContainer, CircleShape)
        .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f), CircleShape),
    Alignment.Center,
) { Glyph(R.drawable.ic_terminal, size = size * 0.62f, tint = MaterialTheme.colorScheme.onPrimaryContainer) }

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) = Text(
    text,
    modifier.padding(start = 4.dp, top = Space.small, bottom = 4.dp).semantics { heading() },
    color = MaterialTheme.colorScheme.primary,
    style = MaterialTheme.typography.titleSmall,
)

private val inner = RoundedCornerShape(5.dp)

/** Rows that belong together: large corners around them, small ones between. */
@Composable
fun RowGroup(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large),
    Arrangement.spacedBy(2.dp),
    content = content,
)

/** The same as [RowGroup], for a list that is only drawn where it shows.
 *  A server that names one thing twice gets one row: a second one with the
 *  same [key] would end the app. */
fun <T> LazyListScope.rows(
    all: List<T>,
    key: ((T) -> Any)? = null,
    row: @Composable (item: T, shape: Shape) -> Unit,
) {
    val each = if (key == null) all else all.distinctBy(key)
    itemsIndexed(each, key?.let { { _, item -> it(item) } }) { at, item ->
        val top = if (at == 0) 20.dp else 5.dp
        val bottom = if (at == each.lastIndex) 20.dp else 5.dp
        Box(Modifier.animateItem().padding(horizontal = Space.page, vertical = 1.dp)) {
            row(item, RoundedCornerShape(top, top, bottom, bottom))
        }
    }
}

fun LazyListScope.label(text: @Composable () -> String) =
    item { SectionLabel(text(), Modifier.padding(horizontal = Space.page).padding(top = Space.small)) }

/** One row of a group: what it is, what more there is to say, what to do. */
@Composable
fun ItemRow(
    title: String,
    shape: Shape = inner,
    icon: @Composable (() -> Unit)? = null,
    selected: Boolean = false,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null,
    detail: @Composable (ColumnScope.() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        Modifier.fillMaxWidth(), shape, if (selected) colors.secondaryContainer else colors.surfaceContainerLow,
        if (selected) colors.onSecondaryContainer else colors.onSurface,
    ) {
        Row(
            Modifier
                .then(
                    if (onClick == null) Modifier
                    else Modifier.combinedClickable(enabled, onLongClick = onLongClick, onClick = onClick),
                )
                .heightIn(min = 68.dp)
                .padding(start = Space.page, end = if (trailing == null) Space.page else 6.dp)
                .padding(vertical = 10.dp),
            Arrangement.spacedBy(14.dp),
            Alignment.CenterVertically,
        ) {
            icon?.invoke()
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (detail != null) Quiet { detail() }
            }
            trailing?.invoke()
        }
    }
}

/** Text of less weight than what it explains. */
@Composable
fun Quiet(content: @Composable () -> Unit) = CompositionLocalProvider(
    LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant,
    LocalTextStyle provides MaterialTheme.typography.bodyMedium,
    content = content,
)

/** One thing to choose from a menu. */
class MenuEntry(
    @StringRes val name: Int,
    @DrawableRes val icon: Int,
    /** Cannot be undone. */
    val isDanger: Boolean = false,
    val act: () -> Unit,
)

/** Three dots, and what is behind them. */
@Composable
fun MoreMenu(entries: List<MenuEntry>, description: String = stringResource(R.string.more)) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(Icons.Filled.MoreVert, description) }
        EntryMenu(entries, open) { open = false }
    }
}

@Composable
fun EntryMenu(entries: List<MenuEntry>, open: Boolean, onClose: () -> Unit) =
    DropdownMenu(open, onClose, shape = MaterialTheme.shapes.medium) {
        entries.forEach { entry ->
            val color = MaterialTheme.colorScheme.run { if (entry.isDanger) error else onSurface }
            DropdownMenuItem(
                { Text(stringResource(entry.name), Modifier.padding(end = Space.gap)) },
                {
                    onClose()
                    entry.act()
                },
                leadingIcon = { Glyph(entry.icon, size = 22.dp) },
                colors = MenuDefaults.itemColors(color, color.copy(alpha = if (entry.isDanger) 1f else 0.75f)),
            )
        }
    }

/** What a list shows before there is anything in it. */
@Composable
fun EmptyState(
    @StringRes title: Int,
    @StringRes text: Int,
    action: String? = null,
    onAction: () -> Unit = {},
    picture: @Composable () -> Unit,
) = Column(
    Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 40.dp),
    Arrangement.spacedBy(Space.small),
    Alignment.CenterHorizontally,
) {
    picture()
    Text(
        stringResource(title), Modifier.padding(top = Space.page).semantics { heading() },
        style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center,
    )
    Text(
        stringResource(text), Modifier.widthIn(max = 360.dp), MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
    )
    if (action != null) Button(onAction, Modifier.padding(top = Space.gap)) { Text(action) }
}

/** The picture of an empty list: its icon, on a card in front of another. */
@Composable
fun Picture(@DrawableRes icon: Int) = Box(Modifier.size(132.dp), Alignment.Center) {
    val colors = MaterialTheme.colorScheme
    val card = RoundedCornerShape(22.dp)
    Box(Modifier.size(128.dp).background(colors.primaryContainer.copy(alpha = 0.35f), CircleShape))
    Box(
        Modifier.offset(x = 12.dp, y = (-6).dp).rotate(12f).size(72.dp)
            .background(colors.surfaceContainerHighest, card),
    )
    Box(
        Modifier.rotate(-5f).size(76.dp).background(colors.surfaceContainerLow, card)
            .border(1.5.dp, colors.primary.copy(alpha = 0.5f), card),
        Alignment.Center,
    ) { Glyph(icon, size = 36.dp, tint = colors.primary) }
    Box(Modifier.align(Alignment.TopStart).offset(14.dp, 22.dp).size(8.dp).background(colors.tertiary, CircleShape))
    Box(Modifier.align(Alignment.BottomEnd).offset((-16).dp, (-18).dp).size(6.dp).background(colors.primary, CircleShape))
}

/** Something to know before going on, or what went wrong. */
@Composable
fun Note(text: String, isError: Boolean = false, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .background(if (isError) colors.errorContainer else colors.tertiaryContainer, MaterialTheme.shapes.medium)
            .padding(horizontal = 14.dp, vertical = Space.gap),
        Arrangement.spacedBy(Space.gap),
    ) {
        val color = if (isError) colors.onErrorContainer else colors.onTertiaryContainer
        Glyph(R.drawable.ic_warning, size = 20.dp, tint = color)
        Text(text, Modifier.weight(1f), color, style = MaterialTheme.typography.bodyMedium)
    }
}
