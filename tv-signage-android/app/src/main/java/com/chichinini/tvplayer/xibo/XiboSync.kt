package com.chichinini.tvplayer.xibo

import android.util.Log

/** One round of talking to the CMS: register, learn the schedule, download what is missing. */
class XiboSync(
    private val config: XiboConfig,
    private val library: XiboLibrary,
    private val status: XiboStatus
) {
    interface Listener {
        fun onStatus(message: String)
        fun onSchedule(schedule: Schedule)
        /** A file (or widget page) finished downloading; something waiting for content can retry. */
        fun onContentChanged()
    }

    private val client = XmdsClient(config)

    fun loadSavedSchedule(): Schedule? {
        val saved = library.file(SCHEDULE_FILE)
        if (!saved.isFile) return null
        return try {
            XiboParsers.parseSchedule(saved.readText(Charsets.UTF_8), config.timezone)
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
            status.state = XiboStatus.State.ERROR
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
        val settings = XiboParsers.parseDisplaySettings(client.registerDisplay())
        status.lastContactMs = System.currentTimeMillis()
        if (settings.code != "READY") {
            Log.w(TAG, "display not ready: ${settings.code} ${settings.message}")
            val text = "Waiting for authorisation in the CMS (${settings.code}): ${settings.message}"
            status.state = XiboStatus.State.WAITING_AUTHORISATION
            status.message = text
            listener.onStatus(text)
            return Outcome.NOT_READY
        }
        status.state = XiboStatus.State.CONNECTED
        status.message = ""
        settings.timezone?.let { config.timezone = it }
        settings.collectIntervalSec?.let { config.collectIntervalSec = it }

        val files = XiboParsers.parseRequiredFiles(client.requiredFiles())
        val scheduleXml = client.schedule()
        library.file(SCHEDULE_FILE).writeText(scheduleXml, Charsets.UTF_8)
        listener.onSchedule(XiboParsers.parseSchedule(scheduleXml, config.timezone))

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

    /** HTML widgets (text, image elements...) are rendered by the CMS; keep a local copy of each page. */
    private fun fetchResource(entry: RequiredFile, listener: Listener): Boolean {
        return try {
            val layoutFile = library.file("${entry.layoutId}.xlf")
            val region = if (layoutFile.isFile) {
                XiboParsers.parseLayout(layoutFile.readText(Charsets.UTF_8))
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
            true
        } catch (e: Exception) {
            Log.e(TAG, "widget page ${entry.layoutId}/${entry.regionId}/${entry.mediaId} failed: ${e.message}")
            status.addError("Widget page ${entry.layoutId}/${entry.regionId}/${entry.mediaId} failed: ${e.message}")
            false
        }
    }

    companion object {
        private const val TAG = "XIBO_SYNC"
        private const val SCHEDULE_FILE = "schedule.xml"

        fun resourceFileName(layoutId: String, regionId: String, mediaId: String) =
            "resource_${layoutId}_${regionId}_${mediaId}.html"
    }
}
