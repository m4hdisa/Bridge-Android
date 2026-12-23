package io.github.m4hdisa.bridge

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** The running sing-box's Clash API, for switching and testing servers while connected. */
object Clash {
    private fun call(access: LocalAccess, method: String, path: String, body: String? = null, timeoutMs: Int = 10_000): Pair<Int, String> {
        val connection = URL("http://127.0.0.1:${access.port}$path").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 3_000
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("Authorization", "Bearer ${access.secret}")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            val text = (if (code >= 400) connection.errorStream else connection.inputStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return code to text
        } finally {
            connection.disconnect()
        }
    }

    fun select(access: LocalAccess, tag: String): Boolean = call(access, "PUT", "/proxies/proxy", JSONObject().put("name", tag).toString()).first in 200..299

    /** A real request through that outbound, in ms, or DELAY_FAILED. */
    fun delay(access: LocalAccess, tag: String, timeoutMs: Int = 5_000): Int = try {
        val url = URLEncoder.encode(BoxConfig.TEST_URL, "UTF-8")
        val (code, text) = call(access, "GET", "/proxies/$tag/delay?url=$url&timeout=$timeoutMs", timeoutMs = timeoutMs + 2_000)
        if (code in 200..299) JSONObject(text).optInt("delay", DELAY_FAILED).takeIf { it > 0 } ?: DELAY_FAILED else DELAY_FAILED
    } catch (_: Exception) {
        DELAY_FAILED
    }

