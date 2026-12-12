package com.aisketch.drawing.overlay

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.aisketch.drawing.MainActivity
import com.aisketch.drawing.R
import com.aisketch.drawing.SketchApp
import com.aisketch.drawing.draw.DrawingCanvasView
import com.aisketch.drawing.draw.DrawingController
import com.aisketch.drawing.draw.DrawingUiState
import com.aisketch.drawing.permissions.PermissionManager
import com.aisketch.drawing.ui.Ui
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service that owns three overlay windows (needs "Display over other apps"):
 *
 *  1. the white drawing page (full screen, bottom),
 *  2. the draggable round bubble that snaps to the left/right screen edge,
 *  3. the compact control panel (top), which closes when the user taps outside it.
 *
 * The windows are only ever the app's own; nothing on screen is read. The service can be hidden
 * (windows removed, drawing paused) or stopped from the panel and from the notification.
 */
class FloatingOverlayService : Service(), MenuHost {

    companion object {
        private const val ACTION_START = "com.aisketch.drawing.action.START"
        private const val ACTION_STOP = "com.aisketch.drawing.action.STOP"
        private const val ACTION_TOGGLE = "com.aisketch.drawing.action.TOGGLE"
        private const val CHANNEL_ID = "overlay"
        private const val NOTIFICATION_ID = 1001

        private val _running = MutableStateFlow(false)

        /** True while the service is alive; MainActivity shows it. */
        val running: StateFlow<Boolean> = _running.asStateFlow()

        private val _lastError = MutableStateFlow<String?>(null)

        /** Why the last start failed (e.g. permission revoked), or null. */
        val lastError: StateFlow<String?> = _lastError.asStateFlow()

        fun clearError() {
            _lastError.value = null
        }

        /** Starts the floating menu. Returns false (and records a message) if Android refused. */
        fun start(context: Context): Boolean {
            if (!PermissionManager.canDrawOverlays(context)) {
                _lastError.value = "Allow \"Display over other apps\" first."
                return false
            }
            return try {
                _lastError.value = null
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, FloatingOverlayService::class.java).setAction(ACTION_START),
                )
                true
            } catch (e: Exception) {
                _lastError.value = "Android did not allow the floating menu to start (${e.javaClass.simpleName})."
                false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingOverlayService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectors: Job? = null

    private lateinit var wm: WindowManager
    private lateinit var uiContext: Context
    private lateinit var controller: DrawingController

    private var pageView: FrameLayout? = null
    private var canvasView: DrawingCanvasView? = null
    private var bubbleView: BubbleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panelView: FloatingMenuView? = null

    private var hidden = false
    private var pageWanted = false
    private var panelOpen = false
    private var lastOutsideCloseAt = 0L
    private var snapAnimator: ValueAnimator? = null

    private val settings get() = (application as SketchApp).container.settings
    private val apiKeys get() = (application as SketchApp).container.apiKeys
    private val images get() = (application as SketchApp).container.imageManager

    // ------------------------------------------------------------------------ lifecycle

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        uiContext = ContextThemeWrapper(this, R.style.Theme_AiSketch)
        controller = (application as SketchApp).container.controller

        createChannel()
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // IllegalStateException / SecurityException: Android refused foreground status.
            _lastError.value = "Android did not allow the floating menu to run in the foreground."
            stopSelf()
            return
        }

        if (!PermissionManager.canDrawOverlays(this)) {
            _lastError.value = "The \"Display over other apps\" permission is missing."
            stopSelf()
            return
        }

        _running.value = true
        _lastError.value = null
        if (!addBubble()) {
            stopSelf()
            return
        }

