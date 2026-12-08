package com.chichinini.tvplayer.mcast

import android.content.Context
import android.provider.Settings
import com.chichinini.tvplayer.BuildConfig
import java.security.MessageDigest
import java.util.UUID

/**
 * CMS connection settings and this device's identity.
 *
 * The CMS address and key default to the values in local.properties (cms.url / cms.key, not committed
 * to git); they can be changed at run time (menu key, or intent extras) and are then stored here.
 */
class McastConfig(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("xibo_config", Context.MODE_PRIVATE)

    init {
        // Players installed before registration became manual already have an identity: keep them registered.
        if (!prefs.contains("migrated")) {
            val editor = prefs.edit().putBoolean("migrated", true)
            if (prefs.contains("hardware_key")) editor.putBoolean("enrolled", true)
            editor.apply()
        }
    }

    /** True once the user has registered this display with the Register button in the settings screen. */
    var isEnrolled: Boolean
        get() = prefs.getBoolean("enrolled", false)
        set(value) = prefs.edit().putBoolean("enrolled", value).apply()

    /** Legacy (unused): the MAC address is always read from the TV. */
    var macOverride: String
        get() = prefs.getString("mac_override", null) ?: ""
        set(value) = prefs.edit().putString("mac_override", value).apply()

    /** The MAC address reported to the CMS. */
    fun macAddress(): String = DeviceInfo.macAddress()

    /** How the screen is mounted: 0 = normal, 90 = rotated clockwise, 180 = upside down, 270 = counter-clockwise. */
    var orientation: Int
        get() = prefs.getInt("orientation", 0).let { if (it == 90 || it == 180 || it == 270) it else 0 }
        set(value) = prefs.edit().putInt("orientation", value).apply()

    var cmsUrl: String
        get() = (prefs.getString("cms_url", null) ?: BuildConfig.DEFAULT_CMS_URL).trim().trimEnd('/')
        set(value) = prefs.edit().putString("cms_url", value.trim().trimEnd('/')).apply()

    /**
     * Folder with version.json and the APK for in-app updates. Empty = "<CMS address>/player".
     * Default can be set with update.url in local.properties.
     */
    var updateUrl: String
        get() = (prefs.getString("update_url", null) ?: BuildConfig.DEFAULT_UPDATE_URL).trim().trimEnd('/')
        set(value) = prefs.edit().putString("update_url", value.trim().trimEnd('/')).apply()

    var cmsKey: String
        get() = (prefs.getString("cms_key", null) ?: BuildConfig.DEFAULT_CMS_KEY).trim()
        set(value) = prefs.edit().putString("cms_key", value.trim()).apply()

    var displayName: String
        get() = prefs.getString("display_name", null) ?: ""
        set(value) = prefs.edit().putString("display_name", value.trim()).apply()

    /** Time zone reported by the CMS; schedule times are expressed in it. */
    var timezone: String
        get() = prefs.getString("timezone", null) ?: java.util.TimeZone.getDefault().id
        set(value) = prefs.edit().putString("timezone", value).apply()

    /** Seconds between CMS checks (the CMS "collect interval"). */
    var collectIntervalSec: Int
        get() = prefs.getInt("collect_interval", 300).coerceIn(30, 3600)
        set(value) = prefs.edit().putInt("collect_interval", value).apply()

    /** The player talks to the CMS only after the user registered it (Register button in settings). */
    val isConfigured: Boolean get() = isEnrolled && cmsUrl.isNotBlank() && cmsKey.isNotBlank()

    /**
     * Stable id that identifies this TV as one Display in the CMS. It is created once and kept;
     * uninstalling the app (or clearing its data) makes the CMS see a new display.
     */
    val hardwareKey: String
        get() {
            prefs.getString("hardware_key", null)?.let { return it }
            val androidId = try {
                Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
            } catch (e: Exception) {
                ""
            }
            val key = md5Hex("$androidId|${UUID.randomUUID()}|${appContext.packageName}")
            prefs.edit().putString("hardware_key", key).apply()
            return key
        }

    private fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
