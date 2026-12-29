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

    /** A pairing link, opened from a camera or another app. */
    private fun follow(intent: Intent) {
        if (intent.action == Intent.ACTION_VIEW) intent.dataString?.let(model::follow)
    }

    override fun onStart() {
        super.onStart()
        model.enteredForeground()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) model.leftForeground()
    }
}