    /**
     * Follows the speed: the Clash API sends {"up":…,"down":…} in bytes once a second until the
     * connection closes or `going` turns false.
     */
    fun traffic(access: LocalAccess, going: () -> Boolean, sample: (up: Long, down: Long) -> Unit) {
        val connection = URL("http://127.0.0.1:${access.port}/traffic").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 3_000
            connection.readTimeout = 5_000
            connection.setRequestProperty("Authorization", "Bearer ${access.secret}")
            connection.inputStream.bufferedReader().use { reader ->
                while (going()) {
                    val line = reader.readLine() ?: break
                    val o = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    sample(o.optLong("up"), o.optLong("down"))
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    /** What passed since sing-box started, in bytes: up, then down. Null when it doesn't answer. */
    fun totals(access: LocalAccess): Pair<Long, Long>? = runCatching {
        val o = JSONObject(call(access, "GET", "/connections").second)
        if (!o.has("downloadTotal")) null else o.getLong("uploadTotal") to o.getLong("downloadTotal")
    }.getOrNull()

    /** The outbound tag traffic goes through now, looking inside Auto. */
    fun current(access: LocalAccess): String? = try {
        val now = JSONObject(call(access, "GET", "/proxies/proxy").second).optString("now")
        if (now == AUTO) JSONObject(call(access, "GET", "/proxies/$AUTO").second).optString("now").ifEmpty { null } else now.ifEmpty { null }
    } catch (_: Exception) {
        null
    }
}

class FetchResult(val links: List<String>, val title: String?, val usage: Usage? = null)

/** A subscription's "subscription-userinfo" header: traffic used and allowed, in bytes, and when it ends (Unix seconds). */
data class Usage(val used: Long, val total: Long, val expire: Long, val remaining: Long = 0) {
    companion object {
        /** The panel's header first; what the info names say fills in what it left out. */
        fun merge(header: Usage?, names: Usage?): Usage? {
            if (header == null || names == null) return header ?: names
            return header.copy(
                expire = if (header.expire > 0) header.expire else names.expire,
                remaining = if (header.total > 0 || header.remaining > 0) header.remaining else names.remaining,
            )
        }

        fun parse(header: String?): Usage? {
            if (header.isNullOrBlank()) return null
            val fields = header.split(";").associate { it.substringBefore("=").trim().lowercase() to it.substringAfter("=", "").trim() }
            fun n(key: String) = fields[key]?.toDoubleOrNull()?.toLong() ?: 0L
            val usage = Usage(n("upload") + n("download"), n("total"), n("expire"))
            return usage.takeIf { it.used > 0 || it.total > 0 || it.expire > 0 }
        }
    }
}

object Subscriptions {
    /**
     * Directly and, while connected, through the VPN at the same time (many lists are blocked in
     * Iran): the first good answer wins. Never longer than DOWNLOAD_MS, so an update can't hang.
     */
    fun download(url: String): Page {
        val session = VpnState.session
        val ways = mutableListOf<() -> Page>({ downloadRetrying { Net.direct(url, 12_000) } })
        if (session != null) ways += { downloadRetrying { Net.through(session.proxy, url, 15_000) } }
        val pool = Executors.newFixedThreadPool(ways.size)
        val done = java.util.concurrent.ExecutorCompletionService<Page>(pool)
        ways.forEach { way -> done.submit(Callable { way() }) }
        val deadline = System.currentTimeMillis() + DOWNLOAD_MS
        var failed: Page? = null
        var error: Throwable? = null
        try {
            repeat(ways.size) {
                val left = deadline - System.currentTimeMillis()
                val f = (if (left > 0) done.poll(left, java.util.concurrent.TimeUnit.MILLISECONDS) else null)
                    ?: throw IOException("no answer within ${DOWNLOAD_MS / 1000} s")
                try {
                    val page = f.get()
                    if (page.ok) return page
                    failed = page
                } catch (e: java.util.concurrent.ExecutionException) {
                    error = e.cause
                }
            }
        } finally {
            pool.shutdownNow()
        }
        failed?.let { throw IOException("HTTP ${it.code}") }
        throw error ?: IOException("no answer")
    }

    private const val DOWNLOAD_MS = 30_000L

    /** Some panels answer 5xx now and then (rate limits); one retry usually gets through. */
    private fun downloadRetrying(get: () -> Page): Page {
        val first = get()
        if (first.code < 500) return first
        Thread.sleep(2_000)
        return get()
    }

    fun fetch(url: String): FetchResult {
        val page = download(url)
        var links = ShareLink.extract(page.body)
        if (links.isEmpty()) {
            panelSubscription(url)?.let { other -> links = runCatching { ShareLink.extract(download(other).body) }.getOrDefault(emptyList()) }
        }
        if (links.isEmpty()) throw IOException(noLinksReason(page.body))
        // Configs that only carry the traffic or days left become the subscription's usage.
        val (servers, fromNames) = SubInfo.split(links)
        return FetchResult(servers, title(page.headers["profile-title"]), Usage.merge(Usage.parse(page.headers["subscription-userinfo"]), fromNames))
    }

    /** A BPB panel's own address (…/panel, …/login or …/sub) leads to its plain list. Its fragment list is JSON for Xray. */
    fun panelSubscription(url: String): String? {
        val u = runCatching { URL(url) }.getOrNull() ?: return null
        val m = Regex("^(/[^/]+)/(?:panel|login|sub(?:/(?:normal|raw))?)/?$").find(u.path) ?: return null
        if (u.query?.contains("app=") == true) return null
        val port = if (u.port > 0) ":${u.port}" else ""
        return "${u.protocol}://${u.host}$port${m.groupValues[1]}/sub/raw?app=xray"
    }

    fun noLinksReason(body: String): String {
        val text = body.trim()
        return when {
            text.isEmpty() -> "The subscription is empty"
            text.startsWith("<") -> "The address answered with a web page, not a subscription. If it is a panel, copy the subscription link from inside it"
            Regex("\"(wireguard|WireGuard)\"").containsMatchIn(text) -> "This subscription only has WireGuard (WARP) configs, which Bridge doesn't import"
            else -> "The subscription has no links Bridge can read"
        }
    }

    private fun title(header: String?): String? {
        val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (value.startsWith("base64:")) runCatching { Base64Text.decode(value.removePrefix("base64:")) }.getOrNull() else value
    }
}

/** Free public configs from Bridge's daily list (github.com/m4hdisa/Bridge-configs), tested outside Iran. */
object PublicConfigs {
    const val SUBSCRIPTION_ID = "public"
    private fun where(path: String) = listOf(
        "https://raw.githubusercontent.com/m4hdisa/Bridge-configs/main/$path",
        "https://cdn.jsdelivr.net/gh/m4hdisa/Bridge-configs@main/$path",
    )
    private val CLEAN = where("clean.txt")
    private val CLOUDFLARE = where("cloudflare.txt")
    private const val KEEP_CLEAN = 24
    private const val KEEP_CLOUDFLARE = 8
    /** How many of the closest are tested for real before the fastest are kept. */
    private const val REAL_TEST_MAX = 60

    /** Why a public config is left out, or null: the same checks as on Windows. */
    fun refusal(p: ParsedLink): String? {
        val o = p.outbound
        val host = p.host
        if ((':' !in host && '.' !in host) || host.endsWith(".ir") || host == "localhost" || isPrivate(host)) return "a local or Iranian address"
        p.xray?.let { x ->
            val stream = x.optJSONObject("streamSettings")
            val security = stream?.optString("security").orEmpty()
            val settings = x.optJSONObject("settings")
            val protocol = x.optString("protocol")
            val vlessEncrypted = protocol == "vless" && settings?.optString("encryption").orEmpty().ifEmpty { "none" } != "none"
            if (security.isEmpty() && (protocol == "trojan" || (protocol == "vless" && !vlessEncrypted))) return "not encrypted"
            if (protocol == "vmess" && settings?.optString("security") in setOf("none", "zero")) return "not encrypted"
            if (stream?.optJSONObject("tlsSettings")?.optBoolean("allowInsecure") == true) return "doesn't check the server's certificate"
            return null
        }
        val type = o.optString("type")
        if (type == "vmess" && o.optString("security") in setOf("none", "zero")) return "not encrypted"
        if (type == "shadowsocks" && o.optString("method") in setOf("none", "plain")) return "not encrypted"
        val tls = o.optJSONObject("tls")
        if (tls?.optBoolean("insecure") == true) return "doesn't check the server's certificate"
        if ((type == "vless" || type == "trojan") && tls?.optBoolean("enabled") != true) return "not encrypted"
        return null
    }

    private fun isPrivate(host: String): Boolean {
        if (!Regex("^[0-9.]+$").matches(host) && ':' !in host) return false
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return true
        return address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress || address.isAnyLocalAddress
    }

    private fun downloadList(urls: List<String>): List<String> {
        var last: Exception? = null
        for (url in urls) {
            try {
                val links = ShareLink.extract(Subscriptions.download(url).body)
                if (links.isNotEmpty()) return links
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IOException("the list is empty")
    }

    /** Downloads the lists, measures every config's address on this network and keeps the fastest, spread over many networks. */
    fun find(context: android.content.Context? = null, progress: (String) -> Unit): List<Pair<String, Int>> {
        progress("download")
        val clean = downloadList(CLEAN)
        val cloudflare = runCatching { downloadList(CLOUDFLARE) }.getOrDefault(emptyList())
        val usable = clean.mapNotNull { link -> runCatching { ShareLink.parse(link) }.getOrNull()?.takeIf { refusal(it) == null }?.let { link to it } }
        progress("test")
        val pool = Executors.newFixedThreadPool(48)
        val measured = try {
            pool.invokeAll(usable.map { (link, p) -> Callable { Triple(link, p, Net.tcpDelay(p.host, p.port)) } }).map { it.get() }
        } finally {
            pool.shutdownNow()
        }
        val answered = measured.filter { it.third > 0 }.sortedBy { it.third }
        // Of the ones whose port answers, the closest are tested for real (RealTest): many answer and carry nothing.
        // A config Xray can't run keeps its TCP ping; one that carried nothing is left out.
        val real = context?.let { c -> RealTest.delays(c, answered.take(REAL_TEST_MAX).map { it.first }) }.orEmpty()
        val checked = if (real.isEmpty()) answered else answered.take(REAL_TEST_MAX).mapNotNull { (link, p, tcp) ->
            when (val d = real[link]) {
                null -> Triple(link, p, tcp)
                DELAY_FAILED -> null
                else -> Triple(link, p, d)
            }
        }.sortedBy { it.third }
        val picked = spreadOut(checked.map { Triple(it.first, it.second.host, it.third) }, KEEP_CLEAN)
        // They all share one Cloudflare address, so one measurement says how they reach it.
        val viaCloudflare = cloudflare.mapNotNull { link -> runCatching { ShareLink.parse(link) }.getOrNull()?.takeIf { refusal(it) == null }?.let { link to it } }.take(KEEP_CLOUDFLARE)
        val cloudflareDelay = viaCloudflare.firstOrNull()?.second?.let { Net.tcpDelay(it.host, it.port) } ?: DELAY_FAILED
        if (cloudflareDelay <= 0) return picked
        // Each of these is a different server behind the same address, so each is tested for real when it can be.
        val cfReal = context?.let { c -> RealTest.delays(c, viaCloudflare.map { it.first }) }.orEmpty()
        return picked + viaCloudflare.mapNotNull { (link, _) ->
            when (val d = cfReal[link]) {
                null -> link to cloudflareDelay
                DELAY_FAILED -> null
                else -> link to d
            }
        }
    }

    /** At most two per /24 (or host name), since filtering often hits a whole operator's range at once. */
    fun spreadOut(sorted: List<Triple<String, String, Int>>, max: Int): List<Pair<String, Int>> {
        val ranges = mutableMapOf<String, Int>()
        val picked = mutableListOf<Pair<String, Int>>()
        for ((link, host, delay) in sorted) {
            if (picked.size >= max) break
            val range = if (Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$").matches(host)) host.substringBeforeLast('.') else host
            if ((ranges[range] ?: 0) >= 2) continue
            ranges[range] = (ranges[range] ?: 0) + 1
            picked += link to delay
        }
        return picked
    }
}
