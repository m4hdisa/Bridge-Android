package io.github.m4hdisa.bridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.ceil

/** A Firefox VPN problem in the user's words: a string resource, and the details for the log. */
class FoxException(val res: Int, message: String) : IOException(message)

/** The core answered, but with an HTTP error (`code`): not a network problem. 404 means it doesn't know the sign-in asked about. */
class FoxStatusException(val code: Int, message: String) : IOException(message)

/**
 * Firefox VPN: Mozilla's free proxies (the VPN built into Firefox), reached through Arman VPN's
 * core (github.com/armanlife/arman-vpn-client, GPL-3.0), the way Bridge for Windows does. Bridge
 * ships the core's official Linux build unmodified, as libfox.so, runs it as a separate program,
 * drives it through its local control API (core/doc/DASHBOARD.md), and points sing-box at the
 * SOCKS5 port it opens. The user signs in with their own Mozilla account; the core keeps the
 * account in Bridge's folder. Not made, owned, sponsored or endorsed by Mozilla.
 */
object Fox {
    const val ID = "firefox"

    fun isFox(id: String) = id == ID

    /** Where people make a Mozilla account. */
    const val SIGNUP = "https://accounts.firefox.com/"

    /** The core's source, for its GPL credit. */
    const val SOURCE = "https://github.com/armanlife/arman-vpn-client"

    /** How many times an expired CAPTCHA starts the sign-in again by itself. */
    const val CAPTCHA_RETRIES = 3

    /** How often a sign-in in progress is asked for its step: a CAPTCHA has only about a minute. */
    const val SIGN_IN_POLL_MS = 700L

    data class Account(
        val id: String,
        val email: String,
        val status: String,
        val active: Boolean,
        val unlimited: Boolean,
        val limitBytes: Long?,
        val remainingBytes: Long?,
        val resetAt: String?,
    ) {
        val ready get() = status == "ready" || active
        val needsSignIn get() = status == "reauth_required"

        /** What is left this month, in percent, when there is a limit. */
        val share: Int? get() = if (unlimited || remainingBytes == null || limitBytes == null || limitBytes <= 0) null else (remainingBytes * 100 / limitBytes).toInt().coerceIn(0, 100)

        fun daysLeft(now: Long = System.currentTimeMillis()): Int? = resetAt?.let { at ->
            runCatching { ceil((Instant.parse(at).toEpochMilli() - now) / 86_400_000.0).toInt().coerceAtLeast(0) }.getOrNull()
        }
    }

    /** One of Mozilla's locations; pingMs -1 is one that didn't answer the last test. */
    data class Location(val code: String, val name: String, val city: String?, val pingMs: Int?)

    /** A sign-in in progress: `step` says what it needs from the user next. */
    data class SignIn(val id: String, val step: String, val message: String?, val error: String?, val errorCode: String?, val captcha: String?) {
        val finished get() = step == "done" || step == "failed" || step == "cancelled"

        /** The question this step asks, if it asks one. */
        val asks get() = step in QUESTIONS
    }

    val QUESTIONS = setOf("need_email_code", "need_totp", "need_unblock_code", "need_captcha")

    fun accounts(json: JSONObject): List<Account> {
        val list = json.optJSONArray("accounts") ?: return emptyList()
        return (0 until list.length()).map { i ->
            val a = list.getJSONObject(i)
            val usage = a.optJSONObject("usage") ?: JSONObject()
            Account(
                a.opt("id").toString(),
                a.optString("email").ifEmpty { a.optString("name") },
                a.optString("status"),
                a.optBoolean("active"),
                usage.optBoolean("unlimited"),
                usage.longOrNull("limit_bytes"),
                usage.longOrNull("remaining_bytes"),
                usage.optString("reset_at").ifEmpty { null },
            )
        }
    }

