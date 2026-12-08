package com.chichinini.tvplayer.mcast

import com.chichinini.tvplayer.BuildConfig
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.PixelCopy
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors

/**
 * Player: registers with the CMS, keeps a local copy of the content and plays the scheduled
 * layouts (native images/videos and HTML widgets) from it, also when the network is down.
 */
class McastActivity : android.app.Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val syncThread = HandlerThread("mcast-sync").apply { start() }
    private val syncHandler = Handler(syncThread.looper)
    private val decodeExecutor = Executors.newSingleThreadExecutor()

    private lateinit var config: McastConfig
    private lateinit var library: McastLibrary
    private lateinit var sync: McastSync
    private lateinit var status: McastStatus
    private lateinit var xmr: McastXmr

    private lateinit var stage: FrameLayout
    private lateinit var root: FrameLayout
    private lateinit var layoutHost: FrameLayout
    private lateinit var overlayLayer: FrameLayout
    private lateinit var overlayHost: FrameLayout

    // Start-up logo (assets/logo.png), shown in the middle of the screen until content plays.
    private var splashHost: FrameLayout? = null
    private val splashStartMs = SystemClock.elapsedRealtime()
    private val hideSplashRunnable = Runnable {
        splashHost?.animate()?.alpha(0f)?.setDuration(600)?.withEndAction { splashHost?.visibility = View.GONE }?.start()
    }

    private enum class Overlay { NONE, BAR, STATUS, SETUP, PASSWORD }
    private var overlay = Overlay.NONE
    private var statusScreen: McastStatusScreen? = null

    @Volatile private var schedule: Schedule? = null
    private var currentLayoutId: Int? = null
    private var regionPlayers: List<RegionPlayer> = emptyList()
    private var started = false

    // "Overlay Layout" events: layouts drawn above the playing layout.
    private var overlayPlayers: List<RegionPlayer> = emptyList()
    private var shownOverlayIds: List<Int> = emptyList()
    private var shownOverlayVersion = -1
    private val overlayTick = object : Runnable {
        override fun run() {
            updateOverlays()
            main.postDelayed(this, 15_000)
        }
    }

    /** Bumped whenever a file or widget page changed on disk, so a playing layout is rebuilt to show it. */
    private val contentVersion = java.util.concurrent.atomic.AtomicInteger(0)
    private var shownVersion = 0

    private val advanceRunnable = Runnable { advance() }
    private val hideBar = Runnable { if (overlay == Overlay.BAR) closeOverlay() }
    private val refreshStatusScreen = object : Runnable {
        override fun run() {
            statusScreen?.refresh()
            if (statusScreen != null) main.postDelayed(this, 1_000)
        }
    }

    private val syncRunnable = object : Runnable {
        override fun run() {
            syncHandler.removeCallbacks(this)
            var delaySec = config.collectIntervalSec
            if (config.isConfigured) {
                // While waiting for authorisation, or after an error, look again soon.
                if (sync.run(syncListener) != McastSync.Outcome.OK) delaySec = RETRY_SECONDS
            }
            checkForUpdate()
            status.nextCheckMs = System.currentTimeMillis() + delaySec * 1000L
            syncHandler.postDelayed(this, delaySec * 1000L)
        }
    }

    private val updater by lazy { McastUpdater(this, config) }

    /** Looks for a newer player at most every 6 hours; only records it (installing is done in Settings). */
    private fun checkForUpdate() {
        if (System.currentTimeMillis() - updater.lastCheckMs < 6 * 3_600_000L) return
        try {
            updater.check()
        } catch (e: Exception) {
            updater.markChecked()
            Log.i(TAG, "update check: ${e.message}")
        }
    }

    private val syncListener = object : McastSync.Listener {
        override fun onStatus(message: String) {
            main.post { setStatus(message, sticky = currentLayoutId == null) }
        }

        override fun onSchedule(schedule: Schedule) {
            this@McastActivity.schedule = schedule
            main.post {
                if (currentLayoutId == null) advance()
                updateOverlays()
            }
        }

        override fun onContentChanged() {
            contentVersion.incrementAndGet()
            main.post {
                if (currentLayoutId == null) advance()
                updateOverlays()
            }
        }

        override fun onScreenShotRequested() {
            main.post { captureScreenShot() }
        }

        override fun onXmrSettings(address: String?, key: String?) {
            if (key.isNullOrBlank()) {
                xmr.stop("not available: the CMS gave no XMR key")
                return
            }
            // When the CMS has no WebSocket address configured, try the XMR port (8080) on the CMS host.
            val target = if (!address.isNullOrBlank()) address else defaultXmrAddress()
            if (target == null) xmr.stop("not available: no XMR address")
            else xmr.configure(target, key, config.hardwareKey)
        }
    }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        config = McastConfig(this)
        library = McastLibrary(this)
        status = McastStatus(this)
        sync = McastSync(config, library, status)
        xmr = McastXmr(status) { action, message -> handleXmr(action, message) }
        status.state = if (config.isConfigured) McastStatus.State.CONNECTING else McastStatus.State.NOT_CONFIGURED
        applyIntentExtras(intent)
        schedule = sync.loadSavedSchedule()

        // `stage` is the real screen; `root` holds everything we draw and is turned to match how the screen is mounted.
        stage = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        layoutHost = FrameLayout(this)
        root.addView(layoutHost, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlayLayer = FrameLayout(this)
        root.addView(overlayLayer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        buildSplash()
        overlayHost = FrameLayout(this)
        root.addView(overlayHost, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        stage.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(stage)
        applyOrientation()
        stage.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
            if (r - l != orr - ol || b - t != ob - ot) orientationChanged()
        }
        hideSystemBars()

        if (!config.isConfigured) showSetup()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent != null && applyIntentExtras(intent)) restartSyncLoop()
    }

    override fun onStart() {
        super.onStart()
        started = true
        advance()
        main.removeCallbacks(overlayTick)
        main.post(overlayTick)
        // Check the CMS right away every time the app comes to the front (also after first start).
        if (config.isConfigured) startSyncLoop()
    }

    override fun onStop() {
        started = false
        main.removeCallbacks(advanceRunnable)
        main.removeCallbacks(overlayTick)
        tearDownOverlays()
        tearDownLayout()
        super.onStop()
    }

    override fun onDestroy() {
        syncHandler.removeCallbacksAndMessages(null)
        xmr.stop()
        syncThread.quitSafely()
        decodeExecutor.shutdownNow()
        main.removeCallbacksAndMessages(null)
        tearDownOverlays()
        tearDownLayout()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun isBarKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_INFO -> true
        else -> false
    }

    /**
     * With the picture turned, Android would search the next focus in the panel's own directions, so Up on the
     * remote would move sideways. Search in the directions the viewer sees instead (inside `root`).
     */
    private fun moveFocusAsSeen(keyCode: Int): Boolean {
        val direction = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
            else -> return false
        }
        val focused = currentFocus
        // Left/Right inside a text field move its cursor; leave those to the field.
        if (focused is android.widget.EditText && (direction == View.FOCUS_LEFT || direction == View.FOCUS_RIGHT)) return false
        val next = if (focused != null) android.view.FocusFinder.getInstance().findNextFocus(root, focused, direction) else null
        if (next != null) {
            next.requestFocus(direction)
        } else if (direction == View.FOCUS_UP || direction == View.FOCUS_DOWN) {
            (overlayHost.getChildAt(0) as? android.widget.ScrollView)?.arrowScroll(direction)
        }
        return true
    }

    // Handled before any view (a playing WebView would otherwise swallow OK).
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (overlay != Overlay.NONE && config.orientation != 0 && moveFocusAsSeenIfDown(event)) return true
        if (overlay == Overlay.NONE && event.action == KeyEvent.ACTION_DOWN && isBarKey(event.keyCode)) {
            showActionBar()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun moveFocusAsSeenIfDown(event: KeyEvent): Boolean {
        val isDpad = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        if (!isDpad) return false
        // Act on key-down only, but swallow the matching key-up too.
        return if (event.action == KeyEvent.ACTION_DOWN) moveFocusAsSeen(event.keyCode) else true
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (overlay == Overlay.NONE && ev.action == MotionEvent.ACTION_UP) {
            showActionBar()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (overlay != Overlay.NONE) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
                closeOverlay()
                return true
            }
            if (overlay == Overlay.BAR) {
                main.removeCallbacks(hideBar)
                main.postDelayed(hideBar, BAR_SECONDS * 1000L)
            }
            return super.onKeyDown(keyCode, event)
        }
        return super.onKeyDown(keyCode, event)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
    }

    // ---------------------------------------------------------------- configuration

    /** `adb shell am start -n <pkg>/.mcast.McastActivity --es cms_url http://host --es cms_key KEY` */
    private fun applyIntentExtras(intent: Intent): Boolean {
        var changed = false
        intent.getStringExtra("cms_url")?.let { config.cmsUrl = it; changed = true }
        intent.getStringExtra("cms_key")?.let { config.cmsKey = it; changed = true }
        intent.getStringExtra("display_name")?.let { config.displayName = it; changed = true }
        // Giving the name as well is an explicit registration (installer scripts); otherwise use the Register button.
        if (changed && intent.hasExtra("display_name") && intent.hasExtra("cms_url") && intent.hasExtra("cms_key")) {
            config.isEnrolled = true
        }
        return changed
    }

    // ---------------------------------------------------------------- push actions from the CMS (XMR)

    /** Layout the CMS asked to show now ("Change Layout"), and until when (Long.MAX_VALUE = until reverted). */
    @Volatile private var forced: Pair<Int, Long>? = null

    /** Called on a network thread for every action the CMS pushes. */
    private fun defaultXmrAddress(): String? = try {
        val uri = java.net.URI(config.cmsUrl)
        val host = uri.host
        if (host.isNullOrBlank()) null else "${if (uri.scheme == "https") "wss" else "ws"}://$host:8080"
    } catch (e: Exception) {
        null
    }

    private fun commandName(action: String, message: org.json.JSONObject): String = when (action) {
        "collectNow" -> "Collect now"
        "purgeAll" -> "Purge all"
        "screenShot" -> "Request screen shot"
        "changeLayout" -> "Change layout ${message.optInt("layoutId", 0)}"
        "revertToSchedule" -> "Revert to schedule"
        "dataUpdate" -> "Data update"
        "commandAction" -> "Send command ${message.optString("commandCode")}"
        "triggerWebhook" -> "Trigger web hook ${message.optString("triggerCode")}"
        else -> action.ifBlank { "unknown" }
    }

    private fun purgeAllAndResync() {
        main.post {
            tearDownLayout()
            showSplash()
            syncHandler.post {
                sync.purgeAll()
                contentVersion.incrementAndGet()
                startSyncLoop()
            }
        }
    }

    /**
     * "Send Command" in the CMS: the command's code picks one of the player's own actions. The CMS accepts only
     * letters in a code, so create commands (Administration > Commands) with these and add them to the display
     * profile: restartapp, collectnow, purgeall, screenshot, reboot, landscape, portraitright, portraitleft,
     * landscapeflipped. Case, dashes and underscores do not matter.
     */
    private fun runCommand(rawCode: String) {
        val code = rawCode.lowercase().filter { it.isLetterOrDigit() }
        status.lastCommandOk = true
        when (code) {
            "restart", "restartapp" -> main.post { restartApp() }
            "collect", "collectnow" -> startSyncLoop()
            "purge", "purgeall", "clearcache" -> purgeAllAndResync()
            "screenshot" -> main.post { captureScreenShot() }
            "landscape", "orientation0" -> setOrientationFromCms(0)
            "portraitright", "orientation90" -> setOrientationFromCms(90)
            "landscapeflipped", "orientation180" -> setOrientationFromCms(180)
            "portraitleft", "orientation270" -> setOrientationFromCms(270)
            "reboot" -> Thread { tryReboot() }.start()
            else -> {
                status.lastCommandOk = false
                status.addError("Unknown command code '$rawCode'. Known: restartapp, collectnow, purgeall, screenshot, reboot, landscape, portraitright, portraitleft, landscapeflipped")
            }
        }
    }

    private fun setOrientationFromCms(degrees: Int) {
        main.post {
            config.orientation = degrees
            orientationChanged()
        }
    }

    /** Starts the screen again from scratch (the player stays the foreground app, so Android allows it). */
    private fun restartApp() {
        startActivity(Intent(this, McastActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    /** Only works on rooted devices; an ordinary app is not allowed to restart a TV. */
    private fun tryReboot() {
        val done = try {
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "reboot"))
            if (proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) proc.exitValue() == 0
            else { proc.destroy(); false }
        } catch (e: Exception) {
            false
        }
        if (!done) {
            status.lastCommandOk = false
            status.addError("Reboot is not allowed on this device (it needs root)")
        }
    }

    private fun handleXmr(action: String, message: org.json.JSONObject) {
        status.commandReceived(commandName(action, message))
        when (action) {
            "collectNow", "dataUpdate" -> startSyncLoop()
            "screenShot" -> main.post { captureScreenShot() }
            "purgeAll" -> purgeAllAndResync()
            "commandAction" -> runCommand(message.optString("commandCode"))
            "changeLayout" -> main.post {
                val layoutId = message.optInt("layoutId", 0)
                if (layoutId > 0) {
                    val seconds = message.optInt("duration", 0)
                    forced = layoutId to (if (seconds > 0) System.currentTimeMillis() + seconds * 1000L else Long.MAX_VALUE)
                    if (!isLayoutReady(layoutId)) startSyncLoop()
                    advance()
                }
            }
            "revertToSchedule" -> main.post {
                forced = null
                advance()
            }
            else -> {
                Log.w(TAG, "XMR action not supported: $action")
                status.addError("CMS action '$action' is not supported by this player")
            }
        }
    }

    // ---------------------------------------------------------------- screen orientation

    private fun isPortrait(): Boolean = config.orientation == 90 || config.orientation == 270

    private fun physicalSize(): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        val w = if (stage.width > 0) stage.width else metrics.widthPixels
        val h = if (stage.height > 0) stage.height else metrics.heightPixels
        return w to h
    }

    /** Size of the drawing area as the viewer sees it (width and height swap for a vertical mount). */
    private fun logicalSize(): Pair<Int, Int> {
        val (w, h) = physicalSize()
        return if (isPortrait()) h to w else w to h
    }

    /** The system keeps the TV landscape, so we turn our own content instead. */
    private fun applyOrientation() {
        val (w, h) = logicalSize()
        root.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        root.rotation = config.orientation.toFloat()
    }

    /** Rebuilds what is on screen after the orientation (or the screen size) changed. */
    private fun orientationChanged() {
        applyOrientation()
        contentVersion.incrementAndGet()
        if (currentLayoutId != null) advance()
        updateOverlays()
    }

    // ---------------------------------------------------------------- start-up logo

    private fun buildSplash() {
        val logo = Ui.logo(this) ?: return
        // White background: the logo has dark blue and grey parts that would vanish on black.
        val host = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }
        val image = ImageView(this).apply {
            setImageBitmap(logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        host.addView(image, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        // The logo takes at most half of the width and height of the (possibly turned) screen, in the centre.
        host.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val params = image.layoutParams
            val w = ((r - l) / 2).coerceAtLeast(1)
            val h = ((b - t) / 2).coerceAtLeast(1)
            if (params.width != w || params.height != h) {
                params.width = w
                params.height = h
                image.layoutParams = params
            }
        }
        root.addView(host, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        splashHost = host
    }

    private fun showSplash() {
        val host = splashHost ?: return
        main.removeCallbacks(hideSplashRunnable)
        host.animate().cancel()
        host.alpha = 1f
        host.visibility = View.VISIBLE
    }

    /** Fades the logo out, but not before it has been on screen for a short while. */
    private fun hideSplash() {
        if (splashHost == null) return
        main.removeCallbacks(hideSplashRunnable)
        val wait = SPLASH_MIN_MS - (SystemClock.elapsedRealtime() - splashStartMs)
        main.postDelayed(hideSplashRunnable, wait.coerceAtLeast(0L))
    }

    // ---------------------------------------------------------------- screenshot for the CMS

    private fun captureScreenShot() {
        val view = window.decorView
        val width = view.width
        val height = view.height
        if (width <= 0 || height <= 0) return
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PixelCopy.request(window, bitmap, { result ->
                if (result == PixelCopy.SUCCESS) sendScreenShot(bitmap)
                else Log.w(TAG, "screenshot failed (PixelCopy $result)")
            }, main)
        } else {
            view.draw(Canvas(bitmap))
            sendScreenShot(bitmap)
        }
    }

    private fun sendScreenShot(full: Bitmap) {
        decodeExecutor.execute {
            try {
                // Undo the turn for a vertically mounted screen so the picture is upright.
                val degrees = config.orientation
                val upright = if (degrees == 0) full else Bitmap.createBitmap(
                    full, 0, 0, full.width, full.height,
                    Matrix().apply { postRotate(((360 - degrees) % 360).toFloat()) }, true
                )
                val targetWidth = minOf(upright.width, 960)
                val targetHeight = upright.height * targetWidth / upright.width
                val small = Bitmap.createScaledBitmap(upright, targetWidth, targetHeight, true)
                val out = ByteArrayOutputStream()
                small.compress(Bitmap.CompressFormat.PNG, 100, out)
                val bytes = out.toByteArray()
                syncHandler.post { sync.submitScreenShot(bytes) }
            } catch (e: Exception) {
                Log.w(TAG, "screenshot encode failed: ${e.message}")
            }
        }
    }

    // ---------------------------------------------------------------- overlays (bar, status, setup)

    private fun closeOverlay() {
        main.removeCallbacks(hideBar)
        main.removeCallbacks(refreshStatusScreen)
        statusScreen = null
        overlay = Overlay.NONE
        overlayHost.removeAllViews()
        hideSystemBars()
    }

    /** MENU / OK on the remote: bar with STATUS, SETTINGS and HIDE over the playing content. */
    private fun showActionBar() {
        closeOverlay()
        val bar = McastActionBar(
            this,
            onHide = { closeOverlay() },
            onStatus = { showStatusScreen() },
            onSettings = { requestSettings() }
        )
        overlayHost.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        overlay = Overlay.BAR
        bar.firstButton.requestFocus()
        main.postDelayed(hideBar, BAR_SECONDS * 1000L)
    }

    private fun showStatusScreen() {
        closeOverlay()
        val screen = McastStatusScreen(
            this, config, status, library,
            onCheckNow = { startSyncLoop() },
            onSettings = { requestSettings() },
            onClose = { closeOverlay() }
        )
        overlayHost.addView(screen, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        statusScreen = screen
        overlay = Overlay.STATUS
        screen.firstButton.requestFocus()
        main.postDelayed(refreshStatusScreen, 1_000)
    }

    /** Settings from the bar/status: asks for the password once the display is registered. */
    private fun requestSettings() {
        val password = BuildConfig.SETTINGS_PASSWORD
        if (!config.isConfigured || password.isBlank()) {
            showSetup()
            return
        }
        closeOverlay()
        val screen = McastPasswordScreen(this, password, onOk = { showSetup() }, onClose = { closeOverlay() })
        overlayHost.addView(screen, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = Overlay.PASSWORD
        screen.field.requestFocus()
    }

    private fun showSetup() {
        closeOverlay()
        val screen = McastSetupScreen(
            this, config,
            onConnect = { name, url, key, report -> verifyConnection(name, url, key, report) },
            onOrientationChanged = { orientationChanged() },
            onClose = { closeOverlay() }
        )
        overlayHost.addView(screen, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = Overlay.SETUP
        screen.firstField.requestFocus()
    }

    /** Saves the entered details, checks that the CMS answers, then starts the normal sync loop. */
    private fun verifyConnection(name: String, url: String, key: String, report: (String, Boolean) -> Unit) {
        config.displayName = name
        config.cmsUrl = url
        config.cmsKey = key
        syncHandler.post {
            try {
                val settings = McastParsers.parseDisplaySettings(XmdsClient(config).registerDisplay())
                val message = if (settings.code == "READY") {
                    "Connected. This display is authorised."
                } else {
                    "Connected. This display now waits for authorisation in the CMS (Displays > Authorise)."
                }
                config.isEnrolled = true
                main.post {
                    report(message, true)
                    if (status.state == McastStatus.State.NOT_CONFIGURED) status.state = McastStatus.State.CONNECTING
                    main.postDelayed({ if (overlay == Overlay.SETUP) closeOverlay() }, 2_500)
                    startSyncLoop()
                }
            } catch (e: Exception) {
                Log.w(TAG, "connection test failed: ${e.message}")
                main.post { report("Cannot connect: ${e.message}", false) }
            }
        }
    }

    private fun startSyncLoop() {
        syncHandler.removeCallbacks(syncRunnable)
        syncHandler.post(syncRunnable)
    }

    private fun restartSyncLoop() {
        if (config.isConfigured) startSyncLoop()
    }

    /** Messages go to the log and the STATUS screen only; nothing is written over the picture. */
    private fun setStatus(text: String, @Suppress("UNUSED_PARAMETER") sticky: Boolean) {
        Log.i(TAG, text)
    }

    // ---------------------------------------------------------------- choosing what to play

    private fun isLayoutReady(layoutId: Int): Boolean {
        val xlf = library.file("$layoutId.xlf")
        if (!xlf.isFile) return false
        val layout = try {
            McastParsers.parseLayout(xlf.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            return false
        }
        var needsHtml = false
        for (region in layout.regions) {
            for (media in region.media) {
                if (media.render == "html") {
                    needsHtml = true
                    if (!library.file(McastSync.resourceFileName(layoutId.toString(), region.id, media.id)).isFile) return false
                    // PDF pages read their document from the library.
                    if (media.type == "pdf") {
                        val uri = media.options["uri"]
                        if (!uri.isNullOrBlank() && !library.file(uri).isFile) return false
                    }
                } else if (media.type != "webpage") {
                    val uri = media.options["uri"]
                    if (!uri.isNullOrBlank() && !library.file(uri).isFile) return false
                }
            }
        }
        if (needsHtml && !(library.file("bundle.min.js").isFile && library.file("fonts.css").isFile)) return false
        return true
    }

    /** Layout to show next and for how long, or null when nothing can be played yet. */
    private fun chooseNext(): Pair<Int, Int>? {
        val current = schedule ?: return null
        val now = System.currentTimeMillis()
        forced?.let { (forcedId, until) ->
            if (now < until && isLayoutReady(forcedId)) {
                val remaining = if (until == Long.MAX_VALUE) 60 else ((until - now) / 1000).toInt().coerceAtLeast(3)
                return forcedId to remaining
            }
            if (now >= until) forced = null
        }
        val active = current.layouts.filter { now in it.fromMillis..it.toMillis }
        val topPriority = active.maxOfOrNull { it.priority }
        val candidates = active.filter { it.priority == topPriority }
            .distinctBy { it.layoutId }
            .filter { isLayoutReady(it.layoutId) }
        if (candidates.isNotEmpty()) {
            val index = candidates.indexOfFirst { it.layoutId == currentLayoutId }
            val next = candidates[(index + 1) % candidates.size]
            return next.layoutId to next.durationSec
        }
        val defaultId = current.defaultLayoutId
        if (defaultId != null && isLayoutReady(defaultId)) return defaultId to current.defaultDurationSec
        return null
    }

    private fun advance() {
        main.removeCallbacks(advanceRunnable)
        if (!started) return
        val next = chooseNext()
        if (next == null) {
            if (currentLayoutId != null) tearDownLayout()
            showSplash()
            setStatus(
                if (config.isConfigured) "Nothing to play yet; waiting for content from the CMS..."
                else "Register this display: press MENU, then SETTINGS",
                sticky = true
            )
            main.postDelayed(advanceRunnable, 10_000)
            return
        }
        val (layoutId, seconds) = next
        if (layoutId != currentLayoutId || regionPlayers.isEmpty() || shownVersion != contentVersion.get()) {
            tearDownLayout()
            showLayout(layoutId)
        }
        // A single scheduled layout keeps looping inside its regions without being rebuilt.
        main.postDelayed(advanceRunnable, seconds.coerceAtLeast(3) * 1000L)
    }

    // ---------------------------------------------------------------- overlay layouts

    private fun tearDownOverlays() {
        overlayPlayers.forEach { it.stop() }
        overlayPlayers = emptyList()
        shownOverlayIds = emptyList()
        overlayLayer.removeAllViews()
    }

    /** Shows the scheduled "Overlay Layout" events that are active now and have all their files; removes the rest. */
    private fun updateOverlays() {
        if (!started) return
        val current = schedule
        val now = System.currentTimeMillis()
        val wanted = if (current == null) emptyList() else current.overlays
            .filter { now in it.fromMillis..it.toMillis }
            .sortedBy { it.priority }
            .map { it.layoutId }
            .distinct()
            .filter { isLayoutReady(it) }
        if (wanted == shownOverlayIds && shownOverlayVersion == contentVersion.get()) return
        tearDownOverlays()
        shownOverlayVersion = contentVersion.get()
        shownOverlayIds = wanted
        val (screenW, screenH) = logicalSize()
        val players = ArrayList<RegionPlayer>()
        for (layoutId in wanted) {
            val layout = try {
                McastParsers.parseLayout(library.file("$layoutId.xlf").readText(Charsets.UTF_8))
            } catch (e: Exception) {
                Log.e(TAG, "overlay layout $layoutId unreadable", e)
                continue
            }
            val scale = minOf(screenW.toFloat() / layout.width, screenH.toFloat() / layout.height)
            val offsetX = ((screenW - layout.width * scale) / 2f).toInt()
            val offsetY = ((screenH - layout.height * scale) / 2f).toInt()
            for (region in layout.regions) {
                if (region.media.isEmpty()) continue
                val container = FrameLayout(this)
                container.clipChildren = true
                val width = (region.width * scale).toInt().coerceAtLeast(1)
                val height = (region.height * scale).toInt().coerceAtLeast(1)
                val params = FrameLayout.LayoutParams(width, height)
                params.leftMargin = offsetX + (region.left * scale).toInt()
                params.topMargin = offsetY + (region.top * scale).toInt()
                overlayLayer.addView(container, params)
                players.add(RegionPlayer(layoutId, region, container, width, height))
            }
        }
        overlayPlayers = players
        players.forEach { it.start() }
        if (wanted.isNotEmpty()) Log.i(TAG, "overlay layouts shown: $wanted")
    }

    // ---------------------------------------------------------------- showing a layout

    private fun tearDownLayout() {
        regionPlayers.forEach { it.stop() }
        regionPlayers = emptyList()
        layoutHost.removeAllViews()
        currentLayoutId = null
        status.currentLayout = ""
        status.currentLayoutId = 0
    }

    private fun showLayout(layoutId: Int) {
        shownVersion = contentVersion.get()
        val layout = try {
            McastParsers.parseLayout(library.file("$layoutId.xlf").readText(Charsets.UTF_8))
        } catch (e: Exception) {
            Log.e(TAG, "layout $layoutId unreadable", e)
            return
        }
        val (screenW, screenH) = logicalSize()
        val scale = minOf(screenW.toFloat() / layout.width, screenH.toFloat() / layout.height)
        val offsetX = ((screenW - layout.width * scale) / 2f).toInt()
        val offsetY = ((screenH - layout.height * scale) / 2f).toInt()

        layoutHost.setBackgroundColor(parseColor(layout.bgColor))
        val players = ArrayList<RegionPlayer>()
        for (region in layout.regions) {
            if (region.media.isEmpty()) continue
            val container = FrameLayout(this)
            container.clipChildren = true
            val width = (region.width * scale).toInt().coerceAtLeast(1)
            val height = (region.height * scale).toInt().coerceAtLeast(1)
            val params = FrameLayout.LayoutParams(width, height)
            params.leftMargin = offsetX + (region.left * scale).toInt()
            params.topMargin = offsetY + (region.top * scale).toInt()
            layoutHost.addView(container, params)
            players.add(RegionPlayer(layoutId, region, container, width, height))
        }
        currentLayoutId = layoutId
        regionPlayers = players
        status.currentLayout = "Layout $layoutId"
        status.currentLayoutId = layoutId
        setStatus("Playing layout $layoutId", sticky = false)
        players.forEach { it.start() }
        hideSplash()
    }

    private fun parseColor(text: String): Int = try {
        var value = text.trim()
        if (value.length == 4 && value[0] == '#') {
            value = "#" + value[1] + value[1] + value[2] + value[2] + value[3] + value[3]
        }
        Color.parseColor(value)
    } catch (e: Exception) {
        Color.BLACK
    }

    /** Plays the media of one region one after another, looping until the layout ends. */
    private inner class RegionPlayer(
        private val layoutId: Int,
        private val region: XlfRegion,
        private val container: FrameLayout,
        private val pxWidth: Int,
        private val pxHeight: Int
    ) {
        private var index = 0
        private var token = 0
        private var stopped = false
        private var player: ExoPlayer? = null
        private var webView: WebView? = null
        private val next = Runnable { show(index + 1) }

        fun start() = show(0)

        fun stop() {
            stopped = true
            token++
            main.removeCallbacks(next)
            releaseCurrent()
        }

        private fun releaseCurrent() {
            player?.let {
                it.stop()
                it.release()
            }
            player = null
            webView?.let {
                it.stopLoading()
                it.loadUrl("about:blank")
                it.destroy()
            }
            webView = null
            container.removeAllViews()
        }

        private fun show(requested: Int) {
            if (stopped) return
            main.removeCallbacks(next)
            releaseCurrent()
            index = requested % region.media.size
            val media = region.media[index]
            val myToken = ++token
            Log.i(TAG, "region ${region.id}: media ${media.id} (${media.type}/${media.render})")
            when {
                media.render == "html" -> showHtml(media)
                media.type == "video" -> showVideo(media)
                media.type == "image" -> showImage(media, myToken)
                media.type == "audio" -> showAudio(media)
                media.type == "webpage" -> showWebPage(media)
                else -> {
                    Log.w(TAG, "unsupported media type ${media.type}; skipped")
                    main.postDelayed(next, 1_000)
                }
            }
        }

        private fun secondsFor(media: XlfMedia): Int =
            if (media.durationSec > 0) media.durationSec else 10

        private fun showImage(media: XlfMedia, myToken: Int) {
            val file = library.file(media.options["uri"].orEmpty())
            val scaleType = media.options["scaleType"]
            decodeExecutor.execute {
                val bitmap = decodeScaled(file, pxWidth, pxHeight)
                main.post {
                    if (stopped || myToken != token) {
                        bitmap?.recycle()
                        return@post
                    }
                    if (bitmap == null) {
                        Log.w(TAG, "cannot decode ${file.name}")
                        main.postDelayed(next, 2_000)
                        return@post
                    }
                    val view = ImageView(this@McastActivity).apply {
                        setImageBitmap(bitmap)
                        this.scaleType = when (scaleType) {
                            "stretch" -> ImageView.ScaleType.FIT_XY
                            "fill" -> ImageView.ScaleType.CENTER_CROP
                            else -> ImageView.ScaleType.FIT_CENTER
                        }
                        alpha = 0f
                    }
                    container.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    view.animate().alpha(1f).setDuration(500).start()
                    // A region with one picture just keeps showing it.
                    if (region.media.size > 1) main.postDelayed(next, secondsFor(media) * 1000L)
                }
            }
        }

        private fun showVideo(media: XlfMedia) {
            val file = library.file(media.options["uri"].orEmpty())
            val loop = media.options["loop"] == "1"
            val stretch = media.options["scaleType"] == "stretch"
            val textureView = TextureView(this@McastActivity)
            container.addView(textureView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))

            val exo = ExoPlayer.Builder(this@McastActivity).build()
            player = exo
            exo.setVideoTextureView(textureView)
            exo.volume = if (media.options["mute"] == "1") 0f else 1f
            exo.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width == 0 || videoSize.height == 0 || stretch) return
                    val w = videoSize.width * videoSize.pixelWidthHeightRatio
                    val h = videoSize.height.toFloat()
                    val fit = minOf(pxWidth / w, pxHeight / h)
                    textureView.layoutParams = FrameLayout.LayoutParams((w * fit).toInt(), (h * fit).toInt(), Gravity.CENTER)
                }

                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED && !stopped) {
                        if (loop && region.media.size == 1) {
                            exo.seekTo(0)
                            exo.play()
                        } else {
                            main.post { show(index + 1) }
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    Log.e(TAG, "video ${file.name} failed: ${error.errorCodeName}", error)
                    main.postDelayed(next, 1_000)
                }
            })
            exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            exo.prepare()
            exo.playWhenReady = true
            if (media.useDuration && media.durationSec > 0) {
                main.postDelayed(next, media.durationSec * 1000L)
            }
        }

        @SuppressLint("SetJavaScriptEnabled")
        @Suppress("DEPRECATION")
        private fun showHtml(media: XlfMedia) {
            val page = library.file(McastSync.resourceFileName(layoutId.toString(), region.id, media.id))
            val view = WebView(this@McastActivity)
            webView = view
            view.setBackgroundColor(Color.TRANSPARENT)
            view.isFocusable = false
            view.isFocusableInTouchMode = false
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            view.settings.setAllowFileAccessFromFileURLs(true)
            view.settings.setAllowUniversalAccessFromFileURLs(true)
            view.webViewClient = WebViewClient()
            container.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            view.loadUrl("file://" + page.absolutePath)
            // A region with one widget keeps it running (clocks, tickers...) instead of reloading it.
            if (region.media.size > 1) main.postDelayed(next, secondsFor(media) * 1000L)
        }

        private fun showAudio(media: XlfMedia) {
            val file = library.file(media.options["uri"].orEmpty())
            val exo = ExoPlayer.Builder(this@McastActivity).build()
            player = exo
            exo.volume = if (media.options["mute"] == "1") 0f else 1f
            exo.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED && !stopped) {
                        if (region.media.size == 1) {
                            exo.seekTo(0)
                            exo.play()
                        } else {
                            main.post { show(index + 1) }
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    Log.e(TAG, "audio ${file.name} failed: ${error.errorCodeName}", error)
                    main.postDelayed(next, 2_000)
                }
            })
            exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            exo.prepare()
            exo.playWhenReady = true
            if (media.useDuration && media.durationSec > 0 && region.media.size > 1) {
                main.postDelayed(next, media.durationSec * 1000L)
            }
        }

        /** "Webpage" widget: a site shown inside the region (needs network access to that site). */
        @SuppressLint("SetJavaScriptEnabled")
        private fun showWebPage(media: XlfMedia) {
            val raw = media.options["uri"].orEmpty()
            val url = try { java.net.URLDecoder.decode(raw, "UTF-8") } catch (e: Exception) { raw }
            if (url.isBlank()) {
                main.postDelayed(next, 2_000)
                return
            }
            val view = WebView(this@McastActivity)
            webView = view
            view.isFocusable = false
            view.isFocusableInTouchMode = false
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }
            view.webViewClient = object : WebViewClient() {
                override fun onReceivedError(v: WebView, request: android.webkit.WebResourceRequest, error: android.webkit.WebResourceError) {
                    if (request.isForMainFrame) Log.w(TAG, "web page $url failed: ${error.description}")
                }
            }
            val pageWidth = media.options["pageWidth"]?.toIntOrNull() ?: 0
            val pageHeight = media.options["pageHeight"]?.toIntOrNull() ?: 0
            if (media.options["modeid"] == "2" && pageWidth > 0 && pageHeight > 0) {
                // Manual position: a page of the given size, scaled and shifted inside the region.
                val layoutScale = pxWidth.toFloat() / region.width.coerceAtLeast(1)
                val scaling = (media.options["scaling"]?.toFloatOrNull() ?: 100f) / 100f
                view.pivotX = 0f
                view.pivotY = 0f
                view.scaleX = scaling * layoutScale
                view.scaleY = scaling * layoutScale
                view.translationX = (media.options["offsetLeft"]?.toFloatOrNull() ?: 0f) * layoutScale
                view.translationY = (media.options["offsetTop"]?.toFloatOrNull() ?: 0f) * layoutScale
                container.addView(view, FrameLayout.LayoutParams(pageWidth, pageHeight))
            } else {
                container.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            view.loadUrl(url)
            if (region.media.size > 1) main.postDelayed(next, secondsFor(media) * 1000L)
        }
    }

    private fun decodeScaled(file: File, reqW: Int, reqH: Int): Bitmap? {
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= reqW && bounds.outHeight / (sample * 2) >= reqH) sample *= 2
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    companion object {
        private const val TAG = "MCAST_PLAYER"
        private const val RETRY_SECONDS = 30
        private const val BAR_SECONDS = 30
        private const val SPLASH_MIN_MS = 3_000L
    }
}
