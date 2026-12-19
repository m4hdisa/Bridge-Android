package io.github.m4hdisa.bridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.Writer

/**
 * Proton VPN with the user's own Proton account (the free plan is enough), through Bridge's own
 * libproton.so (native/proton): it signs in, keeps the session and this phone's WireGuard key in
 * the app's private folder, and opens Proton's WireGuard servers as a local SOCKS port. Bridge never
 * keeps the password: it goes to the program once, on its input, and only the session stays.
 * Not made, sponsored or endorsed by Proton AG.
 */
object Proton {
    fun exe(context: Context) = File(context.applicationInfo.nativeLibraryDir, "libproton.so")

    fun dir(context: Context) = File(context.filesDir, "free/proton").also { it.mkdirs() }

    private fun userFile(context: Context) = File(dir(context), "bridge-user.txt")

    /** The account signed in, or null. */
    fun user(context: Context): String? = userFile(context).takeIf { File(dir(context), "session.json").exists() }?.let { runCatching { it.readText().trim() }.getOrNull() }?.ifEmpty { null }

    /** Where signing in stands, for the Servers page. */
    sealed interface Step {
        data object Idle : Step
        data object Working : Step
        /** Proton's site is blocked here: Bridge opens another way to reach it. */
        data object Routing : Step
        data object NeedCode : Step
        data class NeedCheck(val url: String) : Step
        data class Failed(val why: String) : Step
    }

    private fun log(context: Context) = File(context.filesDir, BridgeVpnService.WARP_LOG_FILE)

    private fun note(context: Context, text: String) {
        runCatching { log(context).appendText("$text\n") }
    }

    /**
     * A tunnel only for Proton's API (signing in, the server list, this phone's key) where the API is
     * blocked: one of the user's own servers, else WARP, Psiphon, Lantern or Tor. WireGuard itself still goes straight,
     * since Proton's servers are often reachable where its site isn't.
     */
    fun apiRoute(context: Context, halt: () -> Boolean): Opened? {
        note(context, "Proton VPN: its site is filtered here, so Bridge reaches it through another of its ways")
        val log = log(context)
        fun works(o: Opened) = Net.pingThroughSocks(o.port, 12_000)
        for (server in Store(context).servers.filter { OwnRelay.usable(it) }.take(2)) {
            if (halt()) return null
            val o = runCatching { OwnRelay.open(context, server, log) }.getOrNull() ?: continue
            if (works(o)) return o.also { note(context, "Proton VPN: reaching its API through ${server.name}") }
            o.stop()
        }
        // Each of Bridge's own ways in turn, the quick ones first.
        val tries: List<Pair<WayKind, (WarpRunner, FreeWays) -> Opened>> = listOf(
            WayKind.Warp to { w: WarpRunner, _: FreeWays -> w.openApart(halt) },
            WayKind.Psiphon to { w: WarpRunner, _: FreeWays -> w.openPsiphon("", null, "proton-api", halt) },
            WayKind.Lantern to { _: WarpRunner, f: FreeWays -> f.openLantern("", FreeWays.Options(cancelled = halt)) },
            WayKind.Tor to { _: WarpRunner, f: FreeWays -> f.openTor("", FreeWays.Options(apart = "sign-in-proton", cancelled = halt)) },
        )
        for ((kind, open) in tries) {
            if (halt()) return null
            if (!FreeWays.isInstalled(context, kind)) continue
            note(context, "Proton VPN: trying to reach its API through ${kind.label}")
            val runner = WarpRunner(context, log)
            val free = FreeWays(context) { note(context, it) }
            val o = runCatching { open(runner, free) }.onFailure { note(context, "Proton VPN: ${kind.label} didn't open (${it.message})") }.getOrNull()
            if (o != null && works(o)) {
                note(context, "Proton VPN: reaching its API through ${kind.label}")
                return Opened(o.port, check = { o.alive }) { o.stop(); runner.stop(); free.stop() }
            }
            o?.stop()
            runner.stop()
            free.stop()
        }
        note(context, "Proton VPN: none of Bridge's ways reached its API")
        return null
    }

    fun proxyArgs(route: Opened?) = route?.let { listOf("--api-proxy", "127.0.0.1:${it.port}") }.orEmpty()