    /** Mozilla's locations, without the core's own "REC" entry: Bridge offers Recommended itself. */
    fun locations(text: String): List<Location> {
        val trimmed = text.trim()
        val list = if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed).optJSONArray("locations") ?: JSONArray()
        return (0 until list.length()).map { list.getJSONObject(it) }
            .filter { it.optString("code").uppercase() != "REC" && it.optString("code").isNotEmpty() }
            .map { l ->
                val ping = if (l.has("ping_ms") && !l.isNull("ping_ms")) l.optInt("ping_ms") else if (l.optString("ping_error").isNotEmpty()) -1 else null
                Location(l.optString("code").uppercase(), l.optString("name").ifEmpty { l.optString("code") }, l.optString("city").trim().ifEmpty { null }, ping)
            }
    }

    /**
     * Locations the core hasn't measured get the last ping Bridge saw (`saved`, by country code);
     * the ones it has measured replace what was saved. Returns what to show and what to keep.
     */
    fun withSavedPings(locations: List<Location>, saved: Map<String, Int>): Pair<List<Location>, Map<String, Int>> {
        val keep = saved.toMutableMap()
        val shown = locations.map { l ->
            if (l.pingMs != null) {
                keep[l.code] = l.pingMs
                l
            } else {
                saved[l.code]?.let { l.copy(pingMs = it) } ?: l
            }
        }
        return shown to keep
    }

    /** A location's city, unless it only repeats the country ("Argentina, Argentina"). */
    fun cityOf(location: Location, countryName: String): String? {
        val city = location.city ?: return null
        val names = listOf(location.name, countryName).map { it.lowercase() }
        return city.takeUnless { c -> names.any { it.contains(c.lowercase()) } }
    }

    fun signIn(json: JSONObject) = SignIn(
        json.opt("id").toString(),
        json.optString("step"),
        json.optString("message").ifEmpty { null },
        json.optString("error").ifEmpty { null },
        json.optString("error_code").ifEmpty { null },
        json.optString("captcha").takeIf { it.startsWith("data:image/") },
    )

    /** "127.0.0.1:10810" -> 10810. */
    fun portOf(listen: String?, fallback: Int): Int = listen?.substringAfterLast(':')?.toIntOrNull()?.takeIf { it in 1..65535 } ?: fallback

    private fun JSONObject.longOrNull(key: String): Long? = if (has(key) && !isNull(key)) optLong(key) else null
}

/**
 * Runs Arman VPN's core and talks to it. One per app process: the Servers page uses it for
 * accounts and locations, the VPN service to connect. With "-app" the core lives as long as its
 * standard input stays open, so it ends with Bridge's process.
 */
class FoxCore private constructor(private val context: Context) {
    private val exe = File(context.applicationInfo.nativeLibraryDir, "libfox.so")
    private val dir = File(context.filesDir, "fox")
    private val log = File(context.filesDir, LOG_FILE)
    private var process: Process? = null
    private var stdin: OutputStream? = null
    private var token = ""
    private var panelPort = 10820

    val installed get() = exe.exists()

    @Synchronized
    private fun ensure() {
        val running = process?.let { p -> runCatching { p.exitValue() }.isFailure } == true
        if (running && token.isNotEmpty()) return
        start()
    }

    /** The phone's own DNS servers, outside any VPN. */
    private fun phoneDns(): List<String> = runCatching {
        val c = context.getSystemService(ConnectivityManager::class.java)
        fun real(n: android.net.Network) = c.getNetworkCapabilities(n)?.let { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } == true
        @Suppress("DEPRECATION")
        val n = c.activeNetwork?.takeIf { real(it) } ?: c.allNetworks.firstOrNull { real(it) }
        n?.let { c.getLinkProperties(it)?.dnsServers?.mapNotNull { a -> a.hostAddress?.substringBefore('%') } }.orEmpty()
            .map { if (':' in it) "udp://[$it]" else "udp://$it" }
    }.getOrDefault(emptyList())

