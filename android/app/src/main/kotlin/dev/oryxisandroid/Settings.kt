package dev.oryxisandroid

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class Appearance { System, Dark, Light }

/** What this phone remembers outside the vault: nothing secret. */
class Settings(context: Context) {
    private val stored = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val lockAfter = MutableStateFlow(stored.getInt("lock_after", 5))

    /** Minutes away from the app before the vault locks. */
    val lockAfterMinutes = lockAfter.asStateFlow()

    fun setLockAfter(minutes: Int) {
        stored.edit { putInt("lock_after", minutes) }
        lockAfter.value = minutes
    }

    private val screenshots = MutableStateFlow(stored.getBoolean("screenshots", false))
    val screenshotsAllowed = screenshots.asStateFlow()

    fun allowScreenshots(yes: Boolean) {
        stored.edit { putBoolean("screenshots", yes) }
        screenshots.value = yes
    }

    /** Dark, as a terminal is, until something else is chosen. */
    private val look = MutableStateFlow(
        Appearance.entries.find { it.name == stored.getString("appearance", null) } ?: Appearance.Dark,
    )
    val appearance = look.asStateFlow()

    fun setAppearance(chosen: Appearance) {
        stored.edit { putString("appearance", chosen.name) }
        look.value = chosen
    }

    private val pill = MutableStateFlow(
        LiveMode.entries.find { it.name == stored.getString("live_status", null) } ?: LiveMode.Full,
    )
    val liveMode = pill.asStateFlow()

    fun setLiveMode(chosen: LiveMode) {
        stored.edit { putString("live_status", chosen.name) }
        pill.value = chosen
    }

    var fontSize: Float
        get() = stored.getFloat("font_size", 13f)
        set(size) = stored.edit { putFloat("font_size", size) }

    var askedForNotifications: Boolean
        get() = stored.getBoolean("asked_notifications", false)
        set(asked) = stored.edit { putBoolean("asked_notifications", asked) }
}
