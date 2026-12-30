package dev.oryxisandroid

import android.content.Context
import androidx.core.content.edit
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.oryxis_mobile.ScreenCursorShape

enum class Appearance { System, Dark, Light }

/** What this phone remembers outside the vault: nothing secret. */
class Settings(context: Context) {
    private val stored = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Known to this app alone, to tell its own notifications from another
     *  app that starts it. Kept: a notification may outlive the app. */
    val ours: String = stored.getString("ours", null)
        ?: UUID.randomUUID().toString().also { stored.edit { putString("ours", it) } }

    private val typed = MutableStateFlow(stored.getBoolean("typed_password", true))

    /** Whether somebody chose a password for the vault, as all did before the
     *  phone's lock opened it. It still opens that vault in an emergency. */
    val typedPassword = typed.asStateFlow()

    fun setTypedPassword(yes: Boolean) {
        // Written before the vault is made that it is about.
        stored.edit(commit = true) { putBoolean("typed_password", yes) }
        typed.value = yes
    }

    /** When the person was last asked to make a backup. */
    private val told = MutableStateFlow(stored.getLong("told_of_backup", 0))
    val toldOfBackup = told.asStateFlow()

    fun toldOfBackup(at: Long = System.currentTimeMillis()) {
        stored.edit { putLong("told_of_backup", at) }
        told.value = at
    }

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

    private val streaming = MutableStateFlow(stored.getBoolean("streamer", false))

    /** Whether the addresses of servers are covered. */
    val streamer = streaming.asStateFlow()

    fun setStreamer(on: Boolean) {
        stored.edit { putBoolean("streamer", on) }
        streaming.value = on
    }

    private val ticks = MutableStateFlow(stored.getBoolean("haptics", true))

    /** Whether the phone vibrates a little when something is done with it. */
    val haptics = ticks.asStateFlow()

    fun setHaptics(on: Boolean) {
        stored.edit { putBoolean("haptics", on) }
        ticks.value = on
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

    private val font = MutableStateFlow(stored.getFloat("font_size", 13f))

    /** Of the terminal. */
    val textSize = font.asStateFlow()

    fun setTextSize(size: Float) {
        font.value = size.coerceIn(SMALLEST, LARGEST)
        stored.edit { putFloat("font_size", font.value) }
    }

    /** By name; empty is the app's own. */
    private val theme = MutableStateFlow(stored.getString("terminal_theme", null).orEmpty())
    val terminalTheme = theme.asStateFlow()

    fun setTerminalTheme(name: String) {
        stored.edit { putString("terminal_theme", name) }
        theme.value = name
    }

    private val shape = MutableStateFlow(
        ScreenCursorShape.entries.find { it.name == stored.getString("cursor", null) } ?: ScreenCursorShape.BLOCK,
    )
    val cursor = shape.asStateFlow()

    fun setCursor(chosen: ScreenCursorShape) {
        stored.edit { putString("cursor", chosen.name) }
        shape.value = chosen
    }

    var askedForNotifications: Boolean
        get() = stored.getBoolean("asked_notifications", false)
        set(asked) = stored.edit { putBoolean("asked_notifications", asked) }

    companion object {
        const val SMALLEST = 6f
        const val LARGEST = 32f
    }
}
