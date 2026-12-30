package dev.oryxisandroid

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MenuDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Whether the phone answers what is done with it. */
val LocalHaptics = compositionLocalOf { true }

/** Set by what answers a touch in its own way, or not at all. */
private class Quiet {
    var now = false
}

private val LocalQuiet = staticCompositionLocalOf { Quiet() }

/** For `LocalHapticFeedback`, so that the setting is for all of it. */
val noHaptics = object : HapticFeedback {
    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) = Unit
}

/** Something worked, or did not. Older systems have no feeling of its own for it. */
fun View.feel(good: Boolean) {
    performHapticFeedback(
        when {
            Build.VERSION.SDK_INT < 30 -> if (good) HapticFeedbackConstants.CONTEXT_CLICK else HapticFeedbackConstants.LONG_PRESS
            good -> HapticFeedbackConstants.CONFIRM
            else -> HapticFeedbackConstants.REJECT
        },
    )
}

/**
 * A tick for each tap that something in here took: a button, a row, a switch.
 * It is felt for every one of them, without any of them knowing about it. A
 * scroll, a long press and a tap on nothing are not. Each window needs it, so
 * the dialogs and menus below have it too.
 */
@Composable
fun Modifier.feelsTaps(): Modifier {
    if (!LocalHaptics.current) return this
    val view = LocalView.current
    val quiet = LocalQuiet.current
    return pointerInput(view, quiet) {
        awaitEachGesture {
            // Before anything in here sees it, and then after all have.
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            quiet.now = false
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Final).changes.find { it.id == down.id } ?: break
                if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                if (change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
                if (change.changedToUpIgnoreConsumed()) {
                    if (change.isConsumed && !quiet.now) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    break
                }
            }
        }
    }
}

/** For what answers a touch in its own way. */
@Composable
fun Modifier.feelsItself(): Modifier {
    val quiet = LocalQuiet.current
    return pointerInput(quiet) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            quiet.now = true
        }
    }
}

/** Connections that open or break, copies that end, and what goes wrong. */
@Composable
fun FeelNews(ui: UiState, model: AppModel) {
    if (!LocalHaptics.current) return
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val feel = remember(view, lifecycle) {
        { good: Boolean -> if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.feel(good) }
    }
    // Not the one that is there already, as after a turn of the phone.
    val before = remember { arrayOf(ui.error) }
    LaunchedEffect(ui.error) {
        if (ui.error != null && ui.error != before[0]) feel(false)
        before[0] = ui.error
    }
    LaunchedEffect(model, feel) { model.copiesEnded.collect { feel(it.failed == 0) } }
    val connections = ui.tabs.map { it.status } + ui.browsers.map { it.status } + ui.desktops.map { it.status }
    for (status in connections) key(status) {
        LaunchedEffect(status, feel) {
            var last = status.value
            status.collect {
                if (it == Tab.Status.Open && last == Tab.Status.Connecting) feel(true)
                // Without an error, somebody wanted it to end.
                if (it is Tab.Status.Ended && it.error != null && last !is Tab.Status.Ended) feel(false)
                last = it
            }
        }
    }
}

// The app's own windows: Material's, that feel taps.

@Composable
fun AlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (() -> Unit)? = null,
    icon: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    iconContentColor: Color = AlertDialogDefaults.iconContentColor,
    properties: DialogProperties = DialogProperties(),
) = androidx.compose.material3.AlertDialog(
    onDismissRequest, confirmButton, Modifier.feelsTaps(), dismissButton, icon, title, text,
    iconContentColor = iconContentColor, properties = properties,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModalBottomSheet(onDismissRequest: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
    androidx.compose.material3.ModalBottomSheet(onDismissRequest, Modifier.feelsTaps(), content = content)

@Composable
fun DropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    shape: Shape = MenuDefaults.shape,
    content: @Composable ColumnScope.() -> Unit,
) = androidx.compose.material3.DropdownMenu(expanded, onDismissRequest, Modifier.feelsTaps(), shape = shape, content = content)
