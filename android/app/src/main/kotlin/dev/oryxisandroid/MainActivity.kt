package dev.oryxisandroid

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        block(!model.settings.screenshotsAllowed.value)
        lifecycleScope.launch { model.settings.screenshotsAllowed.collect { block(!it) } }
        enableEdgeToEdge()
        if (savedInstanceState == null) follow(intent)
        setContent {
            val appearance by model.settings.appearance.collectAsStateWithLifecycle()
            AppTheme(isDark(appearance)) { App(model) }
        }
    }

    /** Passwords and shells: no screenshots and no preview in the app
     *  switcher, unless the person allows them. */
    private fun block(yes: Boolean) = window.setFlags(
        if (yes) WindowManager.LayoutParams.FLAG_SECURE else 0, WindowManager.LayoutParams.FLAG_SECURE,
    )

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        follow(intent)
    }

    /** A pairing link, opened from a camera or another app, or the
     *  notification of what is open. */
    private fun follow(intent: Intent) {
        // The list of recent apps sends the last one again.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (intent.action == Intent.ACTION_VIEW) intent.dataString?.let(model::follow)
        // Any app may start this one. The rest is only for our notifications.
        if (intent.getStringExtra(OURS) != model.settings.ours) return
        val what = intent.action
        if (what == SHELL || what == FILES || what == MONITOR) intent.getStringExtra(HOST)?.let { model.goTo(it, what) }
        if (intent.action == SHARES) {
            intent.getStringExtra(HOST)?.let { model.goToShares(it, intent.getStringExtra(ShareNotices.STOP)) }
        }
    }

    override fun onStart() {
        super.onStart()
        model.enteredForeground()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) model.leftForeground()
    }

    companion object {
        const val SHELL = "shell"
        const val FILES = "files"
        const val MONITOR = "monitor"
        const val SHARES = "shares"
        const val HOST = "host"

        /** [Settings.ours], on what the app sends to itself. */
        const val OURS = "ours"
    }
}
