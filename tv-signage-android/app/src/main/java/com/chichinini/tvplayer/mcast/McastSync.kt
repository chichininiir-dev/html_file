package com.chichinini.tvplayer.mcast

import android.util.Log

/** One round of talking to the CMS: register, learn the schedule, download what is missing. */
class McastSync(
    private val config: McastConfig,
    private val library: McastLibrary,
    private val status: McastStatus
) {
    interface Listener {
        fun onStatus(message: String)
        fun onSchedule(schedule: Schedule)
        /** A file (or widget page) finished downloading; something waiting for content can retry. */
        fun onContentChanged()
        /** The CMS asked for a screenshot ("Request Screen Shot"); answer with [McastSync.submitScreenShot]. */
        fun onScreenShotRequested()
        /** Where to open the push channel (empty when the CMS has none configured). */
        fun onXmrSettings(address: String?, key: String?)
    }

    private val client = XmdsClient(config)

    fun loadSavedSchedule(): Schedule? {
        val saved = library.file(SCHEDULE_FILE)
        if (!saved.isFile) return null
        return try {
            McastParsers.parseSchedule(saved.readText(Charsets.UTF_8), config.timezone)
        } catch (e: Exception) {
            Log.w(TAG, "saved schedule unreadable: ${e.message}")
            null
        }
    }

    enum class Outcome { OK, NOT_READY, FAILED }

    /** Never throws; problems are reported through [Listener.onStatus] and the log. */
    fun run(listener: Listener): Outcome {
        status.syncing = true
        status.lastAttemptMs = System.currentTimeMillis()
        return try {
            sync(listener)
        } catch (e: Exception) {
            Log.e(TAG, "sync failed", e)
            val text = "Cannot reach the CMS: ${e.message}"
            status.state = McastStatus.State.ERROR
            status.message = text
            status.addError(text)
            listener.onStatus(text)
            Outcome.FAILED
        } finally {
            status.syncing = false
            status.downloading = null
        }
    }

    private fun sync(listener: Listener): Outcome {
        val settings = McastParsers.parseDisplaySettings(client.registerDisplay())
        status.lastContactMs = System.currentTimeMillis()
        if (settings.code != "READY") {
            Log.w(TAG, "display not ready: ${settings.code} ${settings.message}")
            val text = "Waiting for authorisation in the CMS (${settings.code}): ${settings.message}"
            status.state = McastStatus.State.WAITING_AUTHORISATION
            status.message = text
            listener.onStatus(text)
            return Outcome.NOT_READY
        }
        // "Transfer to another CMS": the CMS hands out the new address and key.
        if (!settings.newCmsAddress.isNullOrBlank()) {
            val text = "Moving to another CMS: ${settings.newCmsAddress}"
            Log.w(TAG, text)
            config.cmsUrl = settings.newCmsAddress
            settings.newCmsKey?.let { config.cmsKey = it }
            status.state = McastStatus.State.CONNECTING
            status.message = text
            status.addError(text)
            listener.onStatus(text)
            return Outcome.NOT_READY
        }
        status.state = McastStatus.State.CONNECTED
        status.message = ""
        listener.onXmrSettings(settings.xmrWebSocketAddress, settings.xmrCmsKey)
        settings.timezone?.let { config.timezone = it }
        settings.collectIntervalSec?.let { config.collectIntervalSec = it }

        val requiredXml = client.requiredFiles()
        val files = McastParsers.parseRequiredFiles(requiredXml)
        purge(McastParsers.parsePurgeList(requiredXml), listener)
        val scheduleXml = client.schedule()
        library.file(SCHEDULE_FILE).writeText(scheduleXml, Charsets.UTF_8)
        listener.onSchedule(McastParsers.parseSchedule(scheduleXml, config.timezone))

        var failures = 0
        fun fetch(entry: RequiredFile) {
            if (entry.download != "http" || entry.path.isBlank() || entry.saveAs.isBlank()) return
            if (library.isUpToDate(entry)) return
            try {
                Log.i(TAG, "downloading ${entry.saveAs} (${entry.size} bytes)")
                status.downloading = "${entry.saveAs} (${entry.size / 1024} KB)"
                library.download(entry)
                Log.i(TAG, "downloaded ${entry.saveAs}")
                listener.onContentChanged()
            } catch (e: Exception) {
                failures++
                Log.e(TAG, "download of ${entry.saveAs} failed: ${e.message}")
                status.addError("Download of ${entry.saveAs} failed: ${e.message}")
            } finally {
                status.downloading = null
            }
        }

        // Small things first so layouts can start as early as possible; big videos last.
        files.filter { it.type == "layout" }.forEach { fetch(it) }
        files.filter { it.type == "dependency" }.forEach { fetch(it) }
        files.filter { it.type == "resource" }.forEach {
            if (!fetchResource(it, listener)) failures++
        }
        files.filter { it.type == "media" }.sortedBy { it.size }.forEach { fetch(it) }

        reportToCms(files)
        if (settings.screenShotRequested) listener.onScreenShotRequested()

        if (failures == 0) {
            status.lastFullSyncMs = System.currentTimeMillis()
            status.message = ""
            listener.onStatus("Sync complete")
            return Outcome.OK
        }
        status.message = "$failures file(s) could not be downloaded; will retry"
        listener.onStatus(status.message)
        return Outcome.FAILED
    }

    /** "Purge All": forget every downloaded file; the next sync downloads everything again. */
    fun purgeAll() {
        library.dir.listFiles()?.forEach { if (it.isFile && it.name != SCHEDULE_FILE) it.delete() }
        Log.i(TAG, "library purged")
    }

    /** Removes files the CMS no longer wants (it lists them in RequiredFiles). */
    private fun purge(names: List<String>, listener: Listener) {
        var removed = false
        for (name in names) {
            // Only plain file names inside the library; never follow a path.
            if (name.contains('/') || name.contains('\\') || name == SCHEDULE_FILE) continue
            val target = library.file(name)
            if (target.isFile && target.delete()) {
                Log.i(TAG, "purged $name")
                removed = true
            }
        }
        if (removed) listener.onContentChanged()
    }

    /** Status, file inventory and recent errors for the CMS Displays page. Failures here are not fatal. */
    private fun reportToCms(files: List<RequiredFile>) {
        try {
            val json = org.json.JSONObject()
                .put("currentLayoutId", status.currentLayoutId)
                .put("availableSpace", DeviceInfo.availableSpaceBytes(library.dir))
                .put("totalSpace", DeviceInfo.totalSpaceBytes(library.dir))
                .put("deviceName", config.displayName.ifBlank { "MCAST" })
                .put("timeZone", config.timezone)
                .put("lastCommandSuccess", status.lastCommandOk)
            client.notifyStatus(json.toString())

            val now = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            val xml = StringBuilder("<files>")
            for (entry in files) {
                if (entry.type != "layout" && entry.type != "media") continue
                val local = library.file(entry.saveAs)
                val complete = local.isFile && local.length() == entry.size
                xml.append("<file type=\"").append(entry.type).append("\" id=\"").append(entry.id)
                    .append("\" complete=\"").append(if (complete) 1 else 0)
                    .append("\" md5=\"").append(entry.md5)
                    .append("\" lastChecked=\"").append(now).append("\"/>")
            }
            xml.append("</files>")
            client.mediaInventory(xml.toString())
        } catch (e: Exception) {
            Log.w(TAG, "status report failed: ${e.message}")
        }
        sendLogs()
    }

    private fun sendLogs() {
        try {
            val fresh = status.recentErrors().filter { it.timeMs > status.logsSentUntilMs }
            if (fresh.isEmpty()) return
            val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            val xml = StringBuilder("<logs>")
            for (entry in fresh.reversed()) {
                xml.append("<log date=\"").append(format.format(java.util.Date(entry.timeMs)))
                    .append("\" category=\"error\" type=\"PLAYER\" message=\"")
                    .append(entry.message.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"))
                    .append("\"/>")
            }
            xml.append("</logs>")
            client.submitLog(xml.toString())
            status.logsSentUntilMs = fresh.maxOf { it.timeMs }
        } catch (e: Exception) {
            Log.w(TAG, "log upload failed: ${e.message}")
        }
    }

    /** Sends a screenshot (PNG bytes) to the CMS. Call from the sync thread. */
    fun submitScreenShot(png: ByteArray) {
        try {
            client.submitScreenShot(android.util.Base64.encodeToString(png, android.util.Base64.NO_WRAP))
            Log.i(TAG, "screenshot sent (${png.size} bytes)")
        } catch (e: Exception) {
            Log.w(TAG, "screenshot upload failed: ${e.message}")
            status.addError("Screenshot upload failed: ${e.message}")
        }
    }

    /** HTML widgets (text, image elements...) are rendered by the CMS; keep a local copy of each page. */
    private fun fetchResource(entry: RequiredFile, listener: Listener): Boolean {
        return try {
            val layoutFile = library.file("${entry.layoutId}.xlf")
            val region = if (layoutFile.isFile) {
                McastParsers.parseLayout(layoutFile.readText(Charsets.UTF_8))
                    .regions.firstOrNull { it.id == entry.regionId }
            } else {
                null
            }
            val viewPortWidth = region?.width?.takeIf { it > 0 } ?: 1920
            val html = client.getResource(entry.layoutId, entry.regionId, entry.mediaId)
                .replace("[[ViewPortWidth]]", viewPortWidth.toString())
            val target = library.file(resourceFileName(entry.layoutId, entry.regionId, entry.mediaId))
            if (!target.isFile || target.readText(Charsets.UTF_8) != html) {
                target.writeText(html, Charsets.UTF_8)
                Log.i(TAG, "widget page saved: ${target.name}")
                listener.onContentChanged()
            }
            warnAboutMissingScripts(target, html)
            true
        } catch (e: Exception) {
            Log.e(TAG, "widget page ${entry.layoutId}/${entry.regionId}/${entry.mediaId} failed: ${e.message}")
            status.addError("Widget page ${entry.layoutId}/${entry.regionId}/${entry.mediaId} failed: ${e.message}")
            false
        }
    }

    /** Widget pages load helper scripts (pdf.worker.js...) from the library; note when one is not there. */
    private fun warnAboutMissingScripts(page: java.io.File, html: String) {
        for (match in Regex("src=\"([A-Za-z0-9_.\\-]+\\.js)\"").findAll(html)) {
            val script = match.groupValues[1]
            if (!library.file(script).isFile) {
                val text = "${page.name} needs $script, which the CMS did not provide"
                Log.w(TAG, text)
                if (status.recentErrors().none { it.message == text }) status.addError(text)
            }
        }
    }

    companion object {
        private const val TAG = "MCAST_SYNC"
        private const val SCHEDULE_FILE = "schedule.xml"

        fun resourceFileName(layoutId: String, regionId: String, mediaId: String) =
            "resource_${layoutId}_${regionId}_${mediaId}.html"
    }
}
