package com.aisketch.drawing.overlay

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.content.res.ColorStateList
import com.aisketch.drawing.draw.DrawingController
import com.aisketch.drawing.draw.DrawingUiState
import com.aisketch.drawing.draw.Stage
import com.aisketch.drawing.engine.DrawingSpeed
import com.aisketch.drawing.engine.QualityLevel
import com.aisketch.drawing.security.ApiKeyManager
import com.aisketch.drawing.settings.SettingsManager
import com.aisketch.drawing.ui.ButtonKind
import com.aisketch.drawing.ui.Ui
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** What the host (overlay service or in-app screen) does for the panel's navigation buttons. */
interface MenuHost {
    /** False inside the app, where there is no floating bubble to hide or stop. */
    val isOverlay: Boolean
    fun onUpload()
    fun onTogglePage()
    fun onClosePanel()
    fun onHideMenu()
    fun onStopMenu()
    fun onFloatingEnabledChanged(enabled: Boolean)
    fun onOpenApiSettings()
}

private class BoundedScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST),
        )
    }
}

/**
 * The compact control panel: Upload Image, Drawing Status, Pause, Resume, Restart, Clear and Settings
 * (spec section 9). It renders [DrawingController.state] live and writes settings straight to
 * [SettingsManager], so every setting persists immediately.
 */
