package dev.oryxisandroid

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView

/** In a dialog that asks for trust: no tap counts that went through a window
 *  of another app lying over it. Android 12 and later see to it themselves. */
@Composable
fun OnlySeenTaps() {
    if (Build.VERSION.SDK_INT >= 31) return
    val view = LocalView.current
    SideEffect { view.rootView.filterTouchesWhenObscured = true }
}
