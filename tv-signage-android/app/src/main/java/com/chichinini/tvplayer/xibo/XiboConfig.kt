package com.chichinini.tvplayer.xibo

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
class XiboConfig(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("xibo_config", Context.MODE_PRIVATE)

    var cmsUrl: String
        get() = (prefs.getString("cms_url", null) ?: BuildConfig.DEFAULT_CMS_URL).trim().trimEnd('/')
        set(value) = prefs.edit().putString("cms_url", value.trim().trimEnd('/')).apply()

    var cmsKey: String
        get() = (prefs.getString("cms_key", null) ?: BuildConfig.DEFAULT_CMS_KEY).trim()
        set(value) = prefs.edit().putString("cms_key", value.trim()).apply()

    var displayName: String
        get() = prefs.getString("display_name", null) ?: "TV Signage Player"
        set(value) = prefs.edit().putString("display_name", value.trim()).apply()

    /** Time zone reported by the CMS; schedule times are expressed in it. */
    var timezone: String
        get() = prefs.getString("timezone", null) ?: java.util.TimeZone.getDefault().id
        set(value) = prefs.edit().putString("timezone", value).apply()

    /** Seconds between CMS checks (the CMS "collect interval"). */
    var collectIntervalSec: Int
        get() = prefs.getInt("collect_interval", 300).coerceIn(30, 3600)
        set(value) = prefs.edit().putInt("collect_interval", value).apply()

    val isConfigured: Boolean get() = cmsUrl.isNotBlank() && cmsKey.isNotBlank()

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
