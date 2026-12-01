package com.chichinini.tvplayer

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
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
import android.widget.LinearLayout
import android.widget.TextView
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem as PlayerMediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private data class MediaEntry(val file: File, val isVideo: Boolean, val order: Int)

    private lateinit var root: FrameLayout
    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val photoDurationMs = 2_000L
    private val prefs by lazy { getSharedPreferences("tv_signage_settings", MODE_PRIVATE) }

    private var playlist: List<MediaEntry> = emptyList()
    private var currentIndex = 0
    private var player: ExoPlayer? = null
    private var videoTexture: TextureView? = null
    private var isImporting = false

    private val photoAdvance = Runnable { nextItem() }

    companion object {
        private const val REQUEST_USB_FOLDER = 4102
        private const val PREF_USB_TREE_URI = "usb_tree_uri"
        private const val IMAGE_EXTENSIONS = "jpg jpeg png webp"
        private const val VIDEO_EXTENSIONS = "mp4 m4v 3gp mkv"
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
        val savedTree = prefs.getString(PREF_USB_TREE_URI, null)
        if (!savedTree.isNullOrBlank()) {
            if (playlist.isNotEmpty()) showCurrentItem() else showMessage("در حال بررسی فلش و آماده‌سازی محتوا...")
            importFromUsb(Uri.parse(savedTree), automatic = true)
        } else if (playlist.isNotEmpty()) {
            showCurrentItem()
        } else {
            showUsbPrompt("برای شروع، فلش حاوی پوشه TVSignage را متصل و انتخاب کنید.")
            handler.postDelayed({ if (!isFinishing && prefs.getString(PREF_USB_TREE_URI, null).isNullOrBlank()) openUsbFolderPicker() }, 900)
        }
    }

    private fun loadPlaylist() {
        val baseDir = getExternalFilesDir(null) ?: return
        val mediaDir = File(baseDir, "TVSignage")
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

    private fun openUsbFolderPicker() {
        if (isFinishing || isImporting) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_USB_FOLDER)
        } catch (_: Exception) {
            showUsbPrompt("امکان باز کردن انتخاب‌گر فایل وجود ندارد. از فایل‌منیجر تلویزیون استفاده کنید یا دستگاه دیگری را امتحان کنید.")
        }
    }

    @Deprecated("Deprecated in Android, retained for broad Android TV compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_USB_FOLDER) return

        val treeUri = if (resultCode == RESULT_OK) data?.data else null
        if (treeUri == null) {
            if (playlist.isNotEmpty()) showCurrentItem()
            else showUsbPrompt("پوشه‌ای انتخاب نشد. فلش را متصل کنید و دوباره انتخاب پوشه فلش را بزنید.")
            return
        }

        try {
            val flags = data?.flags ?: 0
            val takeFlags = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            contentResolver.takePersistableUriPermission(treeUri, takeFlags)
            prefs.edit().putString(PREF_USB_TREE_URI, treeUri.toString()).apply()
            importFromUsb(treeUri, automatic = false)
        } catch (e: Exception) {
            showUsbPrompt("دسترسی به فلش ذخیره نشد: ${e.localizedMessage ?: "خطای نامشخص"}")
        }
    }

    private fun importFromUsb(treeUri: Uri, automatic: Boolean) {
        if (isImporting) return
        isImporting = true
        handler.removeCallbacks(photoAdvance)
        showMessage("در حال بررسی و کپی فایل‌های فلش...")

        ioExecutor.execute {
            try {
                val selectedFolder = DocumentFile.fromTreeUri(this, treeUri)
                    ?: throw IllegalStateException("پوشه انتخاب‌شده قابل دسترسی نیست")

                val signageFolder = if (selectedFolder.name.equals("TVSignage", ignoreCase = true)) {
                    selectedFolder
                } else {
                    selectedFolder.findFile("TVSignage") ?: selectedFolder
                }

                val imagesFolder = signageFolder.findFile("Images")
                val videosFolder = signageFolder.findFile("Videos")
                if (imagesFolder == null && videosFolder == null) {
                    throw IllegalStateException("پوشه TVSignage یا پوشه‌های Images و Videos پیدا نشدند")
                }

                val targetBase = getExternalFilesDir(null)
                    ?: throw IllegalStateException("حافظه داخلی برنامه در دسترس نیست")
                val targetRoot = File(targetBase, "TVSignage")
                val copied = (copyFolderContents(imagesFolder, File(targetRoot, "Images"), IMAGE_EXTENSIONS) +
                    copyFolderContents(videosFolder, File(targetRoot, "Videos"), VIDEO_EXTENSIONS))

                handler.post {
                    isImporting = false
                    loadPlaylist()
                    if (playlist.isNotEmpty()) {
                        currentIndex = 0
                        showCurrentItem()
                        showToastMessage(
                            if (copied > 0) "$copied فایل جدید یا به‌روزشده وارد شد"
                            else "فایل جدیدی برای کپی وجود نداشت"
                        )
                    } else {
                        showUsbPrompt("فایلی با نام عددی مثل 1.jpg یا 1.mp4 پیدا نشد.")
                    }
                }
            } catch (e: Exception) {
                handler.post {
                    isImporting = false
                    loadPlaylist()
                    if (playlist.isNotEmpty()) {
                        showCurrentItem()
                        showToastMessage("فلش در دسترس نیست؛ محتوای ذخیره‌شده پخش می‌شود")
                    } else {
                        val prefix = if (automatic) "فلش در دسترس نیست یا پوشه پیدا نشد." else "خطا در خواندن فلش."
                        showUsbPrompt("$prefix ${e.localizedMessage ?: ""}")
                    }
                }
            }
        }
    }

    private fun copyFolderContents(sourceFolder: DocumentFile?, destinationFolder: File, extensions: String): Int {
        if (sourceFolder == null || !sourceFolder.isDirectory) return 0
        if (!destinationFolder.exists() && !destinationFolder.mkdirs()) {
            throw IllegalStateException("ساخت پوشه مقصد ناموفق بود: ${destinationFolder.name}")
        }

        var copied = 0
        val allowed = extensions.split(" ").toSet()
        for (source in sourceFolder.listFiles()) {
            if (!source.isFile) continue
            val name = source.name ?: continue
            val extension = name.substringAfterLast('.', "").lowercase()
            if (extension !in allowed) continue
            if (name.substringBeforeLast('.', "").toIntOrNull() == null) continue

            val destination = File(destinationFolder, name)
            val sourceSize = source.length()
            val sourceModified = source.lastModified()
            val unchanged = destination.exists() &&
                destination.length() == sourceSize &&
                (sourceModified <= 0L || destination.lastModified() >= sourceModified)
            if (unchanged) continue

            val temporary = File(destinationFolder, "$name.importing")
            try {
                val input = contentResolver.openInputStream(source.uri)
                    ?: throw IllegalStateException("خواندن فایل ممکن نیست: $name")
                input.use { inputStream ->
                    FileOutputStream(temporary).use { outputStream ->
                        inputStream.copyTo(outputStream)
                        outputStream.fd.sync()
                    }
                }
                if (destination.exists() && !destination.delete()) {
                    throw IllegalStateException("جایگزینی فایل ناموفق بود: $name")
                }
                if (!temporary.renameTo(destination)) {
                    throw IllegalStateException("ذخیره فایل ناموفق بود: $name")
                }
                if (sourceModified > 0L) destination.setLastModified(sourceModified)
                copied++
            } finally {
                if (temporary.exists()) temporary.delete()
            }
        }
        return copied
    }

    private fun showUsbPrompt(message: String) {
        handler.removeCallbacks(photoAdvance)
        detachVideoOutput()
        player?.pause()
        root.removeAllViews()

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(36, 28, 36, 28)
        }
        val messageView = TextView(this).apply {
            text = message
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            setPadding(12, 12, 12, 28)
        }
        val button = TextView(this).apply {
            text = "انتخاب پوشه فلش USB"
            textSize = 21f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(30, 18, 30, 18)
            background = GradientDrawable().apply {
                setColor(Color.rgb(30, 105, 190))
                cornerRadius = 14f
            }
            setOnClickListener { openUsbFolderPicker() }
        }
        panel.addView(messageView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        panel.addView(button, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.CENTER })
        root.addView(panel, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        button.requestFocus()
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
            text = message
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
            KeyEvent.KEYCODE_MENU -> {
                openUsbFolderPicker()
                return true
            }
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
        ioExecutor.shutdown()
        releasePlayer()
        super.onDestroy()
    }
}