class FloatingMenuView(
    context: Context,
    private val controller: DrawingController,
    private val settings: SettingsManager,
    private val apiKeys: ApiKeyManager,
    private val host: MenuHost,
    maxHeightPx: Int,
) : FrameLayout(context) {

    private val p = Ui.palette(context)
    private val scroll = BoundedScrollView(context, maxHeightPx)
    private val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private var scope: CoroutineScope? = null

    // main page widgets
    private lateinit var statusText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var noticeText: TextView
    private lateinit var errorText: TextView
    private lateinit var btnPause: TextView
    private lateinit var btnResume: TextView
    private lateinit var btnRestart: TextView
    private lateinit var btnClear: TextView
    private lateinit var btnPage: TextView

    init {
        val r = Ui.dp(context, 22).toFloat()
        background = Ui.rounded(p.card, r, p.outline, Ui.dp(context, 1))
        clipToOutline = true
        outlineProvider = ViewOutlineProvider.BACKGROUND
        elevation = Ui.dp(context, 10).toFloat()
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        showMain()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val s = CoroutineScope(Dispatchers.Main.immediate + Job())
        scope = s
        s.launch { controller.state.collect { render(it) } }
    }

    override fun onDetachedFromWindow() {
        scope?.cancel()
        scope = null
        super.onDetachedFromWindow()
    }

    // ------------------------------------------------------------------------ main page

    private fun pad(): Int = Ui.dp(context, 16)

    private fun showMain() {
        body.removeAllViews()
        body.setPadding(pad(), pad(), pad(), pad())

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(Ui.text(context, "AI Sketch", 18f, p.text, bold = true), Ui.lp(0, Ui.WRAP, 1f))
        header.addView(
            Ui.button(context, p, "✕", ButtonKind.TEXT) { host.onClosePanel() }.apply { minHeight = 0; minimumWidth = 0 },
            Ui.lp(Ui.WRAP, Ui.WRAP),
        )
        body.addView(header, Ui.lp(Ui.MATCH, Ui.WRAP, b = Ui.dp(context, 8)))

        // Drawing status
        statusText = Ui.text(context, "", 14f, p.text, bold = true)
        body.addView(statusText, Ui.lp(Ui.MATCH, Ui.WRAP))
        progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(p.primary)
            progressBackgroundTintList = ColorStateList.valueOf(p.cardAlt)
            indeterminateTintList = ColorStateList.valueOf(p.primary)
        }
        body.addView(progress, Ui.lp(Ui.MATCH, Ui.dp(context, 8), t = Ui.dp(context, 8)))
        noticeText = Ui.text(context, "", 12f, p.textDim).apply { visibility = View.GONE }
        body.addView(noticeText, Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(context, 8)))
        errorText = Ui.text(context, "", 12f, p.danger).apply { visibility = View.GONE }
        body.addView(errorText, Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(context, 8)))

        val gap = Ui.dp(context, 8)
        body.addView(
            Ui.button(context, p, "Upload Image", ButtonKind.PRIMARY) { host.onUpload() },
            Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(context, 14)),
        )

        btnPause = Ui.button(context, p, "Pause Drawing") { controller.pause() }
        btnResume = Ui.button(context, p, "Resume Drawing") { controller.resume() }
        btnRestart = Ui.button(context, p, "Restart Drawing") { controller.restart() }
        btnClear = Ui.button(context, p, "Clear Drawing", ButtonKind.DANGER) { controller.clear() }
        body.addView(pair(btnPause, btnResume, gap), Ui.lp(Ui.MATCH, Ui.WRAP, t = gap))
        body.addView(pair(btnRestart, btnClear, gap), Ui.lp(Ui.MATCH, Ui.WRAP, t = gap))

        btnPage = Ui.button(context, p, if (host.isOverlay) "Hide page" else "Close page") { host.onTogglePage() }
        body.addView(
            pair(Ui.button(context, p, "Settings") { showSettings() }, btnPage, gap),
            Ui.lp(Ui.MATCH, Ui.WRAP, t = gap),
        )
        if (host.isOverlay) {
            body.addView(
                pair(
                    Ui.button(context, p, "Hide menu", ButtonKind.TEXT) { host.onHideMenu() },
                    Ui.button(context, p, "Stop menu", ButtonKind.TEXT) { host.onStopMenu() },
                    gap,
                ),
                Ui.lp(Ui.MATCH, Ui.WRAP, t = gap),
            )
        }
        render(controller.state.value)
    }

    private fun pair(a: View, b: View, gap: Int): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(a, Ui.lp(0, Ui.WRAP, 1f, r = gap / 2))
        addView(b, Ui.lp(0, Ui.WRAP, 1f, l = gap / 2))
    }

    private fun render(s: DrawingUiState) {
        if (!::statusText.isInitialized || statusText.parent == null) return
        val pct = (s.progress * 100f).roundToInt()
        statusText.text = when (s.stage) {
            Stage.IDLE -> "Ready · upload an image to begin"
            Stage.SKETCH_ANIMATION -> (if (s.paused) "Paused · " else "") + "${Stage.SKETCH_ANIMATION.label} · $pct%"
            Stage.CLEANUP -> (if (s.paused) "Paused · " else "") + "${Stage.CLEANUP.label} · $pct%"
            Stage.COMPLETED -> Stage.COMPLETED.label + " ✓"
            else -> s.stage.label + "…"
        }
        if (s.isPreparing) {
            progress.isIndeterminate = true
        } else {
            progress.isIndeterminate = false
            progress.progress = (s.progress * 1000f).roundToInt()
        }
        noticeText.visibility = if (s.notice.isNullOrEmpty()) View.GONE else View.VISIBLE
        noticeText.text = s.notice ?: ""
        noticeText.setTextColor(if (s.noticeIsWarning) p.warning else p.textDim)
        errorText.visibility = if (s.error.isNullOrEmpty()) View.GONE else View.VISIBLE
        errorText.text = s.error ?: ""

        Ui.setEnabledLook(btnPause, s.isDrawing && !s.paused)
        Ui.setEnabledLook(btnResume, s.paused)
        Ui.setEnabledLook(btnRestart, s.canRestart && !s.isPreparing)
        Ui.setEnabledLook(btnClear, s.hasScene || s.isPreparing || s.stage == Stage.ERROR || s.canRestart)
        if (host.isOverlay) btnPage.text = if (s.pageVisible) "Hide page" else "Show page"
    }

    // ------------------------------------------------------------------------ settings page

    private fun showSettings() {
        body.removeAllViews()
        body.setPadding(pad(), pad(), pad(), pad())
        val cur = settings.current

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            Ui.button(context, p, "‹ Back", ButtonKind.TEXT) { showMain() }.apply { minHeight = 0; minimumWidth = 0 },
            Ui.lp(Ui.WRAP, Ui.WRAP),
        )
        header.addView(Ui.text(context, "Settings", 18f, p.text, bold = true), Ui.lp(0, Ui.WRAP, 1f, l = Ui.dp(context, 6)))
        body.addView(header, Ui.lp(Ui.MATCH, Ui.WRAP, b = Ui.dp(context, 8)))

        body.addView(
            Ui.switchRow(
                context, p, "Automatic Sketch Cleanup",
                "Fades the temporary guide lines near completion",
                cur.autoCleanup,
            ) { settings.setAutoCleanup(it) },
        )

        body.addView(label("Drawing speed"), Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(context, 12)))
        val speeds = DrawingSpeed.values()
        body.addView(
            Ui.segmented(context, p, listOf("Slow", "Medium", "Fast"), cur.speed.ordinal) { settings.setSpeed(speeds[it]) },
            Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(context, 6)),
        )

        body.addView(label("Drawing quality"), Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(context, 12)))
        val levels = QualityLevel.values()
        body.addView(
            Ui.segmented(context, p, listOf("Low", "Medium", "High"), cur.quality.ordinal) { settings.setQuality(levels[it]) },
            Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(context, 6)),
        )
        body.addView(
            Ui.text(context, "Quality and cleanup apply to the next drawing; speed applies immediately.", 11f, p.textDim),
            Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(context, 4)),
        )

        body.addView(
            Ui.switchRow(
                context, p, "Floating menu",
                if (host.isOverlay) "Turning this off removes the floating button" else "Show the floating button over other apps",
                cur.floatingEnabled,
            ) { host.onFloatingEnabledChanged(it) },
            Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(context, 8)),
        )

        body.addView(label("Gemini API key"), Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(context, 12)))
        body.addView(
            Ui.text(context, apiKeys.maskedKey() ?: "No key saved", 13f, p.textDim),
            Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(context, 4)),
        )
        body.addView(
            Ui.button(context, p, "Manage API key") { host.onOpenApiSettings() },
            Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(context, 8)),
        )
        scroll.scrollTo(0, 0)
    }

    private fun label(s: String): TextView = Ui.text(context, s, 14f, p.text, bold = true)
}
