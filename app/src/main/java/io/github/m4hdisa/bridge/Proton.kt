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
        /** Proton's site is blocked here: Bridge opens another way to reach it; `via` is the one being tried. */
        data class Routing(val via: String? = null) : Step
        /** `again`: the last code didn't work, and Proton allows another try. */
        data class NeedCode(val again: Boolean = false) : Step
        /** `proxyPort`: the local SOCKS port of the way in, so the check page loads from the same address as the sign-in. */
        data class NeedCheck(val url: String, val proxyPort: Int? = null) : Step
        /** `code`: Proton's number for the error (or one of Bridge's below), so the page can word it in the user's language. */
        data class Failed(val why: String, val code: Int? = null) : Step
    }

    /** Proton locked the account itself ("unusual activity"): another try from another address keeps the lock on. */
    private val LOCKED = Regex("unusual activity|limited access", RegexOption.IGNORE_CASE)

    /** Bridge's own codes for [Step.Failed], next to Proton's (8002, 2028, ...). */
    const val UNREACHABLE = -1
    const val TIMED_OUT = -2

    /** A sign-in that hasn't ended by then is stopped, so nothing waits forever. */
    private const val LOGIN_LIMIT_MS = 10 * 60_000L

    private fun log(context: Context) = File(context.filesDir, BridgeVpnService.WARP_LOG_FILE)

    private fun note(context: Context, text: String) {
        runCatching { log(context).appendText("$text\n") }
    }

    /**
     * A tunnel only for Proton's API (signing in, the server list, this phone's key) where the API is
     * blocked: one of the user's own servers, else WARP, Psiphon, Lantern or Tor. WireGuard itself still goes straight,
     * since Proton's servers are often reachable where its site isn't.
     *
     * Never Firefox VPN (it spends the user's Mozilla data), and never two at once: a route that is
     * already open (say, for a sign-in or another try at connecting) is shared, and each way is tried
     * at most once per call.
     */
    /**
     * `only`: the way the user picked for signing in ("warp", "psiphon", "lantern", "tor" or "server:<id>");
     * only that one is tried, opened for this sign-in alone.
     */
    fun apiRoute(context: Context, halt: () -> Boolean, onVia: ((String) -> Unit)? = null, skip: Set<String> = emptySet(), only: String? = null): Opened? {
        if (only == null) return sharedRoute(context, halt, onVia, skip)
        val route = openRoute(context, halt, onVia, skip, only) ?: return null
        return Opened(route.port, check = { route.alive }) { route.stop() }
    }

    private fun sharedRoute(context: Context, halt: () -> Boolean, onVia: ((String) -> Unit)?, skip: Set<String>): Opened? = synchronized(routeLock) {
        val open = shared?.takeIf { it.alive && skip.isEmpty() }
        if (open == null) shared?.stop()
        shared = open
        val route = open ?: openRoute(context, halt, onVia, skip)?.also { shared = it; users = 0 }
        if (route == null) return@synchronized null
        if (open != null) note(context, "Proton VPN: reaching its API through the way already open for it")
        users++
        var stopped = false
        Opened(route.port, check = { route.alive }) {
            synchronized(routeLock) {
                if (stopped) return@synchronized
                stopped = true
                if (--users <= 0 && shared === route) {
                    shared = null
                    route.stop()
                }
            }
        }
    }

    private val routeLock = Any()
    private var shared: Opened? = null
    private var users = 0

    private fun openRoute(context: Context, halt: () -> Boolean, onVia: ((String) -> Unit)?, skip: Set<String> = emptySet(), only: String? = null): Opened? {
        note(context, if (only == null) "Proton VPN: its site is filtered here, so Bridge reaches it through another of its ways" else "Proton VPN: signing in only through the way chosen ($only)")
        val log = log(context)
        fun works(o: Opened) = Net.pingThroughSocks(o.port, 12_000)
        val own = Store(context).servers.filter { OwnRelay.usable(it) && it.name !in skip }
        for (server in if (only == null) own.take(2) else own.filter { "server:${it.id}" == only }) {
            if (halt()) return null
            onVia?.invoke(server.name)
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
            if (kind.label in skip) continue
            if (only != null && only != kind.id) continue
            if (!FreeWays.isInstalled(context, kind)) continue
            note(context, "Proton VPN: trying to reach its API through ${kind.label}")
            onVia?.invoke(kind.label)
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

    fun start(context: Context, args: List<String>, data: File = dir(context)): Process {
        val builder = ProcessBuilder(listOf(exe(context).path) + args + listOf("--data", data.path) + dns(context)).directory(data).redirectErrorStream(true)
        CaCerts.apply(context, builder.environment())
        builder.environment()["HOME"] = dir(context).path
        builder.environment()["TMPDIR"] = context.cacheDir.path
        return builder.start()
    }

    /** One sign-in: the program asks for a code or Proton's check when it needs one. */
    /** `signInVia`: "auto", "direct" (no other way), or the one way picked (see [apiRoute]). */
    class Login(private val context: Context, user: String, password: String, signInVia: String = "auto", private val onStep: (Step, String?) -> Unit) {
        @Volatile private var process: Process? = null
        @Volatile private var input: Writer? = null
        @Volatile private var route: Opened? = null
        @Volatile private var cancelled = false
        @Volatile private var ended = false

        init {
            Thread {
                try {
                    // Proton's site is filtered in Iran: it is reached through another of Bridge's ways
                    // first, and straight only when none of them opens.
                    // Proton's "too many tries" (2028) is often about the address: once, it is asked again through another way.
                    val skip = mutableSetOf<String>()
                    var round = 0
                    while (true) {
                        var via: String? = null
                        onStep(Step.Routing(), null)
                        route = if (signInVia == "direct") null.also { note(context, "Proton VPN sign-in: straight to Proton, as chosen") }
                        else apiRoute(context, { cancelled }, { v -> via = v; if (!cancelled) onStep(Step.Routing(v), null) }, skip, signInVia.takeIf { it != "auto" })
                        if (cancelled) break
                        onStep(Step.Working, null)
                        val failed = attempt(user, password)
                        val used = via
                        if (failed != null && !cancelled && failed.code == 2028 && used != null && round < 1 && !LOCKED.containsMatchIn(failed.why)) {
                            note(context, "Proton VPN sign-in: too many tries through $used; trying another way")
                            skip += used
                            round++
                            synchronized(this) { route.also { route = null } }?.stop()
                            continue
                        }
                        if (failed != null && !cancelled) onStep(failed, null)
                        break
                    }
                } catch (e: Throwable) {
                    if (!cancelled) onStep(Step.Failed(e.message ?: e.javaClass.simpleName), null)
                } finally {
                    ended = true
                    // Whatever the end (signed in, failed or cancelled), the way in and the program go.
                    close()
                }
            }.apply { isDaemon = true }.start()
            // A watchdog: a sign-in still going after the limit is stopped and reported.
            Thread {
                val until = System.currentTimeMillis() + LOGIN_LIMIT_MS
                while (!ended && !cancelled && System.currentTimeMillis() < until) runCatching { Thread.sleep(1000) }
                if (!ended && !cancelled) {
                    cancel()
                    note(context, "Proton VPN sign-in: stopped after ${LOGIN_LIMIT_MS / 60_000} minutes")
                    onStep(Step.Failed("Signing in took too long", TIMED_OUT), null)
                }
            }.apply { isDaemon = true }.start()
        }

        /** One run of the sign-in; null when it worked, else why not. */
        private fun attempt(user: String, password: String): Step.Failed? {
            val p = runCatching { start(context, listOf("login") + proxyArgs(route)) }.getOrElse { return Step.Failed(it.message ?: "Proton VPN isn't in this build") }
            process = p
            if (cancelled) {
                p.destroy()
                return null
            }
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
                            t == "CODE" -> onStep(Step.NeedCode(), null)
                            t.startsWith("CODE ") -> onStep(Step.NeedCode(again = true), null)
                            t.startsWith("CHECK ") -> onStep(Step.NeedCheck(t.removePrefix("CHECK "), route?.port), null)
                            // The countries come during the sign-in, through the same way in, so no second way is opened for them.
                            t.startsWith("PLACES ") -> runCatching { File(context.filesDir, "free/bridge-places-proton.json").writeText(org.json.JSONArray(t.removePrefix("PLACES ")).toString()) }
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
            val why = result ?: return null
            if (why == "Proton's sign-in stopped" && last.isNotEmpty()) return Step.Failed(last)
            // "8002 the e-mail or the password is wrong": Proton's number first, when it gave one.
            val coded = Regex("^(\\d{3,6}) (.*)$").find(why)
            val code = coded?.groupValues?.get(1)?.toIntOrNull()
            val text = coded?.groupValues?.get(2) ?: why
            if (route == null && unreachable(text)) return Step.Failed("Proton's site doesn't answer on this network, and none of Bridge's ways reached it", UNREACHABLE)
            return Step.Failed(text, code)
        }

        private fun write(line: String) = runCatching {
            input?.apply {
                write(line + "\n")
                flush()
            }
        }

        /** The code from the authenticator app, or a recovery code. */
        fun code(code: String) = write(code.trim())

        /** Proton's check was passed: its token and the kind of check. */
        fun checked(token: String, type: String) = write("$token $type")

        /** Stops the program and the way in, once. */
        private fun close() {
            process?.destroy()
            val r = synchronized(this) { route.also { route = null } }
            r?.stop()
        }

        fun cancel() {
            cancelled = true
            close()
        }
    }

    /**
     * Signs out at once on this phone: the session moves to a folder of its own, so the page shows
     * signed-out right away and a new sign-in can't be wiped by this one. Telling Proton to end the
     * session then runs in the background, through a way in, with a short limit; if it fails, the
     * session just expires on Proton's side.
     */
    fun signOut(context: Context) {
        val d = dir(context)
        val out = File(d, "signing-out-${System.currentTimeMillis()}")
        val session = File(d, "session.json")
        val moved = session.exists() && out.mkdirs() && session.renameTo(File(out, "session.json"))
        session.delete()
        File(d, "key.json").delete()
        userFile(context).delete()
        File(context.filesDir, "free/bridge-places-proton.json").delete()
        if (!moved) {
            out.deleteRecursively()
            return
        }
        Thread {
            val until = System.currentTimeMillis() + 90_000
            var route: Opened? = null
            try {
                route = apiRoute(context, { System.currentTimeMillis() > until })
                val p = start(context, listOf("logout") + proxyArgs(route), out)
                Thread { runCatching { p.inputStream.bufferedReader().readText() } }.apply { isDaemon = true }.start()
                while (System.currentTimeMillis() < until && Programs.exitCode(p) == null) Thread.sleep(250)
                p.destroy()
            } catch (_: Throwable) {
                // Ending the session on Proton's side is only a courtesy; this phone is signed out already.
            } finally {
                route?.stop()
                out.deleteRecursively()
            }
        }.apply { isDaemon = true }.start()
    }

    /** The countries this account can use, as the other networks' places. */
    fun places(context: Context): List<FreePlace> {
        val route = apiRoute(context, { false })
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
