package com.chichinini.tvplayer.mcast

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Push channel from the CMS (XMR over WebSocket, CMS 4.x). After connecting, the player introduces itself
 * with the CMS key and its channel; from then on the CMS sends JSON actions (collectNow, screenShot...).
 * The connection is kept open and re-opened with a growing pause when it drops.
 */
class McastXmr(
    private val status: McastStatus,
    private val onAction: (action: String, message: JSONObject) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()
    private val handler = Handler(Looper.getMainLooper())

    private var socket: WebSocket? = null
    private var address = ""
    private var key = ""
    private var channel = ""
    private var generation = 0
    private var attempt = 0

    /** Opens (or re-opens, when something changed) the connection. Safe to call on every CMS check. */
    @Synchronized
    fun configure(address: String, key: String, channel: String) {
        if (socket != null && address == this.address && key == this.key && channel == this.channel) return
        stopInternal()
        this.address = address
        this.key = key
        this.channel = channel
        attempt = 0
        connect()
    }

    @Synchronized
    fun stop(reason: String? = null) {
        stopInternal()
        address = ""
        if (reason != null) status.xmrState = reason
    }

    private fun stopInternal() {
        generation++
        handler.removeCallbacksAndMessages(null)
        socket?.close(1000, "bye")
        socket = null
    }

    @Synchronized
    private fun connect() {
        val mine = ++generation
        status.xmrState = "connecting to $address"
        val request = try {
            Request.Builder().url(address).build()
        } catch (e: Exception) {
            status.xmrState = "invalid address: $address"
            return
        }
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (mine != generation) return
                attempt = 0
                val hello = JSONObject().put("type", "init").put("key", key).put("channel", channel)
                webSocket.send(hello.toString())
                status.xmrState = "connected ($address)"
                Log.i(TAG, "connected to $address")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (mine != generation) return
                if (text == "H") return // heartbeat
                Log.i(TAG, "message: $text")
                try {
                    val json = JSONObject(text)
                    onAction(json.optString("action"), json)
                } catch (e: Exception) {
                    Log.w(TAG, "cannot read message: ${e.message}")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                lost(mine, "closed ($code $reason)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                lost(mine, "failed: ${t.message}")
            }
        })
    }

    private fun lost(mine: Int, why: String) {
        synchronized(this) {
            if (mine != generation) return
            socket = null
            val seconds = minOf(5 shl minOf(attempt, 4), 60)
            attempt++
            status.xmrState = "disconnected, $why; retry in $seconds s"
            Log.w(TAG, status.xmrState)
            handler.postDelayed({
                synchronized(this) { if (mine == generation && address.isNotBlank()) connect() }
            }, seconds * 1000L)
        }
    }

    companion object {
        private const val TAG = "MCAST_XMR"
    }
}
