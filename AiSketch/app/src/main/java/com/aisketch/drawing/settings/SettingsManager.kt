package com.aisketch.drawing.settings

import android.content.Context
import android.content.SharedPreferences
import com.aisketch.drawing.engine.DrawingSpeed
import com.aisketch.drawing.engine.QualityLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Immutable snapshot of every user-visible setting. */
data class AppSettings(
    val autoCleanup: Boolean = true,
    val speed: DrawingSpeed = DrawingSpeed.MEDIUM,
    val quality: QualityLevel = QualityLevel.MEDIUM,
    val floatingEnabled: Boolean = true,
    /** True once an API key has passed validation. Gates the main interface. */
    val apiValidated: Boolean = false,
    /** Gemini model chosen during validation (editable). */
    val model: String? = null,
)

/**
 * Persists non-secret settings in SharedPreferences and exposes them as a [StateFlow].
 * The API key itself is NOT stored here; see SecureStorageManager / ApiKeyManager.
 */
class SettingsManager(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(read())
    val state: StateFlow<AppSettings> = _state.asStateFlow()
    val current: AppSettings get() = _state.value

    private fun read(): AppSettings = AppSettings(
        autoCleanup = prefs.getBoolean(K_CLEANUP, true),
        speed = enumOr(prefs.getString(K_SPEED, null), DrawingSpeed.MEDIUM),
        quality = enumOr(prefs.getString(K_QUALITY, null), QualityLevel.MEDIUM),
        floatingEnabled = prefs.getBoolean(K_FLOATING, true),
        apiValidated = prefs.getBoolean(K_API_OK, false),
        model = prefs.getString(K_MODEL, null)?.takeIf { it.isNotBlank() },
    )

    private inline fun <reified E : Enum<E>> enumOr(name: String?, default: E): E =
        name?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: default

    private fun edit(block: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(block).apply()
        _state.value = read()
    }

    fun setAutoCleanup(on: Boolean) = edit { putBoolean(K_CLEANUP, on) }
    fun setSpeed(speed: DrawingSpeed) = edit { putString(K_SPEED, speed.name) }
    fun setQuality(quality: QualityLevel) = edit { putString(K_QUALITY, quality.name) }
    fun setFloatingEnabled(on: Boolean) = edit { putBoolean(K_FLOATING, on) }
    fun setApiValidated(ok: Boolean, model: String? = null) = edit {
        putBoolean(K_API_OK, ok)
        if (ok) putString(K_MODEL, model) else remove(K_MODEL)
    }

    fun setModel(model: String?) = edit {
        if (model.isNullOrBlank()) remove(K_MODEL) else putString(K_MODEL, model.trim())
    }

    // --- small bits of UI/session state that don't need to be observed ---

    /** True while a drawing is running; if it is still true at next start the drawing was interrupted. */
    var drawingInProgress: Boolean
        get() = prefs.getBoolean(K_IN_PROGRESS, false)
        set(v) = prefs.edit().putBoolean(K_IN_PROGRESS, v).apply()

    /** Floating bubble position: which edge and vertical offset in px. */
    var bubbleOnRight: Boolean
        get() = prefs.getBoolean(K_BUBBLE_RIGHT, true)
        set(v) = prefs.edit().putBoolean(K_BUBBLE_RIGHT, v).apply()

    var bubbleY: Int
        get() = prefs.getInt(K_BUBBLE_Y, -1)
        set(v) = prefs.edit().putInt(K_BUBBLE_Y, v).apply()

    private companion object {
        const val FILE = "settings"
        const val K_CLEANUP = "auto_cleanup"
        const val K_SPEED = "speed"
        const val K_QUALITY = "quality"
        const val K_FLOATING = "floating_enabled"
        const val K_API_OK = "api_validated"
        const val K_MODEL = "model"
        const val K_IN_PROGRESS = "drawing_in_progress"
        const val K_BUBBLE_RIGHT = "bubble_right"
        const val K_BUBBLE_Y = "bubble_y"
    }
}
