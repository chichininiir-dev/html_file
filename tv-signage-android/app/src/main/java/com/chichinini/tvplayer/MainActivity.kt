package com.chichinini.tvplayer

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import android.util.Log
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
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    private data class MediaEntry(val file: File, val isVideo: Boolean, val order: Int)

    private data class RemoteFile(
        val path: String,
        val size: Long,
        val modified: String,
        val sha256: String
    )

    private lateinit var root: FrameLayout
    private val handler = Handler(Looper.getMainLooper())
    private val decodeExecutor = Executors.newSingleThreadExecutor()
    private val photoDurationMs = 2_000L
    private val syncIntervalMs = 3 * 60 * 1000L
    private val prefs by lazy { getSharedPreferences("tv_signage_settings", MODE_PRIVATE) }

    private var playlist: List<MediaEntry> = emptyList()
    private var currentIndex = 0
    private var player: ExoPlayer? = null
    private var videoTexture: TextureView? = null

    // Incremented on every screen change so late image-decode results can be ignored.
    private var showToken = 0
    // Counts failed items in a row so a broken playlist cannot spin in a fast loop.
    private var consecutiveErrors = 0

    private val photoAdvance = Runnable { nextItem() }
    private val errorAdvance = Runnable { nextItem() }
    private val periodicSync = object : Runnable {
        override fun run() {
            syncFromServer(showStatus = false)
            handler.postDelayed(this, syncIntervalMs)
        }
    }

    companion object {
        // Real TVs reach the PC / hosted server over the network.
        private const val LAN_SERVER_URL = "http://172.29.80.64:8090"

        // The emulator's own network (NAT) is unreliable for large downloads, so on an emulator
        // the PC is reached through an adb tunnel. Run once after the emulator has started:
        //   adb reverse tcp:8090 tcp:8090
        private const val EMULATOR_SERVER_URL = "http://127.0.0.1:8090"

        private fun isEmulator(): Boolean =
            Build.FINGERPRINT.startsWith("generic") ||
                Build.FINGERPRINT.contains("emulator") ||
                Build.HARDWARE.contains("goldfish") ||
                Build.HARDWARE.contains("ranchu") ||
                Build.MODEL.contains("Emulator") ||
                Build.MODEL.contains("Android SDK built for")

        // On an emulator the adb tunnel is tried first; if it is not set up, the LAN address is used.
        @Volatile
        private var SERVER_URL: String = if (isEmulator()) EMULATOR_SERVER_URL else LAN_SERVER_URL
        private const val IMAGE_EXTENSIONS = "jpg jpeg png webp"
        private const val VIDEO_EXTENSIONS = "mp4 m4v 3gp mkv"
        private const val PREF_REMOTE_METADATA = "remote_file_metadata"
        private const val PREF_OVERLAY_ASKED = "overlay_permission_asked"
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val COPY_BUFFER_BYTES = 64 * 1024
        private const val MAX_DOWNLOAD_ATTEMPTS = 6

        // Sync state is shared by the whole process: if Android creates a second MainActivity
        // (recreation, double launch) it must not start a second download of the same files.
        private val ioExecutor = Executors.newSingleThreadExecutor()
        private val syncInProgress = AtomicBoolean(false)
        @Volatile private var activeInstance: MainActivity? = null
    }

    /** Runs [action] on the UI thread of the activity that is currently on screen, if any. */
    private fun postToActive(action: (MainActivity) -> Unit) {
        val target = activeInstance ?: return
        target.handler.post {
            if (!target.isFinishing && !target.isDestroyed) action(target)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeInstance = this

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

        requestOverlayPermissionOnce()

        loadPlaylist()
        if (playlist.isNotEmpty()) {
            showCurrentItem()
        } else {
            showMessage("در حال اتصال به سرور و دریافت محتوا...")
        }

        syncFromServer(showStatus = true)
        handler.postDelayed(periodicSync, syncIntervalMs)
    }

    /**
     * Android 10+ only: auto-start after boot needs the "display over other apps" permission.
     * The settings screen is opened once; many TVs do not have that screen, in which case the
     * permission can be granted with adb (see the log message and the README).
     */
    private fun requestOverlayPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (Settings.canDrawOverlays(this)) return
        if (prefs.getBoolean(PREF_OVERLAY_ASKED, false)) return
        prefs.edit().putBoolean(PREF_OVERLAY_ASKED, true).apply()

        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            Log.w(
                "TV_BOOT",
                "No settings screen for the overlay permission on this TV. " +
                    "Grant it with: adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow"
            )
        }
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

    /**
     * Reloads the playlist from disk. Playback is only interrupted when the list was empty
     * or the item being shown no longer exists, so files arriving during a long first sync
     * do not restart the current image/video.
     */
    private fun refreshPlaylist() {
        val oldPaths = playlist.map { it.file.absolutePath }
        val currentPath = oldPaths.getOrNull(currentIndex)

        loadPlaylist()
        val newPaths = playlist.map { it.file.absolutePath }

        if (playlist.isEmpty()) {
            if (oldPaths.isNotEmpty()) {
                currentIndex = 0
                showMessage("هنوز محتوایی برای پخش روی سرور وجود ندارد")
            }
            return
        }

        if (oldPaths.isEmpty()) {
            currentIndex = 0
            showCurrentItem()
            return
        }

        val preservedIndex = newPaths.indexOf(currentPath)
        if (preservedIndex >= 0) {
            currentIndex = preservedIndex
        } else {
            currentIndex = 0
            showCurrentItem()
        }
    }

    private fun syncFromServer(showStatus: Boolean) {
        if (!syncInProgress.compareAndSet(false, true)) return

        if (showStatus && playlist.isEmpty()) {
            showMessage("در حال دریافت فهرست و فایل‌ها از سرور...")
        }

        ioExecutor.execute {
            var success = true
            var message = "همگام‌سازی با سرور انجام شد"
            try {
                performSync()
            } catch (e: Exception) {
                success = false
                Log.e("TV_SYNC", "همگام‌سازی کامل نشد", e)
                message = "همگام‌سازی کامل نشد؛ پخش محتوای ذخیره‌شده ادامه دارد"
            } finally {
                syncInProgress.set(false)
            }

            postToActive { activity ->
                activity.refreshPlaylist()
                if (activity.playlist.isEmpty()) {
                    activity.showMessage(
                        if (success) "هنوز محتوایی برای پخش روی سرور وجود ندارد"
                        else "محتوایی برای پخش وجود ندارد؛ اتصال سرور را بررسی کنید"
                    )
                }

                if (showStatus) activity.showToastMessage(message)
            }
        }
    }

    private fun fetchManifestConnection(base: String): HttpURLConnection =
        (URL("$base/manifest.json").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
        }

    private fun performSync() {
        // Emulator without `adb reverse`: 127.0.0.1 refuses the connection, so fall back to the LAN address.
        if (SERVER_URL == EMULATOR_SERVER_URL) {
            val reachable = try {
                val probe = fetchManifestConnection(EMULATOR_SERVER_URL)
                try { probe.responseCode; true } finally { probe.disconnect() }
            } catch (e: java.io.IOException) {
                false
            }
            if (!reachable) {
                Log.w("TV_SYNC", "adb reverse tunnel not available, falling back to $LAN_SERVER_URL")
                SERVER_URL = LAN_SERVER_URL
            }
        }
        val manifestConnection = fetchManifestConnection(SERVER_URL)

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
                    modified = item.opt("modified")?.toString() ?: "",
                    sha256 = item.optString("sha256").lowercase()
                )
            )
        }

        // Small images first so playback can start while large videos are still downloading.
        val orderedFiles = remoteFiles.sortedWith(
            compareBy<RemoteFile>({ !it.path.startsWith("Images/") }, { orderOf(it.path) })
        )
        Log.i("TV_SYNC", "فهرست سرور: ${orderedFiles.size} فایل")

        val rootDir = mediaRoot()
        if (!rootDir.exists() && !rootDir.mkdirs()) {
            throw IllegalStateException("ساخت پوشه محتوای داخلی ناموفق بود")
        }

        // Metadata is saved after every successful file, so an interrupted sync resumes
        // instead of downloading everything again.
        val metadata = JSONObject(prefs.getString(PREF_REMOTE_METADATA, "{}") ?: "{}")
        var failures = 0
        var consecutiveFailures = 0

        for (remote in orderedFiles) {
            try {
                val destination = safeLocalFile(rootDir, remote.path)
                val oldEntry = metadata.optJSONObject(remote.path)
                val sizeMatches = destination.isFile && destination.length() == remote.size
                var alreadyCurrent = sizeMatches &&
                    oldEntry != null &&
                    oldEntry.optLong("size", -2L) == remote.size &&
                    oldEntry.optString("modified") == remote.modified &&
                    (remote.sha256.isEmpty() || oldEntry.optString("sha256") == remote.sha256)

                // A file whose size is right but whose content was never verified (for example
                // downloaded by an older version) is only kept if its checksum matches.
                if (!alreadyCurrent && sizeMatches && remote.sha256.isNotEmpty() &&
                    sha256Of(destination) == remote.sha256
                ) {
                    alreadyCurrent = true
                }

                if (alreadyCurrent) {
                    Log.i("TV_SYNC", "فایل به‌روز است: " + remote.path)
                    if (oldEntry?.optString("sha256") != remote.sha256) {
                        metadata.put(remote.path, metadataEntry(remote))
                        prefs.edit().putString(PREF_REMOTE_METADATA, metadata.toString()).apply()
                    }
                    continue
                }
                if (sizeMatches && remote.sha256.isNotEmpty()) {
                    Log.w("TV_SYNC", "محتوای ${remote.path} با سرور مطابقت ندارد؛ دوباره دانلود می‌شود")
                }

                val startedAt = SystemClock.elapsedRealtime()
                Log.i("TV_SYNC", "شروع دانلود: " + remote.path + " | expected=" + remote.size)
                downloadRemoteFile(remote, destination)
                Log.i(
                    "TV_SYNC",
                    "دانلود کامل شد: " + remote.path + " | actual=" + destination.length() +
                        " | زمان=" + (SystemClock.elapsedRealtime() - startedAt) + "ms"
                )

                metadata.put(remote.path, metadataEntry(remote))
                prefs.edit().putString(PREF_REMOTE_METADATA, metadata.toString()).apply()

                consecutiveFailures = 0
                postToActive { it.refreshPlaylist() }
            } catch (e: Exception) {
                failures++
                consecutiveFailures++
                Log.e("TV_SYNC", "دانلود ناموفق: " + remote.path, e)
                if (consecutiveFailures >= 2) {
                    Log.w("TV_SYNC", "دو دانلود پشت‌سرهم ناموفق بود؛ همگام‌سازی تا نوبت بعد متوقف شد")
                    break
                }
            }
        }

        val expectedPaths = orderedFiles.map { it.path }.toSet()

        // Only remove old local files when every download succeeded.
        if (failures == 0) {
            val localFiles = rootDir.walkTopDown().filter { it.isFile }.toList()
            for (file in localFiles) {
                val relative = file.relativeTo(rootDir).path.replace(File.separatorChar, '/')
                if (isAllowedMediaPath(relative) && relative !in expectedPaths) {
                    if (file.delete()) Log.i("TV_SYNC", "حذف فایل قدیمی: $relative")
                }
            }
        }

        // Forget metadata of files that are no longer on the server.
        for (key in metadata.keys().asSequence().toList()) {
            if (key !in expectedPaths) metadata.remove(key)
        }
        prefs.edit().putString(PREF_REMOTE_METADATA, metadata.toString()).apply()

        if (failures > 0) {
            throw IllegalStateException("$failures فایل دانلود نشد؛ در همگام‌سازی بعدی دوباره تلاش می‌شود")
        }
    }

    private fun orderOf(path: String): Int =
        path.substringAfter('/').substringBeforeLast('.', "").toIntOrNull() ?: Int.MAX_VALUE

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

    /**
     * Downloads [remote] into [destination]. A broken connection does not discard what was
     * already received: the partial file is kept and the download resumes with an HTTP Range
     * request (or restarts if the server ignores Range).
     */
    private fun downloadRemoteFile(remote: RemoteFile, destination: File) {
        val parent = destination.parentFile
            ?: throw IllegalStateException("مسیر پوشه نامعتبر است")
        val partName = destination.name + "." +
            Integer.toHexString(remote.modified.hashCode()) + "." + remote.size + ".part"
        val temporary = File(parent, partName)
        val backup = File(parent, destination.name + ".backup")

        // Remove partial files that belong to another version of this file.
        parent.listFiles()?.forEach { other ->
            val sameFile = other.name.startsWith(destination.name + ".")
            val stalePart = other.name.endsWith(".part") && other.name != partName
            val legacyTemp = other.name.endsWith(".downloading")
            if (sameFile && (stalePart || legacyTemp)) other.delete()
        }

        // Recover a previous good copy if the app was stopped during a replacement.
        if (!destination.exists() && backup.exists()) {
            backup.renameTo(destination)
        } else if (destination.exists() && backup.exists()) {
            backup.delete()
        }

        if (remote.size == 0L && !temporary.exists()) temporary.createNewFile()

        val maxAttempts = if (remote.size >= 0L) MAX_DOWNLOAD_ATTEMPTS else 1
        var lastError: Exception? = null

        try {
            for (attempt in 1..maxAttempts) {
                if (remote.size >= 0L && temporary.exists() && temporary.length() > remote.size) {
                    temporary.delete()
                }
                val have = if (temporary.exists()) temporary.length() else 0L

                try {
                    if (remote.size < 0L || have != remote.size) {
                        downloadChunk(remote, temporary, have)
                    }
                    lastError = when {
                        remote.size >= 0L && temporary.length() != remote.size ->
                            IllegalStateException("حجم ناقص: ${temporary.length()}/${remote.size}")
                        remote.sha256.isNotEmpty() && sha256Of(temporary) != remote.sha256 -> {
                            // Right size but wrong content: never resume from this data.
                            temporary.delete()
                            IllegalStateException("محتوای فایل با checksum سرور مطابقت ندارد")
                        }
                        else -> null
                    }
                } catch (e: Exception) {
                    lastError = e
                }

                if (lastError == null) break

                val error = lastError
                val cannotConnect = error is java.net.ConnectException ||
                    (error is java.net.SocketTimeoutException &&
                        error.message?.startsWith("failed to connect") == true)

                Log.w(
                    "TV_SYNC",
                    "تلاش $attempt/$maxAttempts برای ${destination.name} کامل نشد " +
                        "(${if (temporary.exists()) temporary.length() else 0}/${remote.size}): ${lastError?.message}"
                )
                // The server cannot be reached at all: do not spend minutes on more retries.
                if (cannotConnect && attempt >= 2) break
                if (attempt < maxAttempts) Thread.sleep(500L * attempt)
            }

            lastError?.let { throw it }

            if (remote.size >= 0L && temporary.length() != remote.size) {
                throw IllegalStateException(
                    "حجم فایل ${destination.name} با فهرست سرور مطابقت ندارد " +
                        "(دریافتی=${temporary.length()}، انتظار=${remote.size})"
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
            syncDirectory(parent)
        } finally {
            // If a previous copy was moved aside but the new file was not installed, restore it.
            if (!destination.exists() && backup.exists()) backup.renameTo(destination)
        }
    }

    private fun metadataEntry(remote: RemoteFile): JSONObject = JSONObject().apply {
        put("size", remote.size)
        put("modified", remote.modified)
        put("sha256", remote.sha256)
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Makes a rename inside [dir] durable, so a power cut right after a download cannot undo it. */
    private fun syncDirectory(dir: File) {
        try {
            val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        } catch (e: Exception) {
            Log.w("TV_SYNC", "fsync پوشه ممکن نشد: ${e.message}")
        }
    }

    /** One HTTP request that appends to [temporary], starting at byte [offset]. */
    private fun downloadChunk(remote: RemoteFile, temporary: File, offset: Long) {
        val encodedPath = URLEncoder.encode(remote.path, "UTF-8")
        val connection = (URL("$SERVER_URL/file?path=$encodedPath").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            // Media files are already compressed; avoid transparent gzip.
            setRequestProperty("Accept-Encoding", "identity")
            if (offset > 0L) setRequestProperty("Range", "bytes=$offset-")
        }

        try {
            val code = connection.responseCode
            val append = when {
                code == HttpURLConnection.HTTP_PARTIAL -> true
                code in 200..299 -> false // full body (server ignored Range): start over
                else -> {
                    if (code == 416) temporary.delete()
                    throw IllegalStateException("دانلود ${remote.path} ناموفق بود: HTTP $code")
                }
            }
            connection.inputStream.use { input ->
                FileOutputStream(temporary, append && offset > 0L).use { output ->
                    input.copyTo(output, COPY_BUFFER_BYTES)
                    output.fd.sync()
                }
            }
        } finally {
            connection.disconnect()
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
                if (player !== exoPlayer) return
                when (playbackState) {
                    Player.STATE_READY -> consecutiveErrors = 0
                    Player.STATE_ENDED -> nextItem()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== exoPlayer) return
                Log.e(
                    "TV_PLAYER",
                    "خطا در پخش ${playlist.getOrNull(currentIndex)?.file?.name}: ${error.errorCodeName}",
                    error
                )
                scheduleErrorAdvance()
            }
        })

        player = exoPlayer
        return exoPlayer
    }

    /** Skips a broken item; waits a few seconds when every item in a row has failed. */
    private fun scheduleErrorAdvance() {
        consecutiveErrors++
        val delayMs = if (consecutiveErrors >= playlist.size) 5_000L else 0L
        handler.removeCallbacks(errorAdvance)
        handler.postDelayed(errorAdvance, delayMs)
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
        if (currentIndex !in playlist.indices) currentIndex = 0

        handler.removeCallbacks(photoAdvance)
        handler.removeCallbacks(errorAdvance)
        val token = ++showToken
        detachVideoOutput()
        root.removeAllViews()

        val item = playlist[currentIndex]
        Log.i("TV_PLAYER", "نمایش: ${item.file.name}")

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
                contentDescription = item.file.name
            }
            root.addView(image, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))

            // Decode off the UI thread and scale down to the screen size so very large
            // photos neither freeze the app nor exceed the maximum bitmap size.
            val metrics = resources.displayMetrics
            val requestedWidth = metrics.widthPixels.coerceAtLeast(1)
            val requestedHeight = metrics.heightPixels.coerceAtLeast(1)
            val file = item.file
            decodeExecutor.execute {
                val bitmap = decodeScaledBitmap(file, requestedWidth, requestedHeight)
                handler.post {
                    if (token != showToken || isFinishing || isDestroyed) return@post
                    if (bitmap == null) {
                        Log.e("TV_PLAYER", "خواندن تصویر ممکن نبود: ${file.name}")
                        scheduleErrorAdvance()
                    } else {
                        consecutiveErrors = 0
                        image.setImageBitmap(bitmap)
                        handler.postDelayed(photoAdvance, photoDurationMs)
                    }
                }
            }
        }
    }

    private fun decodeScaledBitmap(file: File, requestedWidth: Int, requestedHeight: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            while (bounds.outWidth / (sampleSize * 2) >= requestedWidth &&
                bounds.outHeight / (sampleSize * 2) >= requestedHeight
            ) {
                sampleSize *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (e: OutOfMemoryError) {
            Log.e("TV_PLAYER", "حافظه برای تصویر کافی نبود: ${file.name}", e)
            null
        } catch (e: Exception) {
            Log.e("TV_PLAYER", "خطا در خواندن تصویر: ${file.name}", e)
            null
        }
    }

    private fun showMessage(message: String) {
        handler.removeCallbacks(photoAdvance)
        handler.removeCallbacks(errorAdvance)
        showToken++
        detachVideoOutput()
        player?.let {
            it.pause()
            it.clearMediaItems()
        }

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
        handler.removeCallbacks(errorAdvance)
        handler.removeCallbacks(periodicSync)
        if (activeInstance === this) activeInstance = null
        decodeExecutor.shutdown()
        releasePlayer()
        super.onDestroy()
    }
}
