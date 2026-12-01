package com.chichinini.tvplayer
import android.graphics.BitmapFactory
import android.app.Activity
import android.graphics.Color
import android.util.Log
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem as PlayerMediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import android.util.Log
class MainActivity : Activity() {

    private data class MediaEntry(val file: File, val isVideo: Boolean, val order: Int)

    private data class RemoteFile(
        val path: String,
        val size: Long,
        val modified: String
    )

    private lateinit var root: FrameLayout
    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val syncInProgress = AtomicBoolean(false)
    private val photoDurationMs = 2_000L
    private val syncIntervalMs = 3 * 60 * 1000L
    private val prefs by lazy { getSharedPreferences("tv_signage_settings", MODE_PRIVATE) }

    private var playlist: List<MediaEntry> = emptyList()
    private var currentIndex = 0
    private var player: ExoPlayer? = null
    private var videoTexture: TextureView? = null
    private var hasShownFirstContent = false

    private val photoAdvance = Runnable { nextItem() }
    private val periodicSync = object : Runnable {
        override fun run() {
            syncFromServer(showStatus = false)
            handler.postDelayed(this, syncIntervalMs)
        }
    }

    companion object {
        private const val SERVER_URL = "http://172.29.80.64:8090"
        private const val IMAGE_EXTENSIONS = "jpg jpeg png webp"
        private const val VIDEO_EXTENSIONS = "mp4 m4v 3gp mkv"
        private const val PREF_REMOTE_METADATA = "remote_file_metadata"
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val READ_TIMEOUT_MS = 60_000
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )

        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        setContentView(root)

        loadPlaylist()
        if (playlist.isNotEmpty()) {
            showCurrentItem()
            hasShownFirstContent = true
        } else {
            showMessage("در حال اتصال به سرور و دریافت محتوا...")
        }

