package com.chichinini.tvplayer.mcast

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory

/** One entry of the CMS RequiredFiles answer. */
data class RequiredFile(
    val type: String,        // layout | media | dependency | resource
    val id: String,
    val size: Long,
    val md5: String,
    val saveAs: String,
    val path: String,        // signed download URL (download="http")
    val download: String,
    val layoutId: String,    // only for type=resource
    val regionId: String,
    val mediaId: String
)

data class ScheduledLayout(
    val layoutId: Int,
    val fromMillis: Long,
    val toMillis: Long,
    val priority: Int,
    val durationSec: Int
)

data class Schedule(
    val layouts: List<ScheduledLayout>,
    val defaultLayoutId: Int?,
    val defaultDurationSec: Int,
    /** "Overlay Layout" events: layouts shown on top of whatever is playing. */
    val overlays: List<ScheduledLayout> = emptyList()
)

data class DisplaySettings(
    val code: String,        // READY | ADDED | WAITING ...
    val message: String,
    val timezone: String?,
    val collectIntervalSec: Int?,
    val newCmsAddress: String? = null,
    val newCmsKey: String? = null,
    val screenShotRequested: Boolean = false,
    val xmrWebSocketAddress: String? = null,
    val xmrCmsKey: String? = null
)

data class XlfMedia(
    val id: String,
    val type: String,        // image | video | global | ...
    val render: String,      // native | html
    val durationSec: Int,
    val useDuration: Boolean,
    val options: Map<String, String>
)

data class XlfRegion(
    val id: String,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val media: List<XlfMedia>
)

data class XlfLayout(
    val width: Int,
    val height: Int,
    val bgColor: String,
    val regions: List<XlfRegion>
)

object McastParsers {

    private fun parse(xml: String): Element {
        val builder = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
        return builder.parse(InputSource(StringReader(xml))).documentElement
    }

    private fun Element.kids(): List<Element> {
        val out = ArrayList<Element>()
        val nodes = childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node is Element) out.add(node)
        }
        return out
    }

    private fun Element.name(): String = localName ?: tagName

    private fun Element.attr(name: String): String = getAttribute(name) ?: ""

    fun parseDisplaySettings(xml: String): DisplaySettings {
        val root = parse(xml)
        fun text(name: String): String? =
            root.kids().firstOrNull { it.name() == name }?.textContent?.trim()?.ifBlank { null }
        val interval = text("collectInterval")?.toIntOrNull()
        return DisplaySettings(
            code = root.attr("code"),
            message = root.attr("message"),
            timezone = root.attr("timezone").ifBlank { null },
            collectIntervalSec = interval,
            newCmsAddress = text("newCmsAddress"),
            newCmsKey = text("newCmsKey"),
            screenShotRequested = text("screenShotRequested") == "1",
            xmrWebSocketAddress = text("xmrWebSocketAddress"),
            xmrCmsKey = text("xmrCmsKey")
        )
    }

    /** Names of library files the CMS wants removed (`<purge><item storedAs="..."/></purge>`). */
    fun parsePurgeList(xml: String): List<String> {
        val result = ArrayList<String>()
        for (purge in parse(xml).kids().filter { it.name() == "purge" }) {
            for (item in purge.kids()) {
                val name = item.attr("storedAs").ifBlank { item.attr("saveAs") }
                if (name.isNotBlank()) result.add(name)
            }
        }
        return result
    }

    fun parseRequiredFiles(xml: String): List<RequiredFile> =
        parse(xml).kids().filter { it.name() == "file" }.map {
            RequiredFile(
                type = it.attr("type"),
                id = it.attr("id"),
                size = it.attr("size").toLongOrNull() ?: 0L,
                md5 = it.attr("md5"),
                saveAs = it.attr("saveAs"),
                path = it.attr("path"),
                download = it.attr("download"),
                layoutId = it.attr("layoutid"),
                regionId = it.attr("regionid"),
                mediaId = it.attr("mediaid")
            )
        }

    fun parseSchedule(xml: String, timezoneId: String): Schedule {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone(timezoneId)
        }
        fun time(text: String, fallback: Long): Long =
            try { format.parse(text)?.time ?: fallback } catch (e: Exception) { fallback }

        val layouts = ArrayList<ScheduledLayout>()
        val overlays = ArrayList<ScheduledLayout>()
        var defaultId: Int? = null
        var defaultDuration = 10
        for (el in parse(xml).kids()) {
            when (el.name()) {
                "layout" -> {
                    val id = el.attr("file").toIntOrNull() ?: continue
                    layouts.add(
                        ScheduledLayout(
                            layoutId = id,
                            fromMillis = time(el.attr("fromdt"), 0L),
                            toMillis = time(el.attr("todt"), Long.MAX_VALUE),
                            priority = el.attr("priority").toIntOrNull() ?: 0,
                            durationSec = el.attr("duration").toIntOrNull()?.takeIf { it > 0 } ?: 10
                        )
                    )
                }
                "overlays" -> {
                    for (item in el.kids()) {
                        if (item.name() != "overlay") continue
                        val id = item.attr("file").toIntOrNull() ?: continue
                        overlays.add(
                            ScheduledLayout(
                                layoutId = id,
                                fromMillis = time(item.attr("fromdt"), 0L),
                                toMillis = time(item.attr("todt"), Long.MAX_VALUE),
                                priority = item.attr("priority").toIntOrNull() ?: 0,
                                durationSec = item.attr("duration").toIntOrNull()?.takeIf { it > 0 } ?: 10
                            )
                        )
                    }
                }
                "default" -> {
                    defaultId = el.attr("file").toIntOrNull()
                    defaultDuration = el.attr("duration").toIntOrNull()?.takeIf { it > 0 } ?: 10
                }
            }
        }
        return Schedule(layouts, defaultId, defaultDuration, overlays)
    }

    fun parseLayout(xml: String): XlfLayout {
        val root = parse(xml)
        val regions = root.kids().filter { it.name() == "region" }.map { region ->
            val media = region.kids().filter { it.name() == "media" }.map { m ->
                val options = HashMap<String, String>()
                m.kids().firstOrNull { it.name() == "options" }?.kids()?.forEach {
                    options[it.name()] = it.textContent.orEmpty().trim()
                }
                XlfMedia(
                    id = m.attr("id"),
                    type = m.attr("type"),
                    render = m.attr("render"),
                    durationSec = m.attr("duration").toIntOrNull() ?: 0,
                    useDuration = m.attr("useDuration") == "1",
                    options = options
                )
            }
            XlfRegion(
                id = region.attr("id"),
                left = region.attr("left").toDoubleOrNull()?.toInt() ?: 0,
                top = region.attr("top").toDoubleOrNull()?.toInt() ?: 0,
                width = region.attr("width").toDoubleOrNull()?.toInt() ?: 0,
                height = region.attr("height").toDoubleOrNull()?.toInt() ?: 0,
                media = media
            )
        }
        return XlfLayout(
            width = root.attr("width").toIntOrNull() ?: 1920,
            height = root.attr("height").toIntOrNull() ?: 1080,
            bgColor = root.attr("bgcolor").ifBlank { "#000000" },
            regions = regions
        )
    }
}
