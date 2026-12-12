package com.aisketch.drawing

import android.app.Application
import com.aisketch.drawing.ai.GeminiApiManager
import com.aisketch.drawing.ai.ImageAnalysisManager
import com.aisketch.drawing.draw.DrawingController
import com.aisketch.drawing.image.ImagePickerManager
import com.aisketch.drawing.security.ApiKeyManager
import com.aisketch.drawing.security.SecureStorageManager
import com.aisketch.drawing.settings.SettingsManager

/**
 * Hand-wired dependency container (the app is small enough that a DI framework would only add
 * build risk). Everything is created lazily, once per process.
 */
class AppContainer(private val app: Application) {
    val settings: SettingsManager by lazy { SettingsManager(app) }
    val secureStorage: SecureStorageManager by lazy { SecureStorageManager(app) }
    val apiKeys: ApiKeyManager by lazy { ApiKeyManager(secureStorage) }
    val gemini: GeminiApiManager by lazy { GeminiApiManager(isOnline = { NetworkUtil.isOnline(app) }) }
    val analysis: ImageAnalysisManager by lazy { ImageAnalysisManager(gemini) }
    val imageManager: ImagePickerManager by lazy { ImagePickerManager(app) }
    val controller: DrawingController by lazy {
        DrawingController(app, settings, apiKeys, analysis, imageManager)
    }
}

class SketchApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
