package com.aisketch.drawing

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.aisketch.drawing.ai.KeyValidation
import com.aisketch.drawing.engine.DrawingSpeed
import com.aisketch.drawing.engine.QualityLevel
import com.aisketch.drawing.overlay.FloatingOverlayService
import com.aisketch.drawing.permissions.PermissionManager
import com.aisketch.drawing.security.ApiKeyManager
import com.aisketch.drawing.security.SecureStorageException
import com.aisketch.drawing.ui.ButtonKind
import com.aisketch.drawing.ui.Palette
import com.aisketch.drawing.ui.Ui
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Entry screen. Until a Gemini API key has been validated only the key setup screen is shown
 * (the rest of the interface stays locked). Afterwards it is the home screen: key management,
 * permissions, floating menu control and settings.
 */
class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_MANAGE_KEY = "com.aisketch.drawing.extra.MANAGE_KEY"
        private const val KEY_URL = "https://aistudio.google.com/apikey"
    }

    private val container get() = (application as SketchApp).container
    private val settings get() = container.settings
    private val apiKeys get() = container.apiKeys

    private lateinit var p: Palette
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout

    private var replaceMode = false
    private var showKey = false
    private var notificationAsked = false
    private var pendingStartAfterOverlay = false
    private var validating: Job? = null

    // Widgets of the setup screen (null while the home screen is showing).
    private var keyField: EditText? = null
    private var messageView: TextView? = null
    private var progress: ProgressBar? = null
    private var btnConnect: TextView? = null
    private var btnTest: TextView? = null
    private var lastMessage: Pair<String, Int>? = null

    private var startAfterNotification = false

    private val notificationRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Whatever the answer, the service works; the notification just may not be visible.
            if (startAfterNotification) {
                startAfterNotification = false
                FloatingOverlayService.start(this)
            }
            render()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        p = Ui.palette(this)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = Ui.dp(this@MainActivity, 18)
            setPadding(pad, pad, pad, pad + Ui.dp(this@MainActivity, 16))
        }
        scroll = ScrollView(this).apply {
            setBackgroundColor(p.bg)
            isFillViewport = true
            addView(content, Ui.lp(Ui.MATCH, Ui.WRAP))
        }
        setContentView(scroll)
        Ui.applySystemBars(this, scroll, p)

        if (intent?.getBooleanExtra(EXTRA_MANAGE_KEY, false) == true) replaceMode = true

        // A key that was validated earlier but can no longer be decrypted locks the UI again.
        if (settings.current.apiValidated && !apiKeys.hasKey()) settings.setApiValidated(false)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    settings.state,
                    FloatingOverlayService.running,
                    FloatingOverlayService.lastError,
                ) { _, _, _ -> }.collect { render() }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Light/dark switched while the screen is open: rebuild with the new palette.
        p = Ui.palette(this)
        scroll.setBackgroundColor(p.bg)
        Ui.applySystemBars(this, scroll, p)
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_MANAGE_KEY, false)) {
            replaceMode = true
            render()
        }
    }

    override fun onResume() {
        super.onResume()
        if (pendingStartAfterOverlay && PermissionManager.canDrawOverlays(this)) {
            pendingStartAfterOverlay = false
            startMenu()
        }
        render()
    }

    override fun onDestroy() {
        validating?.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------------ rendering

    private fun unlocked(): Boolean = settings.current.apiValidated && apiKeys.hasKey()

    private fun render() {
        // Keep what the user has typed across re-renders (the key never leaves this field).
        val typed = keyField?.text?.toString().orEmpty()
        content.removeAllViews()
        keyField = null
        messageView = null
        progress = null
        btnConnect = null
        btnTest = null

        val setup = !unlocked() || replaceMode
        if (setup) {
            // Keep the key out of screenshots and the recent-apps thumbnail while it is being typed.
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            buildSetup(typed)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            buildHome()
        }
    }

    private fun heading(text: String, sub: String?) {
        content.addView(Ui.text(this, text, 26f, p.text, bold = true), Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(this, 8)))
        if (sub != null) {
            content.addView(Ui.text(this, sub, 14f, p.textDim), Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(this, 6), b = Ui.dp(this, 14)))
        }
    }

    private fun section(titleText: String): LinearLayout {
        val card = Ui.card(this, p)
        card.addView(Ui.text(this, titleText, 16f, p.text, bold = true))
        content.addView(card, Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(this, 12)))
        return card
    }

    private fun LinearLayout.body(text: String, color: Int = p.textDim, sizeSp: Float = 13f): TextView {
        val tv = Ui.text(this@MainActivity, text, sizeSp, color)
        tv.setLineSpacing(0f, 1.1f)
        addView(tv, Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(this@MainActivity, 8)))
        return tv
    }

    private fun LinearLayout.action(label: String, kind: ButtonKind = ButtonKind.TONAL, onClick: () -> Unit): TextView {
        val b = Ui.button(this@MainActivity, p, label, kind, onClick)
        addView(b, Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(this@MainActivity, 10)))
        return b
    }

    // ------------------------------------------------------------------------ setup screen

    private fun buildSetup(typed: String) {
        heading(
            if (replaceMode) "Replace API key" else "Connect Gemini",
            "AI Sketch asks Google's Gemini to look at your photo (subject, outline, where the detail is) " +
                "before it draws. Paste a Gemini API key to unlock the app.",
        )

        val card = section("Gemini API key")
        card.body("Create a key in Google AI Studio, then paste it here. Keep it private.")
        card.action("Get a key (Google AI Studio)", ButtonKind.TEXT) { openUrl(KEY_URL) }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val field = EditText(this).apply {
            hint = "Paste API key"
            setHintTextColor(p.textDim)
            setTextColor(p.text)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            background = Ui.rounded(p.cardAlt, Ui.dp(this@MainActivity, 12).toFloat())
            setPadding(Ui.dp(this@MainActivity, 14), Ui.dp(this@MainActivity, 12), Ui.dp(this@MainActivity, 14), Ui.dp(this@MainActivity, 12))
            setText(typed)
            applyKeyVisibility(this)
        }
        keyField = field
        row.addView(field, Ui.lp(0, Ui.WRAP, 1f))
        val toggle = Ui.button(this, p, if (showKey) "Hide" else "Show", ButtonKind.TEXT) {}
        toggle.setOnClickListener {
            showKey = !showKey
            toggle.text = if (showKey) "Hide" else "Show"
            applyKeyVisibility(field)
        }
        toggle.contentDescription = "Show or hide the API key"
        row.addView(toggle, Ui.lp(Ui.WRAP, Ui.WRAP, l = Ui.dp(this, 6)))
        card.addView(row, Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(this, 12)))

        progress = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        card.addView(progress, Ui.lp(Ui.dp(this, 28), Ui.dp(this, 28), t = Ui.dp(this, 12)))
        messageView = Ui.text(this, "", 13f, p.textDim).also {
            it.visibility = View.GONE
            card.addView(it, Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(this, 10)))
        }

        btnConnect = card.action("Connect and Save", ButtonKind.PRIMARY) { validate(save = true) }
        btnTest = card.action("Test API Connection") { validate(save = false) }
        if (replaceMode) {
            card.action("Cancel", ButtonKind.TEXT) {
                replaceMode = false
                lastMessage = null
                render()
            }
        }
        lastMessage?.let { (text, color) -> showMessage(text, color) }
        if (validating?.isActive == true) setBusy(true)

        val sec = section("How your key is protected")
        sec.body(
            "• It is encrypted with a key that lives in the Android Keystore (hardware-backed where the phone supports it) " +
                "and is stored only on this device.\n" +
                "• It is never written to logs, never part of the app's code, and is sent only to Google's Gemini API " +
                "over HTTPS, in a request header.\n" +
                "• You can replace or delete it any time from the home screen.",
        )
        val lim = section("Limits of calling Gemini directly from the phone")
        lim.body(
            "A key that is used on a device can, in principle, be extracted from a rooted or compromised phone, " +
                "and anyone holding your unlocked phone can use the app. To limit the damage, create a key with a " +
                "small quota (and restrict it in Google Cloud if you can). A published app should call Gemini through " +
                "its own server instead, so no key ships to users.",
        )
    }

    private fun applyKeyVisibility(field: EditText) {
        val sel = field.selectionEnd
        field.inputType = InputType.TYPE_CLASS_TEXT or
            if (showKey) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD
        field.setSelection(if (sel in 0..field.text.length) sel else field.text.length)
    }

    private fun showMessage(text: String, color: Int) {
        lastMessage = text to color
        messageView?.let {
            it.text = text
            it.setTextColor(color)
            it.visibility = View.VISIBLE
        }
    }

    private fun setBusy(busy: Boolean) {
        progress?.visibility = if (busy) View.VISIBLE else View.GONE
        btnConnect?.let { Ui.setEnabledLook(it, !busy) }
        btnTest?.let { Ui.setEnabledLook(it, !busy) }
        keyField?.isEnabled = !busy
    }

    /** [save] = true: "Connect and Save"; false: "Test API Connection" (never stores anything). */
    private fun validate(save: Boolean) {
        if (validating?.isActive == true) return
        val typed = ApiKeyManager.normalize(keyField?.text?.toString().orEmpty())
        val key = when {
            typed.isNotEmpty() -> typed
            !save -> apiKeys.getKey().orEmpty()
            else -> ""
        }
        if (key.isEmpty()) {
            showMessage("Enter your Gemini API key first.", p.danger)
            return
        }
        if (!ApiKeyManager.looksPlausible(key)) {
            showMessage("That does not look like a Gemini API key. Copy it again from Google AI Studio.", p.danger)
            return
        }
        lastMessage = null
        messageView?.visibility = View.GONE
        setBusy(true)
        validating = lifecycleScope.launch {
            val result = container.gemini.validateKey(key, settings.current.model)
            when (result) {
                is KeyValidation.Invalid -> {
                    showMessage(result.error.userMessage, p.danger)
                    setBusy(false)
                }
                is KeyValidation.Valid -> {
                    if (!save) {
                        val extra = result.warning?.let { " $it" }.orEmpty()
                        showMessage("Connection successful. Model: ${result.model}.$extra", p.success)
                        setBusy(false)
                    } else {
                        try {
                            apiKeys.saveKey(key)
                            settings.setApiValidated(true, result.model)
                            keyField?.setText("")
                            lastMessage = null
                            replaceMode = false
                            render()
                            if (settings.current.floatingEnabled && PermissionManager.canDrawOverlays(this@MainActivity)) {
                                startMenu()
                            }
                        } catch (e: SecureStorageException) {
                            showMessage(
                                "The key is valid, but this phone could not store it securely, so it was not saved.",
                                p.danger,
                            )
                            setBusy(false)
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------ home screen

    private fun buildHome() {
        heading("AI Sketch", "Turn a photo into a pencil sketch that draws itself.")

        // --- Gemini key
        val key = section("Gemini API key")
        key.body(
            (apiKeys.maskedKey() ?: "No key") + "  ·  validated" +
                (settings.current.model?.let { "  ·  $it" } ?: ""),
            color = p.text,
        )
        key.action("Replace key") {
            replaceMode = true
            lastMessage = null
            render()
        }
        key.action("Delete key", ButtonKind.DANGER) { confirmDeleteKey() }

        // --- Floating menu
        val running = FloatingOverlayService.running.value
        val menu = section("Floating menu")
        menu.body(if (running) "Running: use the pencil button over any app." else "Not running.", color = p.text)
        FloatingOverlayService.lastError.value?.let { menu.body(it, color = p.danger) }
        if (running) {
            menu.action("Stop floating menu", ButtonKind.TONAL) {
                FloatingOverlayService.stop(this)
            }
        } else {
            menu.action("Start floating menu", ButtonKind.PRIMARY) { startMenu() }
        }
        menu.action("Open drawing page in app") {
            startActivity(Intent(this, DrawingActivity::class.java))
        }

        // --- Permissions
        val perms = section("Permissions")
        perms.body("Only what is needed, and each one is explained before Android asks.")
        val overlayOk = PermissionManager.canDrawOverlays(this)
        perms.body("${PermissionManager.OVERLAY_TITLE}: " + if (overlayOk) "allowed" else "not allowed", color = p.text)
        if (!overlayOk) perms.action("Allow display over other apps") { explainOverlay(startAfter = false) }
        val notifOk = PermissionManager.notificationsEnabled(this)
        perms.body("${PermissionManager.NOTIFICATION_TITLE}: " + if (notifOk) "allowed" else "not allowed", color = p.text)
        if (!notifOk) perms.action("Allow notifications") { explainNotification(startAfter = false) }
        perms.body("Internet: granted at install (needed to reach Gemini). No storage, camera or accessibility permission is used.")

        // --- Settings
        val s = settings.current
        val set = section("Drawing settings")
        set.addView(
            Ui.switchRow(
                this, p, "Automatic Sketch Cleanup",
                "Fades the temporary guide lines near the end",
                s.autoCleanup,
            ) { settings.setAutoCleanup(it) },
            Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(this, 8)),
        )
        set.body("Drawing speed", color = p.text, sizeSp = 14f)
        val speeds = DrawingSpeed.values()
        set.addView(
            Ui.segmented(this, p, listOf("Slow", "Medium", "Fast"), s.speed.ordinal) { settings.setSpeed(speeds[it]) },
            Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(this, 6)),
        )
        set.body("Drawing quality", color = p.text, sizeSp = 14f)
        val levels = QualityLevel.values()
        set.addView(
            Ui.segmented(this, p, listOf("Low", "Medium", "High"), s.quality.ordinal) { settings.setQuality(levels[it]) },
            Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(this, 6)),
        )
        set.addView(
            Ui.switchRow(
                this, p, "Floating menu",
                "Show the pencil button over other apps",
                s.floatingEnabled,
            ) { on ->
                if (on) {
                    settings.setFloatingEnabled(true)
                    startMenu()
                } else {
                    settings.setFloatingEnabled(false)
                    FloatingOverlayService.stop(this)
                }
            },
            Ui.lp(Ui.MATCH, Ui.WRAP, t = Ui.dp(this, 12)),
        )

        // --- About
        val about = section("Good to know")
        about.body(
            "• Gemini sees a reduced copy of the photo you choose and replies with a short description " +
                "(subject, outline, where the detail is). The strokes themselves are computed on your phone.\n" +
                "• If Gemini cannot be reached or its answer is unusable, the drawing still works with local " +
                "edge detection and you are told so on the control panel.\n" +
                "• A key stored on a phone can never be as safe as one kept on a server; see the README.",
        )
    }

    private fun confirmDeleteKey() {
        AlertDialog.Builder(this)
            .setTitle("Delete API key?")
            .setMessage("The key is removed from this phone and the app is locked until you enter a key again. The floating menu will stop.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                apiKeys.deleteKey()
                settings.setApiValidated(false)
                FloatingOverlayService.stop(this)
                lastMessage = null
                replaceMode = false
                render()
            }
            .show()
    }

    // ------------------------------------------------------------------------ floating menu + permissions

    private fun startMenu() {
        settings.setFloatingEnabled(true)
        FloatingOverlayService.clearError()
        if (!PermissionManager.canDrawOverlays(this)) {
            explainOverlay(startAfter = true)
            return
        }
        if (PermissionManager.needsNotificationPermission(this) && !notificationAsked) {
            explainNotification(startAfter = true)
            return
        }
        FloatingOverlayService.start(this)
    }

    private fun explainOverlay(startAfter: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(PermissionManager.OVERLAY_TITLE)
            .setMessage(PermissionManager.OVERLAY_REASON)
            .setNegativeButton("Not now", null)
            .setPositiveButton("Open settings") { _, _ ->
                pendingStartAfterOverlay = startAfter
                try {
                    startActivity(PermissionManager.overlaySettingsIntent(this))
                } catch (e: ActivityNotFoundException) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            .show()
    }

    private fun explainNotification(startAfter: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(PermissionManager.NOTIFICATION_TITLE)
            .setMessage(PermissionManager.NOTIFICATION_REASON)
            .setNegativeButton("Not now") { _, _ -> if (startAfter) FloatingOverlayService.start(this) }
            .setPositiveButton("Continue") { _, _ ->
                if (PermissionManager.needsNotificationPermission(this) && !notificationAsked) {
                    notificationAsked = true
                    startAfterNotification = startAfter
                    notificationRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    openNotificationSettings()
                }
            }
            .show()
    }

    private fun openNotificationSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
            )
        } catch (e: ActivityNotFoundException) {
            // nothing sensible to open
        }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            showMessage("No browser found. Open $url manually.", p.danger)
        }
    }
}
