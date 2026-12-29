package dev.oryxisandroid

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color

private val colors = darkColorScheme(
    primary = Color(0xFF7FD1AE),
    onPrimary = Color(0xFF06281B),
    primaryContainer = Color(0xFF1F4D3C),
    onPrimaryContainer = Color(0xFFC4F0DC),
    secondaryContainer = Color(0xFF26443A),
    onSecondaryContainer = Color(0xFFD3EDE1),
    surfaceVariant = Color(0xFF263038),
    onSurfaceVariant = Color(0xFFC3CCD3),
    surfaceContainerLow = Color(0xFF161C21),
    surfaceContainer = Color(0xFF1A2126),
    surfaceContainerHigh = Color(0xFF212A30),
    surfaceContainerHighest = Color(0xFF29333A),
    background = Color(0xFF101418),
    surface = Color(0xFF101418),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Passwords and shells: no screenshots, no preview in the app
        // switcher.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        if (savedInstanceState == null) follow(intent)
        setContent {
            MaterialTheme(colorScheme = colors) { App(model) }
        }
    }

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
