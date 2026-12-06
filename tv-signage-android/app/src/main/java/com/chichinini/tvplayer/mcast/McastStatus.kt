package com.chichinini.tvplayer.mcast

import android.content.Context
import android.os.StatFs
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/** What the status screen shows about the connection to the CMS; written by the sync thread. */
class McastStatus(context: Context) {
    enum class State { NOT_CONFIGURED, CONNECTING, WAITING_AUTHORISATION, CONNECTED, ERROR }

    class ErrorEntry(val timeMs: Long, val message: String)

    private val prefs = context.applicationContext.getSharedPreferences("xibo_status", Context.MODE_PRIVATE)

    @Volatile var state: State = State.NOT_CONFIGURED
    @Volatile var message: String = ""
    @Volatile var syncing: Boolean = false
    @Volatile var lastAttemptMs: Long = 0L
    @Volatile var nextCheckMs: Long = 0L
    @Volatile var downloading: String? = null
    @Volatile var currentLayout: String = ""
    @Volatile var currentLayoutId: Int = 0

    /** State of the push channel from the CMS (XMR), as text for the status screen. */
    @Volatile var xmrState: String = "not started"

    /** Whether the last command from the CMS could be carried out (reported to the CMS). */
    @Volatile var lastCommandOk: Boolean = true

    /** Last command received from the CMS (Collect Now, Purge All...), shown on the status screen. */
    @Volatile var lastCommand: String = prefs.getString("last_command", "") ?: ""
    @Volatile var lastCommandMs: Long = prefs.getLong("last_command_time", 0L)

    fun commandReceived(name: String) {
        lastCommand = name
        lastCommandMs = System.currentTimeMillis()
        prefs.edit().putString("last_command", name).putLong("last_command_time", lastCommandMs).apply()
    }

    /** Errors newer than this have already been sent to the CMS log. */
    @Volatile var logsSentUntilMs: Long = 0L

    /** Last time the CMS answered at all. */
    @Volatile var lastContactMs: Long = prefs.getLong("last_contact", 0L)
        set(value) {
            field = value
            prefs.edit().putLong("last_contact", value).apply()
        }

    /** Last time a whole sync finished without any failed download. */
    @Volatile var lastFullSyncMs: Long = prefs.getLong("last_full_sync", 0L)
        set(value) {
            field = value
            prefs.edit().putLong("last_full_sync", value).apply()
        }

    private val errors = ArrayList<ErrorEntry>()

    fun addError(text: String) {
        synchronized(errors) {
            errors.add(0, ErrorEntry(System.currentTimeMillis(), text))
            while (errors.size > MAX_ERRORS) errors.removeAt(errors.size - 1)
        }
    }

    fun recentErrors(): List<ErrorEntry> = synchronized(errors) { ArrayList(errors) }

    companion object {
        private const val MAX_ERRORS = 20
    }
}

object DeviceInfo {
    /** IPv4 addresses of the active network interfaces, e.g. "wlan0: 192.168.1.20". */
    fun ipAddresses(): List<String> {
        val result = ArrayList<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (network in interfaces.toList()) {
                if (!network.isUp || network.isLoopback) continue
                for (address in network.inetAddresses.toList()) {
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        result.add("${network.name}: ${address.hostAddress}")
                    }
                }
            }
        } catch (e: Exception) {
            // no address information available
        }
        return result
    }

    /**
     * Real hardware address of the Ethernet or Wi-Fi interface (needed for Wake on LAN in the CMS).
     * Newer Android versions hide it from apps; then a placeholder is reported.
     */
    fun macAddress(): String {
        // Interfaces that are up and have an IPv4 address; wired ones first (Wake on LAN works best on Ethernet).
        val candidates = ArrayList<String>()
        try {
            val all = NetworkInterface.getNetworkInterfaces()
            while (all != null && all.hasMoreElements()) {
                val nic = all.nextElement()
                if (nic.isLoopback || !nic.isUp) continue
                if (nic.inetAddresses.toList().any { it is Inet4Address }) candidates.add(nic.name)
            }
        } catch (e: Exception) {
            // fall back to the usual names below
        }
        for (name in listOf("eth0", "wlan0")) if (name !in candidates) candidates.add(name)
        candidates.sortBy { if (it.startsWith("eth")) 0 else if (it.startsWith("wlan")) 1 else 2 }
        for (name in candidates) {
            val mac = try {
                NetworkInterface.getByName(name)?.hardwareAddress?.joinToString(":") { "%02x".format(it) }
            } catch (e: Exception) {
                null
            } ?: try {
                File("/sys/class/net/$name/address").takeIf { it.isFile }?.readText()?.trim()
            } catch (e: Exception) {
                null
            }
            if (!mac.isNullOrBlank() && mac != "02:00:00:00:00:00" && mac != "00:00:00:00:00:00") return mac
        }
        return "00:00:00:00:00:00"
    }

    fun totalSpaceBytes(dir: File): Long = try { StatFs(dir.absolutePath).totalBytes } catch (e: Exception) { 0L }

    fun availableSpaceBytes(dir: File): Long = try { StatFs(dir.absolutePath).availableBytes } catch (e: Exception) { 0L }

    fun freeSpace(dir: File): String = try {
        val stat = StatFs(dir.absolutePath)
        formatBytes(stat.availableBytes) + " free of " + formatBytes(stat.totalBytes)
    } catch (e: Exception) {
        "unknown"
    }

    fun directorySize(dir: File): String {
        var total = 0L
        dir.listFiles()?.forEach { if (it.isFile) total += it.length() }
        return formatBytes(total)
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.0f MB", bytes / (1024.0 * 1024))
        else -> "$bytes B"
    }
}