    /**
     * The core looks names up over DNS over HTTPS (1.1.1.1, 8.8.8.8, 9.9.9.9), which some networks block,
     * and then over "the system's" DNS, which a Linux program finds nowhere on Android (no /etc/resolv.conf):
     * then nothing resolves, and nothing is said. The phone's own DNS servers go in its list too; the ones
     * Bridge added last time are replaced. True when config.json changed.
     */
    private fun addPhoneDns(): Boolean = runCatching {
        val file = File(dir, "config.json")
        if (!file.exists()) return false
        val mine = File(dir, "bridge-dns.txt")
        val before = if (mine.exists()) mine.readLines().filter { it.isNotBlank() } else emptyList()
        val now = phoneDns()
        val o = JSONObject(file.readText())
        val dns = o.optJSONObject("dns") ?: JSONObject().also { o.put("dns", it) }
        val current = dns.optJSONArray("servers")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
        val base = current.filter { it !in before }.ifEmpty { listOf("https://1.1.1.1/dns-query", "https://8.8.8.8/dns-query", "https://9.9.9.9/dns-query") }
        val want = base + now.filter { it !in base }
        mine.writeText(now.joinToString("\n"))
        if (want == current) return false
        dns.put("servers", JSONArray(want))
        dns.put("fallback_to_system", true)
        file.writeText(o.toString(2))
        val found = now.joinToString(", ").ifEmpty { "none found" }
        note("Bridge gave Firefox VPN the phone's DNS servers too: $found")
        true
    }.getOrDefault(false)

    @Volatile private var logAfter = 0L
    @Volatile private var logReader: Thread? = null

    /**
     * With "-app" the core writes its log only to its own API (GET /api/logs), not to its output: Bridge reads
     * it every 2 s while the core runs and puts each line in fox.log, which the Logs page shows.
     */
    private fun readCoreLog(p: Process) {
        if (logReader?.isAlive == true) return
        logReader = Thread {
            while (runCatching { p.exitValue() }.isFailure) {
                runCatching {
                    val o = JSONObject(call("GET", "/api/logs?after=$logAfter", timeoutMs = 5_000))
                    val entries = o.optJSONArray("entries") ?: JSONArray()
                    for (i in 0 until entries.length()) {
                        val e = entries.optJSONObject(i) ?: continue
                        val id = e.optLong("id")
                        if (id <= logAfter) continue
                        logAfter = id
                        val level = e.optString("level").uppercase().ifEmpty { "INFO" }
                        note("core $level ${e.optString("message")}")
                    }
                }.onFailure {
                    note("could not read the core's log: ${it.message}")
                    runCatching { Thread.sleep(8_000) }
                }
                runCatching { Thread.sleep(2_000) }
            }
            val code = runCatching { p.exitValue() }.getOrNull()
            note("the core stopped (exit code $code)")
        }.apply { isDaemon = true; name = "fox-log" }.also { it.start() }
    }

