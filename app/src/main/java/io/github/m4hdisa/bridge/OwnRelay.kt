package io.github.m4hdisa.bridge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * One of the user's own servers (a VLESS, VMess, Trojan or Shadowsocks link) as the relay a free
 * way goes through: Xray runs it on a local SOCKS port of its own, and the free way dials its
 * network through that port. As on Windows, where the user's own server can be a relay too.
 * Bridge is left out of its own VPN, so Xray reaches the server on the phone's own network.
 */
object OwnRelay {
    /** Xray's outbound for the link, or null when Xray can't run it as a relay. */
    fun outbound(link: String): JSONObject? = runCatching {
        when (link.trim().substringBefore("://", "").lowercase()) {
            "vless", "vmess", "trojan" -> Xray.outbound(link)
            "ss" -> {
                val o = ShareLink.parse(link).outbound
                // Plugins need a program of their own, which Bridge doesn't run beside Xray.
                if (o.has("plugin")) return null
                JSONObject().put("protocol", "shadowsocks").put(
                    "settings",
                    JSONObject().put(
                        "servers",
                        JSONArray().put(
                            JSONObject().put("address", o.getString("server")).put("port", o.getInt("server_port"))
                                .put("method", o.getString("method")).put("password", o.getString("password")),
                        ),
                    ),
                )
            }
            else -> null
        }
    }.getOrNull()

    fun usable(server: Server): Boolean = outbound(server.link) != null

    /** Starts Xray for `server` and returns its local SOCKS port once it answers. */
    fun open(context: Context, server: Server, log: File): Opened {
        val outbound = outbound(server.link) ?: throw IOException("${server.name} can't be a relay: only VLESS, VMess, Trojan and Shadowsocks links can")
        val xray = XrayProcess(context, "xray-relay")
        val port = Programs.freePort()
        val entry = Xray.Entry(port, outbound, if (Xray.needsRelay(outbound)) Programs.freePort() else null)
        // No password on the port: the free ways' programs dial it as a plain local SOCKS proxy, as they do each other.
        xray.start(Xray.config(listOf(entry), "", ""), port, log)
        return Opened(port, check = { xray.running }) { xray.stop() }
    }
}
