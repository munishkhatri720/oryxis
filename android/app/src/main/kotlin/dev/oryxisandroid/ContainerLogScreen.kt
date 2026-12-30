package dev.oryxisandroid

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import uniffi.oryxis_mobile.LogEnd
import uniffi.oryxis_mobile.LogLevel
import uniffi.oryxis_mobile.LogLine

/** From what matters most, as the chips stand. */
private val levels = listOf(
    LogLevel.FATAL to R.string.level_fatal, LogLevel.ERROR to R.string.level_error, LogLevel.WARN to R.string.level_warn,
    LogLevel.INFO to R.string.level_info, LogLevel.DEBUG to R.string.level_debug, LogLevel.TRACE to R.string.level_trace,
    LogLevel.UNKNOWN to R.string.level_unknown,
)

@Composable
private fun levelColor(level: LogLevel): Color {
    val colors = MaterialTheme.colorScheme
    val isDark = colors.background.red < 0.5f
    return when (level) {
        LogLevel.FATAL -> if (isDark) Color(0xFFF07BC8) else Color(0xFFA3127A)
        LogLevel.ERROR -> if (isDark) Color(0xFFFF8A7A) else colors.error
        LogLevel.WARN -> if (isDark) colors.tertiary else Color(0xFFB07A00)
        LogLevel.INFO -> colors.primary
        LogLevel.DEBUG -> if (isDark) Color(0xFF8AB4E8) else Color(0xFF2F6CB0)
        LogLevel.TRACE -> colors.outline
        LogLevel.UNKNOWN -> colors.outlineVariant
    }
}

