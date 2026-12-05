package com.chichinini.tvplayer.xibo

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import java.io.File
import java.util.concurrent.Executors

/**
 * Xibo player: registers with the CMS, keeps a local copy of the content and plays the scheduled
 * layouts (native images/videos and HTML widgets) from it, also when the network is down.
 */
class XiboActivity : android.app.Activity() {

    private val main = Handler(Looper.getMainLooper())
    private val syncThread = HandlerThread("xibo-sync").apply { start() }
    private val syncHandler = Handler(syncThread.looper)
    private val decodeExecutor = Executors.newSingleThreadExecutor()

    private lateinit var config: XiboConfig
    private lateinit var library: XiboLibrary
    private lateinit var sync: XiboSync

    private lateinit var root: FrameLayout
    private lateinit var layoutHost: FrameLayout
    private lateinit var statusView: TextView

    @Volatile private var schedule: Schedule? = null
    private var currentLayoutId: Int? = null
    private var regionPlayers: List<RegionPlayer> = emptyList()
    private var started = false

    /** Bumped whenever a file or widget page changed on disk, so a playing layout is rebuilt to show it. */
    private val contentVersion = java.util.concurrent.atomic.AtomicInteger(0)
    private var shownVersion = 0

    private val advanceRunnable = Runnable { advance() }
    private val hideStatus = Runnable { statusView.visibility = View.GONE }

    private val syncRunnable = object : Runnable {
        override fun run() {
            syncHandler.removeCallbacks(this)
            var delaySec = config.collectIntervalSec
            if (config.isConfigured) {
                // While waiting for authorisation, or after an error, look again soon.
                if (sync.run(syncListener) != XiboSync.Outcome.OK) delaySec = RETRY_SECONDS
            }
            syncHandler.postDelayed(this, delaySec * 1000L)
        }
    }

    private val syncListener = object : XiboSync.Listener {
        override fun onStatus(message: String) {
            main.post { setStatus(message, sticky = currentLayoutId == null) }
        }

        override fun onSchedule(schedule: Schedule) {
            this@XiboActivity.schedule = schedule
            main.post { if (currentLayoutId == null) advance() }
        }

        override fun onContentChanged() {
            contentVersion.incrementAndGet()
            main.post { if (currentLayoutId == null) advance() }
        }
    }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        config = XiboConfig(this)
        library = XiboLibrary(this)
        sync = XiboSync(config, library)
        applyIntentExtras(intent)
        schedule = sync.loadSavedSchedule()

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        layoutHost = FrameLayout(this)
        root.addView(layoutHost, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(24, 12, 24, 12)
            visibility = View.GONE
        }
        root.addView(statusView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        setContentView(root)
        hideSystemBars()

        if (!config.isConfigured) showConfigDialog()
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
        // Check the CMS right away every time the app comes to the front (also after first start).
        if (config.isConfigured) startSyncLoop()
    }

    override fun onStop() {
        started = false
        main.removeCallbacks(advanceRunnable)
        tearDownLayout()
        super.onStop()
    }