    /** The phone's own DNS servers: a Go program on Android can't find them by itself. */
    private fun dns(context: Context): List<String> = runCatching {
        val c = context.getSystemService(ConnectivityManager::class.java)
        fun real(n: android.net.Network) = c.getNetworkCapabilities(n)?.let { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) } == true
        @Suppress("DEPRECATION")
        val n = c.activeNetwork?.takeIf { real(it) } ?: c.allNetworks.firstOrNull { real(it) }
        val servers = n?.let { c.getLinkProperties(it)?.dnsServers?.mapNotNull { a -> a.hostAddress } }.orEmpty()
        if (servers.isEmpty()) emptyList() else listOf("--dns", servers.joinToString(","))
    }.getOrDefault(emptyList())

    /**
     * Whether connecting needs Proton's API: not while this phone's key is good for over an hour and
     * the server list from last time is kept.
     */
    fun needsApi(context: Context): Boolean = runCatching {
        if (!File(dir(context), "servers.json").exists()) return true
        val expires = JSONObject(File(dir(context), "key.json").readText()).optLong("Expires")
        expires * 1000 < System.currentTimeMillis() + 3_600_000
    }.getOrDefault(true)

    /** Whether the program's answer means Proton's API couldn't be reached at all. */
    fun unreachable(why: String) = why.contains("didn't answer")

    fun start(context: Context, args: List<String>): Process {
        val builder = ProcessBuilder(listOf(exe(context).path) + args + listOf("--data", dir(context).path) + dns(context)).directory(dir(context)).redirectErrorStream(true)
        builder.environment()["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
        builder.environment()["HOME"] = dir(context).path
        builder.environment()["TMPDIR"] = context.cacheDir.path
        return builder.start()
    }

    /** One sign-in: the program asks for a code or Proton's check when it needs one. */
    class Login(private val context: Context, user: String, password: String, private val onStep: (Step, String?) -> Unit) {
        @Volatile private var process: Process? = null
        @Volatile private var input: Writer? = null
        @Volatile private var route: Opened? = null
        @Volatile private var cancelled = false

        init {
            Thread {
                // Proton's site is filtered in Iran: it is reached through another of Bridge's ways
                // first, and straight only when none of them opens.
                onStep(Step.Routing, null)
                route = apiRoute(context) { cancelled }
                if (cancelled) return@Thread route?.stop() ?: Unit
                onStep(Step.Working, null)
                var why = attempt(user, password)
                route?.stop()
                if (why != null && route == null && unreachable(why)) why = "Proton's site doesn't answer on this network, and none of Bridge's ways reached it"
                if (why != null && !cancelled) onStep(Step.Failed(why), null)
            }.apply { isDaemon = true }.start()
        }

        /** One run of the sign-in; null when it worked, else why not. */
        private fun attempt(user: String, password: String): String? {
            val p = runCatching { start(context, listOf("login") + proxyArgs(route)) }.getOrElse { return it.message ?: "Proton VPN isn't in this build" }
            process = p
            input = p.outputStream.bufferedWriter()
            write(user.trim())
            write(password)
            var last = ""
            var result: String? = "Proton's sign-in stopped"
            runCatching {
                p.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val t = line.removePrefix("BRIDGE-PROTON ")
                        if (t == line) {
                            if (line.isNotBlank()) last = line.take(200)
                            return@forEach
                        }
                        when {
                            t == "CODE" -> onStep(Step.NeedCode, null)
                            t.startsWith("CHECK ") -> onStep(Step.NeedCheck(t.removePrefix("CHECK ")), null)
                            t.startsWith("OK ") -> {
                                result = null
                                val who = runCatching { JSONObject(t.removePrefix("OK ")).optString("user") }.getOrNull()?.ifEmpty { null } ?: user.trim()
                                runCatching { userFile(context).writeText(who) }
                                onStep(Step.Idle, who)
                            }
                            t.startsWith("ERROR ") -> result = t.removePrefix("ERROR ")
                        }
                    }
                }
            }
            note(context, "Proton VPN sign-in: ${result ?: "signed in"}")
            return if (result == "Proton's sign-in stopped" && last.isNotEmpty()) last else result
        }

        private fun write(line: String) = runCatching {
            input?.apply {
                write(line + "\n")
                flush()
            }
        }

        /** The code from the authenticator app. */
        fun code(code: String) = write(code.trim())

        /** Proton's check was passed: its token and the kind of check. */
        fun checked(token: String, type: String) = write("$token $type")

        fun cancel() {
            cancelled = true
            process?.destroy()
            route?.stop()
        }
    }

    fun signOut(context: Context) {
        runCatching {
            val p = start(context, listOf("logout"))
            p.inputStream.bufferedReader().readText()
        }
        File(dir(context), "session.json").delete()
        File(dir(context), "key.json").delete()
        userFile(context).delete()
        File(context.filesDir, "free/bridge-places-proton.json").delete()
    }

    /** The countries this account can use, as the other networks' places. */
    fun places(context: Context): List<FreePlace> {
        val route = apiRoute(context) { false }
        val out = try {
            start(context, listOf("places") + proxyArgs(route)).inputStream.bufferedReader().readText()
        } finally {
            route?.stop()
        }
        val line = out.lines().firstOrNull { it.startsWith("BRIDGE-PROTON PLACES ") } ?: run {
            val why = out.lines().firstOrNull { it.startsWith("BRIDGE-PROTON ERROR ") }?.removePrefix("BRIDGE-PROTON ERROR ")
            throw IOException(why ?: "Proton gave no countries")
        }
        val a = org.json.JSONArray(line.removePrefix("BRIDGE-PROTON PLACES "))
        runCatching { File(context.filesDir, "free/bridge-places-proton.json").writeText(a.toString()) }
        return (0 until a.length()).map { a.getJSONObject(it) }.map { FreePlace(it.getString("code"), it.optString("country").ifEmpty { null }?.uppercase(), it.optString("name")) }
    }
}
