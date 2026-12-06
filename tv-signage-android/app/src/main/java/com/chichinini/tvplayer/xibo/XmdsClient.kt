package com.chichinini.tvplayer.xibo

import android.os.Build
import com.chichinini.tvplayer.BuildConfig
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory

class XmdsException(message: String) : Exception(message)

/** Minimal client for the Xibo CMS SOAP service (XMDS, schema version 7 = CMS 4.x players). */
class XmdsClient(private val config: XiboConfig) {

    fun registerDisplay(): String = call(
        "RegisterDisplay",
        linkedMapOf(
            "serverKey" to config.cmsKey,
            "hardwareKey" to config.hardwareKey,
            "displayName" to config.displayName.ifBlank { "mcast" },
            "clientType" to "android",
            "clientVersion" to BuildConfig.VERSION_NAME,
            "clientCode" to CLIENT_CODE,
            "operatingSystem" to "Android ${Build.VERSION.RELEASE}",
            "macAddress" to DeviceInfo.macAddress(),
            // The CMS only offers the WebSocket push channel to Android players of version code 408+.
            "xmrChannel" to config.hardwareKey,
            "xmrPubKey" to "",
            // This is not one of Xibo's commercially licensed players.
            "licenceResult" to "notApplicable"
        )
    )

    fun requiredFiles(): String = call("RequiredFiles", base())

    fun schedule(): String = call("Schedule", base())

    fun getResource(layoutId: String, regionId: String, mediaId: String): String {
        val params = base()
        params["layoutId"] = layoutId
        params["regionId"] = regionId
        params["mediaId"] = mediaId
        return call("GetResource", params)
    }

    /** Tells the CMS what is on screen and how much space is left (shown in the Displays grid). */
    fun notifyStatus(statusJson: String): String {
        val params = base()
        params["status"] = statusJson
        return call("NotifyStatus", params)
    }

    /** Lists the files held locally, so the CMS can show what is downloaded. */
    fun mediaInventory(inventoryXml: String): String {
        val params = base()
        params["mediaInventory"] = inventoryXml
        return call("MediaInventory", params)
    }

    fun submitLog(logXml: String): String {
        val params = base()
        params["logXml"] = logXml
        return call("SubmitLog", params)
    }

    /** [pngBase64] is sent as xsd:base64Binary, as the CMS expects. */
    fun submitScreenShot(pngBase64: String): String {
        val params = base()
        params["screenShot"] = pngBase64
        return call("SubmitScreenShot", params, mapOf("screenShot" to "xsd:base64Binary"))
    }

    companion object {
        /** Reported client code; 408 is the first Android version that uses XMR over WebSocket. */
        const val CLIENT_CODE = "408"
    }

    private fun base(): LinkedHashMap<String, String> = linkedMapOf(
        "serverKey" to config.cmsKey,
        "hardwareKey" to config.hardwareKey
    )

    private fun call(method: String, params: Map<String, String>, types: Map<String, String> = emptyMap()): String {
        val body = StringBuilder()
        for ((name, value) in params) {
            body.append('<').append(name).append(" xsi:type=\"").append(types[name] ?: "xsd:string").append("\">")
                .append(escape(value))
                .append("</").append(name).append('>')
        }
        val envelope = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<soap:Envelope xmlns:soap=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "xmlns:soapenc=\"http://schemas.xmlsoap.org/soap/encoding/\" xmlns:tns=\"urn:xmds\" " +
            "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\">" +
            "<soap:Body soap:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<tns:$method>$body</tns:$method></soap:Body></soap:Envelope>"

        val url = URL("${config.cmsUrl}/xmds.php?v=7&method=$method")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("Content-Type", "text/xml; charset=utf-8")
            setRequestProperty("SOAPAction", "urn:xmds#$method")
        }
        try {
            connection.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return parseResponse(method, code, text)
        } finally {
            connection.disconnect()
        }
    }

    private fun parseResponse(method: String, httpCode: Int, text: String): String {
        if (text.isBlank()) throw XmdsException("$method: empty answer (HTTP $httpCode)")
        val document = try {
            DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                .newDocumentBuilder().parse(InputSource(StringReader(text)))
        } catch (e: Exception) {
            throw XmdsException("$method: invalid answer (HTTP $httpCode)")
        }

        val faults = document.getElementsByTagNameNS("*", "Fault")
        if (faults.length > 0) {
            val message = (faults.item(0) as Element).textContent.trim().replace(Regex("\\s+"), " ")
            throw XmdsException("$method: $message")
        }
        val bodies = document.getElementsByTagNameNS("*", "Body")
        if (bodies.length == 0) throw XmdsException("$method: no SOAP body (HTTP $httpCode)")
        val response = firstElement(bodies.item(0) as Element)
            ?: throw XmdsException("$method: empty SOAP body")
        val value = firstElement(response)
        return (value ?: response).textContent.orEmpty()
    }

    private fun firstElement(parent: Element): Element? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node is Element) return node
        }
        return null
    }

    private fun escape(value: String): String =
        value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
