package com.chichinini.tvplayer

import android.app.Activity
import android.graphics.Color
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
import java.io.File

class MainActivity : Activity() {

    private data class MediaEntry(val file: File, val isVideo: Boolean, val order: Int)

    private lateinit var root: FrameLayout
    private val handler = Handler(Looper.getMainLooper())
    private val photoDurationMs = 2_000L

    private var playlist: List<MediaEntry> = emptyList()
    private var currentIndex = 0
    private var player: ExoPlayer? = null
    private var videoTexture: TextureView? = null

    private val photoAdvance = Runnable { nextItem() }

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
        if (playlist.isEmpty()) {
            showMessage("فایلی برای پخش پیدا نشد\nمسیر: TVSignage/Images و TVSignage/Videos")
        } else {
            showCurrentItem()
        }
    }

    private fun loadPlaylist() {
        val baseDir = getExternalFilesDir(null) ?: return
        val mediaDir = File(baseDir, "TVSignage")
        val imagesDir = File(mediaDir, "Images")
        val videosDir = File(mediaDir, "Videos")

        val images = imagesDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in listOf("jpg", "jpeg", "png", "webp") }
            ?.mapNotNull { file ->
                file.nameWithoutExtension.toIntOrNull()?.let { MediaEntry(file, false, it) }
            }.orEmpty()

        val videos = videosDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in listOf("mp4", "m4v", "3gp", "mkv") }
            ?.mapNotNull { file ->
                file.nameWithoutExtension.toIntOrNull()?.let { MediaEntry(file, true, it) }
            }.orEmpty()

        playlist = (images + videos).sortedWith(
            compareBy<MediaEntry> { it.order }.thenBy { it.isVideo }
        )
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
                if (playbackState == Player.STATE_ENDED && player === exoPlayer) {
                    nextItem()
                }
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
        if (oldTexture != null && currentPlayer != null) {
            currentPlayer.clearVideoTextureView(oldTexture)
        }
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
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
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
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            handler.postDelayed(photoAdvance, photoDurationMs)
        }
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

    private fun showMessage(message: String) {
        root.removeAllViews()
        val text = TextView(this).apply {
            textSize = 24f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            text = message
        }
        root.addView(text, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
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
        releasePlayer()
        super.onDestroy()
    }
}