        collectors = scope.launch {
            launch {
                controller.state.map { it.pageVisible }.distinctUntilChanged().collect { visible ->
                    pageWanted = visible
                    applyWindows()
                }
            }
            launch {
                controller.state.collect { bubbleView?.update(it) }
            }
            launch {
                // Turning "Floating menu" off in any settings screen stops the service.
                settings.state.map { it.floatingEnabled }.distinctUntilChanged().collect { on ->
                    if (!on) stopSelf()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_TOGGLE -> {
                hidden = !hidden
                applyWindows()
            }
            else -> if (hidden) {
                hidden = false
                applyWindows()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        collectors?.cancel()
        scope.cancel()
        snapAnimator?.cancel()
        removeView(panelView)
        removeView(bubbleView)
        removeView(pageView)
        panelView = null
        bubbleView = null
        pageView = null
        canvasView = null
        if (this::controller.isInitialized) controller.setPageVisible(false)
        _running.value = false
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotation or light/dark change: rebuild the panel, keep the bubble on screen.
        if (panelOpen) {
            closePanel()
            openPanel()
        }
        bubbleParams?.let { p ->
            val (w, h) = screenSize()
            val size = bubbleSizePx()
            p.x = if (settings.bubbleOnRight) w - size else 0
            p.y = p.y.coerceIn(0, maxOf(0, h - size))
            updateLayout(bubbleView, p)
        }
    }

    // ------------------------------------------------------------------------ notification

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.channel_overlay), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            },
        )
    }

    private fun servicePending(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code,
        Intent(this, FloatingOverlayService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_pencil)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.notif_action_toggle), servicePending(ACTION_TOGGLE, 1))
            .addAction(0, getString(R.string.notif_action_stop), servicePending(ACTION_STOP, 2))
            .build()
    }

    // ------------------------------------------------------------------------ geometry

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            @Suppress("DEPRECATION")
            val d = wm.defaultDisplay
            val m = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            d.getRealMetrics(m)
            m.widthPixels to m.heightPixels
        }
    }

    private fun bubbleSizePx(): Int = Ui.dp(uiContext, 56)

    private fun overlayParams(w: Int, h: Int, flags: Int, format: Int = PixelFormat.TRANSLUCENT) =
        WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            format,
        )

    // ------------------------------------------------------------------------ windows

    private fun updateLayout(v: View?, p: WindowManager.LayoutParams) {
        if (v == null || !v.isAttachedToWindow) return
        try {
            wm.updateViewLayout(v, p)
        } catch (e: IllegalArgumentException) {
            // view already removed
        }
    }

    private fun removeView(v: View?) {
        if (v == null || !v.isAttachedToWindow) return
        try {
            wm.removeViewImmediate(v)
        } catch (e: IllegalArgumentException) {
            // already removed
        }
    }

    private fun safeAdd(v: View, p: WindowManager.LayoutParams): Boolean = try {
        wm.addView(v, p)
        true
    } catch (e: Exception) {
        // BadTokenException / SecurityException: the permission was revoked while running.
        _lastError.value = "Android refused to show the overlay. Check \"Display over other apps\"."
        false
    }

    /** Adds/removes windows so that their stacking order is always page < bubble < panel. */
    private fun applyWindows() {
        removeView(panelView)
        removeView(bubbleView)
        removeView(pageView)
        pageView = null
        canvasView = null

        if (hidden) {
            // Everything is removed; the drawing keeps its state and resumes when shown again.
            return
        }
        if (pageWanted) {
            if (!addPage()) pageWanted = false
        }
        if (!addBubble()) {
            stopSelf()
            return
        }
        if (panelOpen) {
            if (!addPanel()) panelOpen = false
        }
    }

    private fun addPage(): Boolean {
        val container = FrameLayout(uiContext).apply { setBackgroundColor(Color.WHITE) }
        val canvas = DrawingCanvasView(uiContext, controller)
        container.addView(canvas, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
        val p = overlayParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.OPAQUE,
        )
        p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        p.gravity = Gravity.TOP or Gravity.START
        if (!safeAdd(container, p)) return false
        pageView = container
        canvasView = canvas
        return true
    }

    private fun addBubble(): Boolean {
        val size = bubbleSizePx()
        val (w, h) = screenSize()
        val view = BubbleView(uiContext)
        val p = overlayParams(
            size, size,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        )
        p.gravity = Gravity.TOP or Gravity.START
        val right = settings.bubbleOnRight
        p.x = if (right) w - size else 0
        val savedY = settings.bubbleY
        p.y = (if (savedY >= 0) savedY else h / 3).coerceIn(0, maxOf(0, h - size))
        view.contentDescription = "AI Sketch floating menu button"
        view.setOnClickListener { onBubbleTap() }
        view.setOnTouchListener(BubbleTouch(p))
        view.update(controller.state.value)
        if (!safeAdd(view, p)) return false
        bubbleView = view
        bubbleParams = p
        return true
    }

    private fun addPanel(): Boolean {
        val (w, h) = screenSize()
        val bubble = bubbleSizePx()
        val margin = Ui.dp(uiContext, 8)
        val panelW = min(Ui.dp(uiContext, 340), w - bubble - 3 * margin)
        val view = FloatingMenuView(uiContext, controller, settings, apiKeys, this, maxHeightPx = (h * 0.8f).toInt())
        view.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                lastOutsideCloseAt = SystemClock.uptimeMillis()
                closePanel()
                true
            } else {
                false
            }
        }
        val p = overlayParams(
            panelW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
        )
        val onRight = settings.bubbleOnRight
        p.gravity = Gravity.CENTER_VERTICAL or (if (onRight) Gravity.END else Gravity.START)
        p.x = bubble + 2 * margin
        if (!safeAdd(view, p)) return false
        panelView = view
        return true
    }

    private fun openPanel() {
        if (panelOpen && panelView?.isAttachedToWindow == true) return
        panelOpen = true
        if (!addPanel()) panelOpen = false
    }

    private fun closePanel() {
        panelOpen = false
        removeView(panelView)
        panelView = null
    }

    private fun onBubbleTap() {
        // A tap on the bubble also counts as an "outside" touch for the panel, which has already
        // closed it; treat that tap as the closing gesture instead of reopening immediately.
        if (SystemClock.uptimeMillis() - lastOutsideCloseAt < 400L) return
        if (panelOpen) closePanel() else openPanel()
    }

    // ------------------------------------------------------------------------ bubble drag + snap

    private inner class BubbleTouch(private val p: WindowManager.LayoutParams) : View.OnTouchListener {
        private val slop = ViewConfiguration.get(uiContext).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    downX = e.rawX
                    downY = e.rawY
                    startX = p.x
                    startY = p.y
                    moved = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && hypot(dx, dy) > slop) moved = true
                    if (moved) {
                        val (w, h) = screenSize()
                        val size = bubbleSizePx()
                        p.x = (startX + dx).toInt().coerceIn(0, maxOf(0, w - size))
                        p.y = (startY + dy).toInt().coerceIn(0, maxOf(0, h - size))
                        updateLayout(v, p)
                        if (panelOpen) closePanel()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) snapToEdge(v) else v.performClick()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (moved) snapToEdge(v)
                    return true
                }
            }
            return false
        }

        private fun snapToEdge(v: View) {
            val (w, _) = screenSize()
            val size = bubbleSizePx()
            val toRight = p.x + size / 2 > w / 2
            val target = if (toRight) w - size else 0
            settings.bubbleOnRight = toRight
            settings.bubbleY = p.y
            snapAnimator?.cancel()
            snapAnimator = ValueAnimator.ofInt(p.x, target).apply {
                duration = 180
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    p.x = it.animatedValue as Int
                    updateLayout(v, p)
                }
                start()
            }
        }
    }

    /** Round pencil button with a progress ring while a drawing runs. */
    private class BubbleView(context: Context) : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3D4BC4.toInt() }
        private val ringBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0x55FFFFFF
        }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = Color.WHITE
        }
        private val oval = RectF()
        private val icon = ResourcesCompat.getDrawable(context.resources, R.drawable.ic_pencil, context.theme)?.mutate()
        private var progress = 0f
        private var showRing = false
        private var paused = false

        init {
            alpha = 0.94f
            elevation = Ui.dp(context, 6).toFloat()
            isClickable = true
        }

        fun update(s: DrawingUiState) {
            val ringNow = s.isDrawing
            if (ringNow != showRing || (ringNow && abs(progress - s.progress) > 0.005f) || paused != s.paused) {
                showRing = ringNow
                progress = s.progress
                paused = s.paused
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawCircle(w / 2, h / 2, min(w, h) / 2, fill)
            val stroke = Ui.dp(context, 3).toFloat()
            ringBg.strokeWidth = stroke
            ring.strokeWidth = stroke
            val inset = stroke * 1.2f
            oval.set(inset, inset, w - inset, h - inset)
            if (showRing) {
                canvas.drawArc(oval, 0f, 360f, false, ringBg)
                canvas.drawArc(oval, -90f, 360f * progress.coerceIn(0f, 1f), false, ring)
            }
            val ic = icon ?: return
            val s = (min(w, h) * 0.46f).toInt()
            val l = ((w - s) / 2).toInt()
            val t = ((h - s) / 2).toInt()
            ic.setBounds(l, t, l + s, t + s)
            ic.alpha = if (paused) 150 else 255
            ic.draw(canvas)
        }
    }

    // ------------------------------------------------------------------------ MenuHost

    override val isOverlay: Boolean = true

    override fun onUpload() {
        closePanel()
        try {
            startActivity(images.pickerIntent())
        } catch (e: Exception) {
            // Background activity start was refused; the Upload button inside the app always works.
            _lastError.value = "Android blocked opening the photo picker from the overlay. Open AI Sketch and use its own drawing page."
        }
    }

    override fun onTogglePage() {
        controller.setPageVisible(!controller.state.value.pageVisible)
    }

    override fun onClosePanel() = closePanel()

    override fun onHideMenu() {
        closePanel()
        hidden = true
        applyWindows()
    }

    override fun onStopMenu() {
        stopSelf()
    }

    override fun onFloatingEnabledChanged(enabled: Boolean) {
        settings.setFloatingEnabled(enabled)
    }

    override fun onOpenApiSettings() {
        closePanel()
        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra(MainActivity.EXTRA_MANAGE_KEY, true),
            )
        } catch (e: Exception) {
            _lastError.value = "Open the AI Sketch app to manage the API key."
        }
    }
}