/** For the names of several containers beside their lines. */
@Composable
private fun sourceColor(source: Int): Color {
    val isDark = MaterialTheme.colorScheme.background.red < 0.5f
    val all = if (isDark) listOf(0xFF7FD1AE, 0xFF8AB4E8, 0xFFF0C274, 0xFFD7A3E8) else listOf(0xFF1B6B4F, 0xFF2F6CB0, 0xFF7A5900, 0xFF7B3F92)
    return Color(all[source % all.size])
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogScreen(log: ContainerLog, containers: Containers, ui: UiState, model: AppModel, onBack: () -> Unit) {
    val lines by log.lines.collectAsStateWithLifecycle()
    val paused by log.paused.collectAsStateWithLifecycle()
    val waiting by log.waiting.collectAsStateWithLifecycle()
    val filter by log.filter.collectAsStateWithLifecycle()
    val ended by log.ended.collectAsStateWithLifecycle()
    val status by containers.status.collectAsStateWithLifecycle()
    var options by rememberSaveable { mutableStateOf(false) }
    // By their ids: the oldest lines may be gone by the time they are copied.
    var selected by remember(log) { mutableStateOf(emptyMap<ULong, LogLine>()) }
    var last by remember(log) { mutableStateOf<ULong?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) {
        if (it != null) model.saveText(it, log.text(log.lines.value))
    }
    val menu = listOf(
        MenuEntry(R.string.save_lines, R.drawable.ic_download) {
            model.leavingBriefly = true
            picker.launch("${log.title}-${LocalDate.now()}.log")
        },
        MenuEntry(R.string.copy_lines, R.drawable.ic_copy) { model.copy(log.text(log.lines.value)) },
    )
    val leaveSelection = {
        selected = emptyMap()
        last = null
    }
    BackHandler(selected.isNotEmpty()) { leaveSelection() }
    Scaffold(
        topBar = {
            if (selected.isNotEmpty()) {
                SelectedLines(selected.size, leaveSelection) {
                    // In the order they have on the screen.
                    model.copy(log.text(selected.values.sortedWith(compareBy({ it.time }, { it.id }))))
                    leaveSelection()
                }
            } else {
                PageBar(log.title, onBack) {
                    IconButton({ log.pause(!paused) }) {
                        Glyph(if (paused) R.drawable.ic_play else R.drawable.ic_pause, stringResource(if (paused) R.string.resume_logs else R.string.pause_logs))
                    }
                    IconButton({ options = !options }) {
                        Glyph(
                            R.drawable.ic_filter, stringResource(R.string.log_options),
                            tint = MaterialTheme.colorScheme.run { if (options) primary else onSurface },
                        )
                    }
                    MoreMenu(menu)
                }
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { insets ->
        Column(Modifier.padding(insets).consumeWindowInsets(insets).fillMaxSize()) {
            Status(ui)
            AnimatedVisibility(options) { Options(log) }
            if (!options || !isLow()) {
                SearchField(filter.text, stringResource(R.string.search_logs)) { log.choose(filter.copy(text = it)) }
                val wrong by log.wrong.collectAsStateWithLifecycle()
                wrong?.let { Text(it, Modifier.padding(horizontal = 32.dp).padding(bottom = 4.dp), MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (log.isPart) Box(Modifier.padding(horizontal = 32.dp).padding(bottom = 4.dp)) { Hint(stringResource(R.string.first_logs, log.containers.size)) }
                LevelChips(filter.levels) { log.choose(filter.copy(levels = it)) }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Lines(log, lines, paused, selected.keys, onSelect = { line, range ->
                    val from = lines.indexOfFirst { it.id == last }
                    val to = lines.indexOf(line)
                    selected = when {
                        range && from >= 0 -> selected + lines.subList(minOf(from, to), maxOf(from, to) + 1).associateBy { it.id }
                        line.id in selected -> selected - line.id
                        else -> selected + (line.id to line)
                    }
                    last = line.id
                })
                if (lines.isEmpty()) Empty(isFiltered = filter != ContainerLog.everything, isWaiting = ended == null && status !is Tab.Status.Ended)
                if (paused) {
                    val name = if (waiting > 0) pluralStringResource(R.plurals.new_lines, waiting, waiting) else stringResource(R.string.to_the_end)
                    ExtendedFloatingActionButton(
                        { log.pause(false) }, Modifier.align(Alignment.BottomCenter).padding(Space.page).height(44.dp),
                        shape = CircleShape,
                        containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
                    ) {
                        Icon(Icons.Filled.KeyboardArrowDown, null)
                        Text(name, Modifier.padding(start = Space.small))
                    }
                }
            }
            End(log, ended, status, containers)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectedLines(count: Int, onClose: () -> Unit, onCopy: () -> Unit) = TopAppBar(
    title = { Text(pluralStringResource(R.plurals.selected, count, count), maxLines = 1) },
    navigationIcon = { IconButton(onClose) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) } },
    actions = { IconButton(onCopy) { Glyph(R.drawable.ic_copy, stringResource(R.string.copy)) } },
    expandedHeight = if (isLow()) 48.dp else 64.dp,
    colors = MaterialTheme.colorScheme.run {
        TopAppBarDefaults.topAppBarColors(
            containerColor = secondaryContainer, titleContentColor = onSecondaryContainer,
            navigationIconContentColor = onSecondaryContainer, actionIconContentColor = onSecondaryContainer,
        )
    },
)

@Composable
private fun LevelChips(chosen: List<LogLevel>, onChoose: (List<LogLevel>) -> Unit) = Row(
    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Space.page),
    Arrangement.spacedBy(Space.small),
) {
    levels.forEach { (level, name) ->
        val on = level in chosen
        FilterChip(
            on,
            { onChoose(if (on) chosen - level else chosen + level) },
            { Text(stringResource(name)) },
            leadingIcon = { Box(Modifier.size(8.dp).background(levelColor(level), CircleShape)) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Options(log: ContainerLog) {
    val filter by log.filter.collectAsStateWithLifecycle()
    val range by log.range.collectAsStateWithLifecycle()
    val times by log.timestamps.collectAsStateWithLifecycle()
    val wrap by log.wrap.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxWidth().heightIn(max = if (isLow()) 180.dp else 420.dp).verticalScroll(rememberScrollState())
            .padding(horizontal = Space.page).padding(bottom = Space.small),
        Arrangement.spacedBy(Space.small),
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.small)) {
            val chip = @Composable { name: Int, on: Boolean, change: (Boolean) -> Unit ->
                FilterChip(on, { change(!on) }, { Text(stringResource(name)) })
            }
            chip(R.string.regular_expression, filter.regex) { log.choose(filter.copy(regex = it)) }
            chip(R.string.match_case, filter.caseSensitive) { log.choose(filter.copy(caseSensitive = it)) }
            chip(R.string.stdout, filter.stdout) { log.choose(filter.copy(stdout = it)) }
            chip(R.string.stderr, filter.stderr) { log.choose(filter.copy(stderr = it)) }
            chip(R.string.show_times, times) { log.timestamps.value = it }
            chip(R.string.wrap_lines, wrap) { log.wrap.value = it }
        }
        Field(stringResource(R.string.exclude), filter.exclude) { log.choose(filter.copy(exclude = it)) }
        Row(Modifier, Arrangement.spacedBy(Space.gap)) {
            Box(Modifier.weight(1f)) {
                val name = @Composable { lines: Int -> stringResource(R.string.newest_lines, lines) }
                val names = listOf(100, 500, 2_000, 10_000).associateWith { name(it) }
                Choice(stringResource(R.string.begin_with), range.lines, names.keys.toList(), { names.getValue(it) }) {
                    if (it != null) log.range.value = range.copy(lines = it)
                }
            }
            Box(Modifier.weight(1f)) {
                val names = mapOf(
                    15 to stringResource(R.string.minutes_15), 60 to stringResource(R.string.hour_1), 360 to stringResource(R.string.hours_6),
                    1_440 to stringResource(R.string.day_1), 10_080 to stringResource(R.string.week_1),
                )
                Choice(
                    stringResource(R.string.not_older_than), range.minutes, names.keys.toList(), { names.getValue(it) },
                    none = stringResource(R.string.any_age),
                ) { log.range.value = range.copy(minutes = it) }
            }
        }
    }
}

@Composable
private fun Empty(isFiltered: Boolean, isWaiting: Boolean) = Column {
    if (isWaiting) LinearProgressIndicator(Modifier.fillMaxWidth())
    Box(Modifier.padding(Space.page)) {
        Hint(stringResource(if (isFiltered) R.string.log_nothing_found else R.string.log_empty))
    }
}

/** Why nothing more comes, and the way on. */
@Composable
private fun End(log: ContainerLog, ended: LogEnd?, status: Tab.Status, containers: Containers) {
    val text = when {
        status is Tab.Status.Ended -> status.error?.ifBlank { null } ?: stringResource(R.string.connection_lost)
        ended is LogEnd.Failed -> ended.reason.ifBlank { stringResource(R.string.connection_lost) }
        ended == LogEnd.Stopped -> stringResource(if (log.containers.size > 1) R.string.logs_stopped else R.string.log_stopped)
        else -> return
    }
    Panel {
        Text(text, color = if (ended == LogEnd.Stopped) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error, maxLines = 4, overflow = TextOverflow.Ellipsis)
        if (status is Tab.Status.Ended) SideButton(R.string.reconnect, R.drawable.ic_refresh, onClick = containers::reconnect)
        else SideButton(R.string.follow_again, R.drawable.ic_refresh) { log.range.value = log.range.value.run { copy(turn = turn + 1) } }
    }
}

private val shortTime = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
private val codeStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)

/** [onSelect]: a line was held or tapped, with `true` to take all up to it. */
@Composable
private fun Lines(log: ContainerLog, lines: List<LogLine>, paused: Boolean, selected: Set<ULong>, onSelect: (LogLine, Boolean) -> Unit) {
    val times by log.timestamps.collectAsStateWithLifecycle()
    val wrap by log.wrap.collectAsStateWithLifecycle()
    val state = rememberLazyListState()
    // Somebody who scrolls back wants to read: the end waits for them, and
    // goes on when they are back there. Only a finger does that.
    val following = remember(log) {
        object : NestedScrollConnection {
            var byFinger = false

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                if (consumed.y > 0 && !log.paused.value) {
                    byFinger = true
                    log.pause(true)
                } else if (available.y < 0 && byFinger && log.paused.value) {
                    byFinger = false
                    log.pause(false)
                }
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(lines, paused) { if (!paused && lines.isNotEmpty()) state.scrollToItem(lines.lastIndex) }
    val several = log.containers.size > 1
    BoxWithConstraints(Modifier.fillMaxSize().padding(top = Space.small).background(MaterialTheme.colorScheme.surfaceContainerLowest)) {
        val widest = maxWidth
        LazyColumn(
            Modifier.fillMaxSize().nestedScroll(following)
                .then(if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())),
            state,
            PaddingValues(top = 4.dp, bottom = if (paused) 76.dp else 4.dp),
        ) {
            items(lines, { it.id.toLong() }) { line ->
                Line(
                    line, times, wrap, if (several) log.nameOf(line) else null, line.id in selected,
                    Modifier.widthIn(min = widest).then(if (wrap) Modifier.fillMaxWidth() else Modifier),
                    onTap = if (selected.isEmpty()) null else { { onSelect(line, false) } },
                ) { onSelect(line, true) }
            }
        }
    }
}

@Composable
private fun Line(
    line: LogLine,
    times: Boolean,
    wrap: Boolean,
    name: String?,
    isSelected: Boolean,
    modifier: Modifier,
    onTap: (() -> Unit)?,
    onHold: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val color = levelColor(line.level)
    val level = stringResource(levels.first { it.first == line.level }.second)
    val nameColor = sourceColor(line.source.toInt())
    val text = remember(line, times, name, colors) {
        buildAnnotatedString {
            val time = line.time?.takeIf { times }
            if (time != null) withStyle(SpanStyle(colors.onSurfaceVariant.copy(alpha = 0.75f))) { append(shortTime.format(Instant.ofEpochMilli(time)) + " ") }
            if (name != null) withStyle(SpanStyle(nameColor, fontWeight = FontWeight.Bold)) { append("$name ") }
            val start = length
            append(line.text)
            for ((from, to) in line.matches.chunked(2) { it[0].toInt() to it[1].toInt() }) {
                addStyle(SpanStyle(colors.onTertiary, background = colors.tertiary), start + from, start + to)
            }
        }
    }
    val ground = when {
        isSelected -> colors.secondaryContainer
        line.level == LogLevel.ERROR || line.level == LogLevel.FATAL -> color.copy(alpha = 0.10f)
        else -> Color.Transparent
    }
    Row(
        modifier.background(ground).combinedClickable(onClick = { onTap?.invoke() }, onLongClick = onHold).height(IntrinsicSize.Min)
            .semantics {
                stateDescription = level
                selected = isSelected
            },
    ) {
        Box(Modifier.padding(vertical = 1.dp).width(3.dp).fillMaxHeight().background(color))
        Text(
            text, Modifier.padding(start = Space.small, end = Space.small, top = 1.dp, bottom = 1.dp), colors.onSurface,
            softWrap = wrap, style = codeStyle,
        )
    }
}
