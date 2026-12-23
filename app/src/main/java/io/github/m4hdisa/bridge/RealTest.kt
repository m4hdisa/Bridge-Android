package io.github.m4hdisa.bridge

import android.content.Context
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Tests configs for real, as Windows does (testLatency in core.ts): each one runs in Xray on a local SOCKS
 * port of its own, and a small page is fetched through it. Only a config that really carries traffic gets
 * a delay; one whose port merely answers (all a TCP ping can tell) but whose server refuses, or that the
 * firewall lets connect and then holds, fails. VLESS, VMess, Trojan and Shadowsocks only: what Xray can
 * run (see OwnRelay.outbound). Bridge is left out of its own VPN, so this works connected or not.
 */
object RealTest {
    private const val HOST = "www.gstatic.com"
    private const val PATH = "/generate_204"
    private const val TIMEOUT_MS = 6_000
    private const val AT_ONCE = 8

    /** Whether `link` can be tested this way. */
    fun testable(link: String): Boolean = OwnRelay.outbound(link) != null

    /**
     * The delay of each link in ms (the lower of two tries: the first also pays for the handshake), or
     * DELAY_FAILED when nothing came through. Links Xray can't run are left out of the result.
     */
    fun delays(context: Context, links: Collection<String>, onResult: (String, Int) -> Unit = { _, _ -> }): Map<String, Int> {
        val results = ConcurrentHashMap<String, Int>()
        val outbounds = links.distinct().mapNotNull { link -> OwnRelay.outbound(link)?.let { link to it } }
        // A build without Xray can't tell: nothing is said, rather than every config failing.
        if (outbounds.isEmpty() || !XrayProcess(context).available) return results
        val log = File(context.cacheDir, "realtest.log").apply { delete() }
        run(context, outbounds, log, results, onResult)
        return results
    }

    /** Runs one Xray for `group`; if Xray refuses one of them, each half on its own, down to the one that it refuses. */
    private fun run(context: Context, group: List<Pair<String, org.json.JSONObject>>, log: File, results: MutableMap<String, Int>, onResult: (String, Int) -> Unit) {
        val entries = group.map { (_, o) -> Xray.Entry(Programs.freePort(), o, if (Xray.needsRelay(o)) Programs.freePort() else null) }
        val xray = XrayProcess(context, "xray-test")
        try {
            xray.start(Xray.config(entries, "", ""), entries.first().port, log)
        } catch (e: Exception) {
            xray.stop()
            if (group.size == 1) {
                results[group[0].first] = DELAY_FAILED
                onResult(group[0].first, DELAY_FAILED)
                return
            }
            val half = group.size / 2
            run(context, group.take(half), log, results, onResult)
            run(context, group.drop(half), log, results, onResult)
            return
        }
        val pool = Executors.newFixedThreadPool(minOf(AT_ONCE, group.size))
        try {
            pool.invokeAll(
                group.mapIndexed { i, (link, _) ->
                    Callable {
                        val port = entries[i].port
                        val first = once(port)
                        val second = once(port)
                        val ok = listOf(first, second).filter { it > 0 }
                        val delay = ok.minOrNull() ?: DELAY_FAILED
                        results[link] = delay
                        onResult(link, delay)
                    }
                },
            )
        } finally {
            pool.shutdownNow()
            xray.stop()
        }
    }

    /** One fetch of the small page through the SOCKS port: ms, or -1. */
    private fun once(port: Int): Int = try {
        val t0 = System.nanoTime()
        Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))).use { s ->
            s.soTimeout = TIMEOUT_MS
            // Unresolved: the name is looked up at the far end, as an app's would be.
            s.connect(InetSocketAddress.createUnresolved(HOST, 80), TIMEOUT_MS)
            s.getOutputStream().apply {
                write("GET $PATH HTTP/1.1\r\nHost: $HOST\r\nUser-Agent: Bridge\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            val head = ByteArray(12)
            var got = 0
            while (got < head.size) {
                val n = s.getInputStream().read(head, got, head.size - got)
                if (n < 0) break
                got += n
            }
            val status = String(head, 0, got, Charsets.ISO_8859_1)
            if (Regex("^HTTP/1\\.[01] 20[04]").containsMatchIn(status)) ((System.nanoTime() - t0) / 1_000_000).toInt().coerceAtLeast(1) else -1
        }
    } catch (_: Exception) {
        -1
    }
}
