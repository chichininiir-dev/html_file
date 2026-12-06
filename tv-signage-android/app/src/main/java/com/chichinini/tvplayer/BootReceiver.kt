package com.chichinini.tvplayer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return

        // Android 10+ does not let an app start an Activity from the background (such as from
        // this receiver) unless the app is allowed to draw over other apps. Android 7-9 allow it
        // without any permission.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !Settings.canDrawOverlays(context)) {
            Log.w(
                "TV_BOOT",
                "Auto-start after boot needs the 'display over other apps' permission. " +
                    "Grant it with: adb shell appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow"
            )
            return
        }

        val launchIntent = Intent(context, com.chichinini.tvplayer.mcast.McastActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(launchIntent)
    }
}