        syncFromServer(showStatus = true)
        handler.postDelayed(periodicSync, syncIntervalMs)
    }

    private fun mediaRoot(): File {
        val baseDir = getExternalFilesDir(null)
            ?: throw IllegalStateException("حافظه داخلی برنامه در دسترس نیست")
        return File(baseDir, "TVSignage")
    }

    private fun loadPlaylist() {
        val mediaDir = try {
            mediaRoot()
        } catch (_: Exception) {
            return
        }
        val imagesDir = File(mediaDir, "Images")
        val videosDir = File(mediaDir, "Videos")

        val images = imagesDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in IMAGE_EXTENSIONS.split(" ") }
            ?.mapNotNull { file ->
                file.nameWithoutExtension.toIntOrNull()?.let { MediaEntry(file, false, it) }
            }.orEmpty()

        val videos = videosDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in VIDEO_EXTENSIONS.split(" ") }
            ?.mapNotNull { file ->
                file.nameWithoutExtension.toIntOrNull()?.let { MediaEntry(file, true, it) }
            }.orEmpty()

        playlist = (images + videos).sortedWith(
            compareBy<MediaEntry> { it.order }.thenBy { it.isVideo }
        )
    }

    private fun syncFromServer(showStatus: Boolean) {
        if (!syncInProgress.compareAndSet(false, true)) return

        if (showStatus && playlist.isEmpty()) {
            showMessage("در حال دریافت فهرست و فایل‌ها از سرور...")
        }

        ioExecutor.execute {
            var changed = false
            var message = "همگام‌سازی با سرور انجام شد"
            try {
                changed = performSync()
            } catch (e: Exception) {
                Log.e("TV_SYNC", "همگام‌سازی ناموفق بود", e)
                message = "سرور در دسترس نیست؛ پخش محتوای ذخیره‌شده ادامه دارد"
            } finally {
                syncInProgress.set(false)
            }

            handler.post {
                if (isFinishing || isDestroyed) return@post

                if (changed) {
                    val oldPath = playlist.getOrNull(currentIndex)?.file?.absolutePath
                    loadPlaylist()
                    if (playlist.isNotEmpty()) {
                        val preservedIndex = playlist.indexOfFirst { it.file.absolutePath == oldPath }
                        currentIndex = if (preservedIndex >= 0) preservedIndex else 0
                        showCurrentItem()
                        hasShownFirstContent = true
                    } else {
                        showMessage("هنوز محتوایی برای پخش روی سرور وجود ندارد")
                    }
                } else if (playlist.isEmpty()) {
                    showMessage("محتوایی برای پخش وجود ندارد؛ اتصال سرور را بررسی کنید")
                }

                if (showStatus) showToastMessage(message)
            }
        }
    }

    private fun performSync(): Boolean {
        val manifestConnection = (URL("$SERVER_URL/manifest.json").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
        }

        val manifestText = try {
            if (manifestConnection.responseCode !in 200..299) {
                throw IllegalStateException("دریافت فهرست سرور ناموفق بود: HTTP ${manifestConnection.responseCode}")
            }
            manifestConnection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            manifestConnection.disconnect()
        }

        val manifest = JSONObject(manifestText)
        if (!manifest.optBoolean("success", false)) {
            throw IllegalStateException("پاسخ سرور معتبر نیست")
        }

        val filesArray = manifest.optJSONArray("files")
            ?: throw IllegalStateException("فهرست فایل‌های سرور وجود ندارد")

        val remoteFiles = mutableListOf<RemoteFile>()
        for (i in 0 until filesArray.length()) {
            val item = filesArray.optJSONObject(i) ?: continue
            val path = item.optString("path")
            if (!isAllowedMediaPath(path)) continue
            remoteFiles.add(
                RemoteFile(
                    path = path,
                    size = item.optLong("size", -1L),
                    modified = item.opt("modified")?.toString() ?: ""
                )
            )
        }

        val rootDir = mediaRoot()
        if (!rootDir.exists() && !rootDir.mkdirs()) {
            throw IllegalStateException("ساخت پوشه محتوای داخلی ناموفق بود")
        }

        val oldMetadata = JSONObject(prefs.getString(PREF_REMOTE_METADATA, "{}") ?: "{}")
        val newMetadata = JSONObject()
        var changed = false

        for (remote in remoteFiles) {
            val destination = safeLocalFile(rootDir, remote.path)
            val oldEntry = oldMetadata.optJSONObject(remote.path)
            val alreadyCurrent = destination.isFile &&
                destination.length() == remote.size &&
                oldEntry != null &&
                oldEntry.optLong("size", -2L) == remote.size &&
                oldEntry.optString("modified") == remote.modified

            if (!alreadyCurrent) {
                Log.i("TV_SYNC", "شروع دانلود: " + remote.path + " | expected=" + remote.size)
                downloadRemoteFile(remote, destination)
                Log.i("TV_SYNC", "دانلود کامل شد: " + remote.path + " | actual=" + destination.length())
                changed = true
            } else {
                Log.i("TV_SYNC", "فایل به‌روز است: " + remote.path)
            }

            newMetadata.put(remote.path, JSONObject().apply {
                put("size", remote.size)
                put("modified", remote.modified)
            })
        }

        // Only remove old local files after the complete manifest was read and every download succeeded.
        val expectedPaths = remoteFiles.map { it.path }.toSet()
        val localFiles = rootDir.walkTopDown().filter { it.isFile }.toList()
        for (file in localFiles) {
            val relative = rootDir.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/')
            if (isAllowedMediaPath(relative) && relative !in expectedPaths) {
                if (file.delete()) changed = true
            }
        }

        prefs.edit().putString(PREF_REMOTE_METADATA, newMetadata.toString()).apply()
        return changed
    }

    private fun isAllowedMediaPath(path: String): Boolean {
        if (path.startsWith("/") || path.contains("..") || path.contains('\\')) return false
        val parts = path.split('/')
        if (parts.size != 2) return false
        val folder = parts[0]
        val name = parts[1]
        if (name.isBlank()) return false
        val extension = name.substringAfterLast('.', "").lowercase()
        return when (folder) {
            "Images" -> extension in IMAGE_EXTENSIONS.split(" ") &&
                name.substringBeforeLast('.', "").toIntOrNull() != null
            "Videos" -> extension in VIDEO_EXTENSIONS.split(" ") &&
                name.substringBeforeLast('.', "").toIntOrNull() != null
            else -> false
        }
    }

    private fun safeLocalFile(rootDir: File, relativePath: String): File {
        val target = File(rootDir, relativePath)
        val canonicalRoot = rootDir.canonicalFile
        val canonicalTarget = target.canonicalFile
        if (!canonicalTarget.path.startsWith(canonicalRoot.path + File.separator)) {
            throw IllegalArgumentException("مسیر فایل نامعتبر است")
        }
        val parent = canonicalTarget.parentFile
            ?: throw IllegalArgumentException("مسیر پوشه نامعتبر است")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("ساخت پوشه ${parent.name} ناموفق بود")
        }
        return canonicalTarget
    }

    private fun downloadRemoteFile(remote: RemoteFile, destination: File) {
        val encodedPath = URLEncoder.encode(remote.path, "UTF-8")
        val connection = (URL("$SERVER_URL/file?path=$encodedPath").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
        }

        val temporary = File(destination.parentFile, destination.name + ".downloading")
        val backup = File(destination.parentFile, destination.name + ".backup")

        // Recover a previous good copy if the app was stopped during a replacement.
        if (!destination.exists() && backup.exists()) {
            backup.renameTo(destination)
        } else if (destination.exists() && backup.exists()) {
            backup.delete()
        }

        try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("دانلود ${destination.name} ناموفق بود: HTTP ${connection.responseCode}")
            }
            connection.inputStream.use { input ->
                FileOutputStream(temporary).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }

            if (remote.size >= 0L && temporary.length() != remote.size) {
                throw IllegalStateException(
                    "حجم فایل ${destination.name} با فهرست سرور مطابقت ندارد"
                )
            }

            // Keep the previous good copy until the replacement has been downloaded and verified.
            if (backup.exists()) backup.delete()
            if (destination.exists() && !destination.renameTo(backup)) {
                throw IllegalStateException("تهیه نسخه پشتیبان از ${destination.name} ناموفق بود")
            }

            if (!temporary.renameTo(destination)) {
                if (backup.exists()) backup.renameTo(destination)
                throw IllegalStateException("ذخیره فایل ${destination.name} ناموفق بود")
            }
            if (backup.exists()) backup.delete()
        } finally {
            connection.disconnect()
            if (temporary.exists()) temporary.delete()
            // If a previous copy was moved aside but the new file was not installed, restore it.
            if (!destination.exists() && backup.exists()) backup.renameTo(destination)
        }
    }

    private fun getOrCreatePlayer(): ExoPlayer {
        player?.let { return it }

        val exoPlayer = ExoPlayer.Builder(this).build()
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        exoPlayer.setAudioAttributes(audioAttributes, true)

        exoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && player === exoPlayer) nextItem()
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                if (player === exoPlayer) nextItem()
            }
        })

        player = exoPlayer
        return exoPlayer
    }

    private fun detachVideoOutput() {
        val oldTexture = videoTexture
        val currentPlayer = player
        if (oldTexture != null && currentPlayer != null) currentPlayer.clearVideoTextureView(oldTexture)
        videoTexture = null
    }

    private fun releasePlayer() {
        detachVideoOutput()
        player?.release()
        player = null
    }

    private fun showCurrentItem() {
        if (playlist.isEmpty()) return

        handler.removeCallbacks(photoAdvance)
        detachVideoOutput()
        root.removeAllViews()

        val item = playlist[currentIndex]
        if (item.isVideo) {
            val texture = TextureView(this)
            val exoPlayer = getOrCreatePlayer()
            videoTexture = texture
            root.addView(texture, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
            exoPlayer.setMediaItem(PlayerMediaItem.fromUri(Uri.fromFile(item.file)))
            exoPlayer.setVideoTextureView(texture)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
        } else {
            player?.let {
                it.pause()
                it.clearMediaItems()
            }
            val image = ImageView(this).apply {
                setBackgroundColor(Color.BLACK)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageURI(Uri.fromFile(item.file))
                val testBitmap = BitmapFactory.decodeFile(item.file.absolutePath)
                Log.d("TV_TEST", "BITMAP=${testBitmap != null} WIDTH=${testBitmap?.width} HEIGHT=${testBitmap?.height}")
                contentDescription = item.file.name
            }
            root.addView(image, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
            handler.postDelayed(photoAdvance, photoDurationMs)
        }
    }

    private fun showMessage(message: String) {
        root.removeAllViews()
        val text = TextView(this).apply {
            textSize = 24f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            this.text = message
        }
        root.addView(text, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
    }

    private fun showToastMessage(message: String) {
        val text = TextView(this).apply {
            this.text = message
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(24, 14, 24, 14)
            background = GradientDrawable().apply {
                setColor(0xCC222222.toInt())
                cornerRadius = 12f
            }
        }
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = 28 }
        root.addView(text, params)
        handler.postDelayed({ root.removeView(text) }, 2500)
    }

    private fun nextItem() {
        if (playlist.isEmpty()) return
        currentIndex = (currentIndex + 1) % playlist.size
        showCurrentItem()
    }

    private fun previousItem() {
        if (playlist.isEmpty()) return
        currentIndex = (currentIndex - 1 + playlist.size) % playlist.size
        showCurrentItem()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                nextItem()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                previousItem()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        handler.removeCallbacks(photoAdvance)
        handler.removeCallbacks(periodicSync)
        ioExecutor.shutdown()
        releasePlayer()
        super.onDestroy()
    }
}
