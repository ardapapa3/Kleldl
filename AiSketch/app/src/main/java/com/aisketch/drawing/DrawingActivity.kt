package com.aisketch.drawing

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.aisketch.drawing.draw.DrawingCanvasView
import com.aisketch.drawing.draw.Stage
import com.aisketch.drawing.overlay.FloatingMenuView
import com.aisketch.drawing.overlay.FloatingOverlayService
import com.aisketch.drawing.overlay.MenuHost
import com.aisketch.drawing.permissions.PermissionManager
import com.aisketch.drawing.ui.ButtonKind
import com.aisketch.drawing.ui.Ui
import kotlinx.coroutines.launch

/**
 * In-app drawing page. It is the fallback when the "display over other apps" permission is not
 * granted, and a convenient way to watch a drawing full screen. It uses the same controller and the
 * same control panel as the floating menu, so both behave identically.
 */
class DrawingActivity : ComponentActivity(), MenuHost {

    private val container get() = (application as SketchApp).container
    private val controller get() = container.controller

    private lateinit var root: FrameLayout
    private lateinit var hint: TextView
    private var panel: FloatingMenuView? = null
    private lateinit var controlsButton: TextView

    private val picker = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) lifecycleScope.launch { controller.importPickedImage(uri) }
    }

    override val isOverlay: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }
        setContentView(root)
        Ui.applySystemBars(this, root, Ui.palette(this))
        // The page is white in both light and dark mode, so the bar icons must always be dark.
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        root.addView(DrawingCanvasView(this, controller), FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))

        hint = Ui.text(this, "Tap Controls, then Upload Image.", 16f, 0xFF6B6F7B.toInt()).apply {
            gravity = Gravity.CENTER
        }
        root.addView(hint, FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.CENTER))

        val p = Ui.palette(this)
        controlsButton = Ui.button(this, p, "Controls", ButtonKind.PRIMARY) { togglePanel() }
        root.addView(
            controlsButton,
            FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, Ui.dp(this@DrawingActivity, 16), Ui.dp(this@DrawingActivity, 16))
            },
        )

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (panel != null) closePanel() else finish()
                }
            },
        )

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.state.collect { s ->
                    hint.visibility = if (s.stage == Stage.IDLE && !s.hasScene) View.VISIBLE else View.GONE
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // While this screen shows the drawing, the floating page stays hidden.
        controller.inAppScreenVisible = true
        controller.setPageVisible(false)
    }

    override fun onStop() {
        controller.inAppScreenVisible = false
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Ui.applySystemBars(this, root, Ui.palette(this))
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        if (panel != null) {
            closePanel()
            openPanel()
        }
    }

    // ------------------------------------------------------------------------ panel

    private fun togglePanel() {
        if (panel != null) closePanel() else openPanel()
    }

    private fun openPanel() {
        val maxH = (resources.displayMetrics.heightPixels * 0.72f).toInt()
        val view = FloatingMenuView(this, controller, container.settings, container.apiKeys, this, maxH)
        val width = minOf(Ui.dp(this, 340), resources.displayMetrics.widthPixels - Ui.dp(this, 24))
        root.addView(
            view,
            FrameLayout.LayoutParams(width, Ui.WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                setMargins(0, 0, 0, Ui.dp(this@DrawingActivity, 72))
            },
        )
        panel = view
    }

    private fun closePanel() {
        panel?.let { root.removeView(it) }
        panel = null
    }

    // ------------------------------------------------------------------------ MenuHost

    override fun onUpload() {
        closePanel()
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    override fun onTogglePage() {
        finish()
    }

    override fun onClosePanel() = closePanel()

    override fun onHideMenu() = closePanel()

    override fun onStopMenu() = closePanel()

    override fun onFloatingEnabledChanged(enabled: Boolean) {
        container.settings.setFloatingEnabled(enabled)
        if (enabled && PermissionManager.canDrawOverlays(this)) {
            FloatingOverlayService.start(this)
        } else if (!enabled) {
            FloatingOverlayService.stop(this)
        }
    }

    override fun onOpenApiSettings() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_MANAGE_KEY, true),
        )
    }
}
