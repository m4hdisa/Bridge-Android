package io.github.m4hdisa.bridge

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.Writer
import java.net.InetSocketAddress
import java.net.Socket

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

    private const val API_HOST = "vpn-api.proton.me"

    /** Whether Proton's API can be reached on the phone's own line; in Iran it usually can't. */
    fun reachable(): Boolean = runCatching { Socket().use { it.connect(InetSocketAddress(API_HOST, 443), 6_000) } }.isSuccess

    private fun log(context: Context) = File(context.filesDir, BridgeVpnService.WARP_LOG_FILE)

    private fun note(context: Context, text: String) {
        runCatching { log(context).appendText("$text\n") }
    }

    /**
     * A tunnel only for Proton's API (signing in, the server list, this phone's key) where the API is
     * blocked: one of the user's own servers, else WARP, else Tor. WireGuard itself still goes straight,
     * since Proton's servers are often reachable where its site isn't.
     */
    fun apiRoute(context: Context, halt: () -> Boolean): Opened? {
        note(context, "Proton VPN: its API can't be reached from this network, so Bridge reaches it through another way")
        val log = log(context)
        fun works(o: Opened) = Net.pingThroughSocks(o.port, 12_000)
        for (server in Store(context).servers.filter { OwnRelay.usable(it) }.take(2)) {
            if (halt()) return null
            val o = runCatching { OwnRelay.open(context, server, log) }.getOrNull() ?: continue
            if (works(o)) return o.also { note(context, "Proton VPN: reaching its API through ${server.name}") }
            o.stop()
        }
        if (halt()) return null
        if (WarpRunner.isAvailable(context)) {
            val runner = WarpRunner(context, log)
            val o = runCatching { runner.openApart(halt) }.getOrNull()
            if (o != null && works(o)) {
                note(context, "Proton VPN: reaching its API through WARP")
                return Opened(o.port, check = { o.alive }) { o.stop(); runner.stop() }
            }
            o?.stop()
            runner.stop()
        }
        if (halt() || !FreeWays.isInstalled(context, WayKind.Tor)) return null
        val free = FreeWays(context) { note(context, it) }
        val o = runCatching { free.openTor("", FreeWays.Options(apart = "sign-in-proton", cancelled = halt)) }.getOrNull()
        if (o != null) {
            note(context, "Proton VPN: reaching its API through Tor")
            return Opened(o.port, check = { o.alive }) { o.stop(); free.stop() }
        }
        free.stop()
        return null
    }

    fun proxyArgs(route: Opened?) = route?.let { listOf("--api-proxy", "127.0.0.1:${it.port}") }.orEmpty()

    fun start(context: Context, args: List<String>): Process {
        val builder = ProcessBuilder(listOf(exe(context).path) + args + listOf("--data", dir(context).path)).directory(dir(context)).redirectErrorStream(true)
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
                if (!reachable()) {
                    onStep(Step.Routing, null)
                    route = apiRoute(context) { cancelled }
                    if (cancelled) return@Thread route?.stop() ?: Unit
                    if (route == null) return@Thread onStep(Step.Failed("Proton's site is blocked on this network, and no other way to it opened"), null)
                    onStep(Step.Working, null)
                }
                val p = runCatching { start(context, listOf("login") + proxyArgs(route)) }.getOrElse {
                    route?.stop()
                    return@Thread onStep(Step.Failed(it.message ?: "Proton VPN isn't in this build"), null)
                }
                process = p
                input = p.outputStream.bufferedWriter()
                write(user.trim())
                write(password)
                var last = ""
                var done = false
                runCatching {
                    p.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            val t = line.removePrefix("BRIDGE-PROTON ")
                            if (t == line) { if (line.isNotBlank()) last = line.take(200); return@forEach }
                            when {
                                t == "CODE" -> onStep(Step.NeedCode, null)
                                t.startsWith("CHECK ") -> onStep(Step.NeedCheck(t.removePrefix("CHECK ")), null)
                                t.startsWith("OK ") -> {
                                    done = true
                                    val who = runCatching { JSONObject(t.removePrefix("OK ")).optString("user") }.getOrNull()?.ifEmpty { null } ?: user.trim()
                                    runCatching { userFile(context).writeText(who) }
                                    onStep(Step.Idle, who)
                                }
                                t.startsWith("ERROR ") -> { done = true; onStep(Step.Failed(t.removePrefix("ERROR ")), null) }
                            }
                        }
                    }
                }
                route?.stop()
                if (!done && !cancelled) onStep(Step.Failed(last.ifEmpty { "Proton's sign-in stopped" }), null)
            }.apply { isDaemon = true }.start()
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
        val route = if (reachable()) null else apiRoute(context) { false }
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
