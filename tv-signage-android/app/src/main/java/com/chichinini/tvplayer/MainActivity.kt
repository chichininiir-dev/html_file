package com.chichinini.tvplayer

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent

class MainActivity : Activity() {
    private lateinit var root: FrameLayout
    private lateinit var title: TextView
    private var currentSlide = 0

    private val slides = listOf(
        "نمونه پخش آفلاین\nاسلاید ۱",
        "TV Signage Player\nاسلاید ۲",
        "آماده اتصال به محتوای واقعی\nاسلاید ۳"
    )

    private val backgrounds = listOf(
        Color.rgb(25, 70, 125),
        Color.rgb(30, 115, 85),
        Color.rgb(110, 55, 125)
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )

        root = FrameLayout(this)
        title = TextView(this).apply {
            textSize = 34f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        root.addView(title, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        root.setOnClickListener { nextSlide() }
        setContentView(root)
        showSlide()
    }

    private fun showSlide() {
        title.text = slides[currentSlide]
        root.setBackgroundColor(backgrounds[currentSlide])
    }

    private fun nextSlide() {
        currentSlide = (currentSlide + 1) % slides.size
        showSlide()
    }

    private fun previousSlide() {
        currentSlide = (currentSlide - 1 + slides.size) % slides.size
        showSlide()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_NEXT -> { nextSlide(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { previousSlide(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }
}