    private fun start(again: Boolean = false) {
        if (!installed) throw FoxException(R.string.fox_missing, "This build has no Firefox VPN core")
        dir.mkdirs()
        val fresh = !File(dir, "config.json").exists()
        addPhoneDns()
        val tokenFile = File(dir, "local-api.token")
        val before = if (tokenFile.exists()) tokenFile.lastModified() else 0L
        token = ""
        if (log.length() > MAX_LOG) log.delete()
        val builder = ProcessBuilder(exe.path, "-app", "-data-dir", dir.path).directory(dir).redirectErrorStream(true)
        CaCerts.apply(context, builder.environment())
        note("certificates: ${builder.environment()["SSL_CERT_FILE"] ?: "none written"}; folders ${builder.environment()["SSL_CERT_DIR"]}")
        builder.environment()["HOME"] = dir.path
        val p = builder.start()
        process = p
        stdin = p.outputStream
        var failure = ""
        Thread {
            runCatching {
                p.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val text = line.trim()
                        if (text.isEmpty()) return@forEach
                        if (text.startsWith("app-error:")) failure = text.removePrefix("app-error:").trim()
                        note(text)
                    }
                }
            }
        }.apply { isDaemon = true }.start()
        val deadline = System.currentTimeMillis() + START_MS
        while (System.currentTimeMillis() < deadline) {
            val code = runCatching { p.exitValue() }.getOrNull()
            // Exit code 3: another copy already serves this folder (left over from before); its API still works.
            if (code != null && code != 3) throw FoxException(R.string.fox_could_not_start, "The Firefox VPN core could not start${if (failure.isNotEmpty()) ": $failure" else ""} (exit code $code)")
            if (tokenFile.exists() && (tokenFile.lastModified() > before || code == 3)) {
                token = tokenFile.readText().trim()
                panelPort = runCatching { Fox.portOf(JSONObject(File(dir, "config.json").readText()).optJSONObject("dashboard")?.optString("listen"), 10820) }.getOrDefault(10820)
                if (runCatching { call("GET", "/api/status") }.isSuccess) {
                    // A first start writes config.json: the phone's DNS goes in, and the core starts again to read it.
                    if (fresh && !again && addPhoneDns()) {
                        runCatching { stdin?.close() }
                        p.destroy()
                        runCatching { p.waitFor() }
                        return start(again = true)
                    }
                    logAfter = 0
                    note("core started (local API port $panelPort)")
                    readCoreLog(p)
                    // A relay saved in its settings outlives Bridge (closed by the system, say): its port is gone
                    // now, and every request of the core would be refused. A fresh core goes out on its own.
                    runCatching { setThrough(null) }.onFailure { note("could not clear its old relay: ${it.message}") }
                    return
                }
            }
            Thread.sleep(300)
        }
        throw FoxException(R.string.fox_could_not_start, "The Firefox VPN core did not answer in time")
    }

    private fun call(method: String, path: String, body: JSONObject? = null, timeoutMs: Int = 15_000): String {
        val c = URL("http://127.0.0.1:$panelPort$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 5_000
            c.readTimeout = timeoutMs
            c.setRequestProperty("X-Local-Token", token)
            // The core refuses any change that isn't marked JSON, a DELETE with no body too.
            if (method != "GET") c.setRequestProperty("Content-Type", "application/json")
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            if (code >= 400) {
                val error = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                throw FoxStatusException(code, error.ifEmpty { "Firefox VPN core: $code" })
            }
            return text
        } finally {
            c.disconnect()
        }
    }

    private fun api(method: String, path: String, body: JSONObject? = null, timeoutMs: Int = 15_000): String {
        try {
            ensure()
            return call(method, path, body, timeoutMs)
        } catch (e: Exception) {
            // Every failed step is in the Logs page, not only on the error card.
            note("$method $path failed: ${e.message ?: e.javaClass.simpleName}")
            throw e
        }
    }

    private fun json(text: String) = if (text.isBlank()) JSONObject() else JSONObject(text)

    fun accounts(): List<Fox.Account> = Fox.accounts(json(api("GET", "/api/accounts")))

    fun locations(): List<Fox.Location> = runCatching { withSavedPings(Fox.locations(api("GET", "/api/locations"))) }.getOrElse { emptyList() }

    private val pingsFile get() = File(dir, PINGS_FILE)

    /**
     * The core forgets its pings when it restarts: a location it hasn't measured since shows the
     * last one Bridge saw, kept in Firefox VPN's folder. As on Windows (withSavedPings in firefox.ts).
     */
    @Synchronized
    private fun withSavedPings(locations: List<Fox.Location>): List<Fox.Location> {
        val saved = runCatching {
            val o = JSONObject(pingsFile.readText())
            o.keys().asSequence().associateWith { o.getInt(it) }
        }.getOrDefault(emptyMap())
        val (shown, keep) = Fox.withSavedPings(locations, saved)
        if (keep != saved) runCatching { dir.mkdirs(); pingsFile.writeText(JSONObject(keep).toString()) }
        return shown
    }

    /**
     * Measures each location, up to two minutes. Connected, through the tunnel; not connected, the
     * core takes a pass of its own from the accounts. `fresh` measures the slow ones again too.
     */
    fun pingLocations(fresh: Boolean): List<Fox.Location> {
        note("measuring the locations' pings")
        api("POST", "/api/locations/ping", JSONObject().put("fresh", fresh), 150_000)
        return locations().also { all ->
            val pinged = all.filter { (it.pingMs ?: 0) > 0 }
            note("pings: ${pinged.size} of ${all.size} locations answered" + pinged.take(6).joinToString("") { " ${it.code} ${it.pingMs} ms," }.trimEnd(','))
        }
    }

    fun signIn(email: String, password: String): Fox.SignIn {
        // A chain that ended may have left the core dialing through a local port that is gone now.
        runCatching { setThrough(null) }
        return Fox.signIn(json(api("POST", "/api/signin", JSONObject().put("email", email).put("password", password))))
    }

    fun signInStep(id: String): Fox.SignIn = Fox.signIn(json(api("GET", "/api/signin/${enc(id)}")))

    fun signInAnswer(id: String, value: String): Fox.SignIn = Fox.signIn(json(api("POST", "/api/signin/${enc(id)}", JSONObject().put("value", value))))

    fun signInCancel(id: String) {
        runCatching { api("DELETE", "/api/signin/${enc(id)}") }
    }

    /** Makes `id` the account in use; a running proxy moves to it. */
    fun activateAccount(id: String) {
        api("POST", "/api/accounts/${enc(id)}/activate", JSONObject())
    }

    fun removeAccount(id: String) {
        api("DELETE", "/api/accounts/${enc(id)}")
    }

    /**
     * Turns the proxy on in `country` (empty: Mozilla's recommended one) and returns its local
     * SOCKS port once a request gets through it.
     */
    fun connect(country: String, through: Int? = null, cancelled: () -> Boolean): Int {
        waitForStop()
        note("connecting${if (country.isNotEmpty()) " in $country" else ""}${if (through != null) " through local SOCKS $through" else ""}")
        if (accounts().none { it.ready }) throw FoxException(R.string.fox_sign_in_first, "Sign in to Firefox VPN first")
        if (through != null && !portOpen(through)) {
            note("its relay (local SOCKS $through) is not open")
            throw FoxException(R.string.fox_could_not_connect, "Firefox VPN's relay (local port $through) is not open")
        }
        setThrough(through)
        api("POST", "/api/location", JSONObject().put("country", country))
        api("POST", "/api/power", JSONObject().put("on", true))
        val deadline = System.currentTimeMillis() + CONNECT_MS
        while (System.currentTimeMillis() < deadline) {
            if (cancelled()) throw IOException("cancelled")
            val s = json(api("GET", "/api/status"))
            val failure = s.opt("connect_failure")
            if (failure != null && failure != JSONObject.NULL && failure.toString().isNotEmpty()) {
                val why = (failure as? JSONObject)?.let { it.optString("message").ifEmpty { it.optString("code") } } ?: failure.toString()
                note("could not connect: $why")
                throw FoxException(R.string.fox_could_not_connect, "Firefox VPN could not connect: $why")
            }
            val port = Fox.portOf(s.optJSONObject("proxy")?.optString("listen"), 10810)
            if (works(port)) {
                note("Firefox VPN connected${if (country.isNotEmpty()) " in $country" else ""} (local SOCKS $port)")
                return port
            }
            Thread.sleep(1_500)
        }
        note("did not connect in ${CONNECT_MS / 1000} s: the core's proxy never let a test page through")
        throw FoxException(R.string.fox_could_not_connect, "Firefox VPN did not connect in time")
    }

    /** Sends everything the core dials through the local SOCKS proxy on `port` (another tunnel), or straight out again without one. As on Windows (setThrough in firefox.ts). */
    private fun setThrough(port: Int?) {
        val config = json(api("GET", "/api/settings")).optJSONObject("config")
        val network = config?.optJSONObject("network")
        if (network == null) {
            if (port != null) throw IOException("this Firefox VPN core can't run inside another tunnel")
            return
        }
        val address = port?.let { "127.0.0.1:$it" }.orEmpty()
        if (network.optBoolean("upstream_proxy_enabled") == (port != null) && (port == null || network.optString("upstream_proxy") == address)) return
        note(if (port != null) "going out through local SOCKS $port" else "going out on its own (no relay; it was ${network.optString("upstream_proxy").ifEmpty { "none" }})")
        network.put("upstream_proxy_enabled", port != null).put("upstream_proxy", address)
        api("PUT", "/api/settings", JSONObject().put("config", config))
    }

    private fun portOpen(port: Int): Boolean = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 1_500) }; true }.getOrDefault(false)

    /** Turns the proxy off; the core keeps running for the Servers page. */
    fun disconnect() {
        if (token.isEmpty()) return
        val off = {
            runCatching { call("POST", "/api/power", JSONObject().put("on", false)) }
            // Without the tunnel it went through, the core shouldn't keep dialing through its old port.
            runCatching { setThrough(null) }.onFailure { note("could not clear its old relay: ${it.message}") }
            Unit
        }
        // Android refuses network calls on the app's main thread (a disconnect from the VPN service
        // comes from there), so the core is told on a thread of its own; the next connect waits for it.
        if (Looper.myLooper() == Looper.getMainLooper()) stopping = offThread.submit(off) else off()
    }

    private val offThread = Executors.newSingleThreadExecutor { Thread(it, "fox-off").apply { isDaemon = true } }
    @Volatile private var stopping: Future<*>? = null

    /** Lets a disconnect still being sent finish first, so it can't turn off the proxy that connect just turned on. */
    private fun waitForStop() {
        stopping?.let { runCatching { it.get(20, java.util.concurrent.TimeUnit.SECONDS) } }
        stopping = null
    }

    /** A real request through the core's SOCKS port: SOCKS5, then HTTP to Google's 204 check. */
    private fun works(port: Int): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 3_000)
            s.soTimeout = 10_000
            val out = s.getOutputStream()
            val input = s.getInputStream()
            out.write(byteArrayOf(5, 1, 0))
            if (input.read() != 5 || input.read() != 0) return false
            val host = "connectivitycheck.gstatic.com".toByteArray()
            out.write(byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host + byteArrayOf(0, 80))
            val reply = ByteArray(10)
            var n = 0
            while (n < 4) n += input.read(reply, n, 4 - n).also { if (it < 0) return false }
            if (reply[1].toInt() != 0) return false
            // The rest of the reply: the bound address, by its type.
            val skip = when (reply[3].toInt()) {
                1 -> 6
                4 -> 18
                else -> input.read() + 2
            }
            repeat(skip) { input.read() }
            out.write("GET /generate_204 HTTP/1.1\r\nHost: connectivitycheck.gstatic.com\r\nConnection: close\r\n\r\n".toByteArray())
            input.bufferedReader().readLine()?.contains(" 204") == true
        }
    }.getOrDefault(false)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun note(text: String) {
        runCatching { log.appendText("[firefox] $text\n") }
        Log.i(TAG, text)
    }

    companion object {
        const val LOG_FILE = "fox.log"
        private const val PINGS_FILE = "bridge-pings.json"
        private const val TAG = "Bridge"
        private const val START_MS = 20_000L
        private const val CONNECT_MS = 60_000L
        private const val MAX_LOG = 256 * 1024L

        @Volatile
        private var instance: FoxCore? = null

        fun get(context: Context): FoxCore = instance ?: synchronized(this) {
            instance ?: FoxCore(context.applicationContext).also { instance = it }
        }

        fun isAvailable(context: Context) = File(context.applicationInfo.nativeLibraryDir, "libfox.so").exists()
    }
}
