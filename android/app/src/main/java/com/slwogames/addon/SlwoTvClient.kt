package com.slwogames.addon

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject

class SlwoTvClient(private val context: Context, private val scope: CoroutineScope) {
    private val http = OkHttpClient()
    private var ws: WebSocket? = null
    private var authed = false

    private val _connected = MutableStateFlow(false)
    val connected = _connected.asStateFlow()

    private val _discoveredIp = MutableStateFlow<Pair<String, String>?>(null)
    val discoveredIp = _discoveredIp.asStateFlow()

    private var nsdListener: NsdManager.DiscoveryListener? = null

    fun discoverTv() {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        stopDiscovery()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(p0: String) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceType.contains("slwogames") && !info.serviceType.contains("gamelingo")) return
                runCatching {
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(p0: NsdServiceInfo, p1: Int) = Unit
                        override fun onServiceResolved(r: NsdServiceInfo) {
                            val ip = r.host?.hostAddress ?: return
                            val tok = r.attributes["token"]?.decodeToString().orEmpty()
                            _discoveredIp.value = ip to tok
                            if (!_connected.value && tok.isNotBlank()) connect(ip, tok)
                        }
                    })
                }
            }
            override fun onServiceLost(p0: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(p0: String) = Unit
            override fun onStartDiscoveryFailed(p0: String, p1: Int) = Unit
            override fun onStopDiscoveryFailed(p0: String, p1: Int) = Unit
        }
        nsdListener = l
        runCatching { nsd.discoverServices("_slwogames._tcp.", NsdManager.PROTOCOL_DNS_SD, l) }
    }

    fun stopDiscovery() {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdListener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        nsdListener = null
    }

    fun connect(ip: String, token: String, port: Int = 8765) {
        ws?.close(1000, "reconnect")
        authed = false
        val req = Request.Builder().url("ws://$ip:$port/slwogames").build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val auth = JSONObject()
                    .put("type", "auth")
                    .put("token", token)
                    .put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                webSocket.send(auth.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (obj.optString("type") == "auth_result" && obj.optBoolean("accepted")) {
                    authed = true
                    _connected.value = true
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                authed = false
                _connected.value = false
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                authed = false
                _connected.value = false
            }
        })
    }

    fun sendAdaptiveBlocks(blocks: List<JSONObject>) {
        if (!authed) return
        val msg = JSONObject()
            .put("type", "adaptive_frame")
            .put("blocks", JSONArray(blocks))
        ws?.send(msg.toString())
    }
}