    override fun onDestroy() {
        syncHandler.removeCallbacksAndMessages(null)
        syncThread.quitSafely()
        decodeExecutor.shutdownNow()
        main.removeCallbacksAndMessages(null)
        tearDownLayout()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS) {
            showConfigDialog()
            return true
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

    /** `adb shell am start -n <pkg>/.xibo.XiboActivity --es cms_url http://host --es cms_key KEY` */
    private fun applyIntentExtras(intent: Intent): Boolean {
        var changed = false
        intent.getStringExtra("cms_url")?.let { config.cmsUrl = it; changed = true }
        intent.getStringExtra("cms_key")?.let { config.cmsKey = it; changed = true }
        intent.getStringExtra("display_name")?.let { config.displayName = it; changed = true }
        return changed
    }

    private fun showConfigDialog() {
        val url = EditText(this).apply { hint = "http://cms-address"; setText(config.cmsUrl); setSingleLine() }
        val key = EditText(this).apply { hint = "CMS key"; setText(config.cmsKey); setSingleLine() }
        val name = EditText(this).apply { hint = "Display name"; setText(config.displayName); setSingleLine() }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            addView(url); addView(key); addView(name)
        }
        AlertDialog.Builder(this)
            .setTitle("CMS")
            .setView(form)
            .setPositiveButton("OK") { _, _ ->
                config.cmsUrl = url.text.toString()
                config.cmsKey = key.text.toString()
                config.displayName = name.text.toString()
                restartSyncLoop()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startSyncLoop() {
        syncHandler.removeCallbacks(syncRunnable)
        syncHandler.post(syncRunnable)
    }

    private fun restartSyncLoop() {
        if (config.isConfigured) startSyncLoop()
    }

    private fun setStatus(text: String, sticky: Boolean) {
        Log.i(TAG, text)
        statusView.text = text
        statusView.visibility = View.VISIBLE
        main.removeCallbacks(hideStatus)
        if (!sticky) main.postDelayed(hideStatus, 8_000)
    }

    // ---------------------------------------------------------------- choosing what to play

    private fun isLayoutReady(layoutId: Int): Boolean {
        val xlf = library.file("$layoutId.xlf")
        if (!xlf.isFile) return false
        val layout = try {
            XiboParsers.parseLayout(xlf.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            return false
        }
        var needsHtml = false
        for (region in layout.regions) {
            for (media in region.media) {
                if (media.render == "html") {
                    needsHtml = true
                    if (!library.file(XiboSync.resourceFileName(layoutId.toString(), region.id, media.id)).isFile) return false
                } else {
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
            setStatus(
                if (config.isConfigured) "محتوایی برای پخش نیست؛ در انتظار دانلود از CMS..."
                else "آدرس و کلید CMS را وارد کنید (دکمه‌ی منو)",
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

    // ---------------------------------------------------------------- showing a layout

    private fun tearDownLayout() {
        regionPlayers.forEach { it.stop() }
        regionPlayers = emptyList()
        layoutHost.removeAllViews()
        currentLayoutId = null
    }

    private fun showLayout(layoutId: Int) {
        shownVersion = contentVersion.get()
        val layout = try {
            XiboParsers.parseLayout(library.file("$layoutId.xlf").readText(Charsets.UTF_8))
        } catch (e: Exception) {
            Log.e(TAG, "layout $layoutId unreadable", e)
            return
        }
        val metrics = resources.displayMetrics
        val screenW = if (root.width > 0) root.width else metrics.widthPixels
        val screenH = if (root.height > 0) root.height else metrics.heightPixels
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
        setStatus("پخش Layout $layoutId", sticky = false)
        players.forEach { it.start() }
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
            val stretch = media.options["scaleType"] == "stretch"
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
                    val view = ImageView(this@XiboActivity).apply {
                        setImageBitmap(bitmap)
                        scaleType = if (stretch) ImageView.ScaleType.FIT_XY else ImageView.ScaleType.FIT_CENTER
                        alpha = 0f
                    }
                    container.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    view.animate().alpha(1f).setDuration(500).start()
                    main.postDelayed(next, secondsFor(media) * 1000L)
                }
            }
        }

        private fun showVideo(media: XlfMedia) {
            val file = library.file(media.options["uri"].orEmpty())
            val loop = media.options["loop"] == "1"
            val stretch = media.options["scaleType"] == "stretch"
            val textureView = TextureView(this@XiboActivity)
            container.addView(textureView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))

            val exo = ExoPlayer.Builder(this@XiboActivity).build()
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
            val page = library.file(XiboSync.resourceFileName(layoutId.toString(), region.id, media.id))
            val view = WebView(this@XiboActivity)
            webView = view
            view.setBackgroundColor(Color.TRANSPARENT)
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
            main.postDelayed(next, secondsFor(media) * 1000L)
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
        private const val TAG = "XIBO_PLAYER"
        private const val RETRY_SECONDS = 30
    }
}
