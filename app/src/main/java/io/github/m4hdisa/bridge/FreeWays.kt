package io.github.m4hdisa.bridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

/** An open tunnel: its local SOCKS port, what runs it, and how to end it. */
class Opened(val port: Int, private val process: Process? = null, private val check: (() -> Boolean)? = null, private val close: () -> Unit) {
    val alive get() = check?.invoke() ?: (process == null || Programs.exitCode(process) == null)

    fun stop() = runCatching { close() }.let {}
}

/** Running Bridge's helper programs, the same on every Android version it supports. */
object Programs {
    fun exitCode(p: Process): Int? = try {
        p.exitValue()
    } catch (_: IllegalThreadStateException) {
        null
    }

    fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    /** Waits up to `ms`, in short steps, until `over`. */
    fun pause(ms: Long, over: () -> Boolean) {
        val until = System.nanoTime() + ms * 1_000_000
        while (!over() && System.nanoTime() < until) Thread.sleep(100)
    }
}

/** A bridge of Tor's that answered a test, and how quickly. */
data class TorBridge(val line: String, val ms: Int)

/** A location a network offers: its own code, and the country it is in when the code says. */
data class FreePlace(val code: String, val country: String?, val name: String)

/**
 * Opera's free VPN, VeePN's free locations, VPN Gate's volunteer servers, and Tor: networks that
 * each end as a local SOCKS5 port, for sing-box to use or for another tunnel to run inside or
 * around (see Tunnels). As on Windows (src/main/ways.ts). The first three run in Bridge's own
 * libfree.so (native/free); Tor is the Tor Project's own program with its lyrebird for bridges.
 * None is made, sponsored or endorsed by the companies and the projects behind those networks.
 */
class FreeWays(private val context: Context, private val note: (String) -> Unit) {
    // Lantern repeats the same error every few seconds while its servers are out of reach; in the Logs page
    // (its last 800 lines) that pushed out everything else. Each message goes in once, at most 15 a run.
    private val lanternSeen = HashSet<String>()
    private fun noteLantern(line: String) {
        val key = line.replace(Regex("time=\"[^\"]*\""), "").replace(Regex("\\[(ipv4|ipv6|domain)]|\\d+(\\.\\d+)?(ms|s)\\b"), "").trim()
        synchronized(lanternSeen) {
            if (lanternSeen.size >= 15 || !lanternSeen.add(key)) return
            if (lanternSeen.size == 15) return note("[lantern] ${line.take(300)} (more of Lantern's messages left out)")
        }
        note("[lantern] ${line.take(300)}")
    }
    private val libs = File(context.applicationInfo.nativeLibraryDir)
    private val exe = File(libs, "libfree.so")
    private val torExe = File(libs, "libtor.so")
    private val lyrebird = File(libs, "liblyrebird.so")
    private val lanternExe = File(libs, "liblantern.so")
    private val dir = File(context.filesDir, "free")
    private val torDir = File(dir, "tor")
    private val running = CopyOnWriteArraySet<Process>()

    class Options(
        /** The local SOCKS port of the tunnel it runs inside; null uses the phone's own line. */
        val through: Int? = null,
        /** What that tunnel is, for a data folder of its own. */
        val inside: String? = null,
        /** Set for a Tor that only carries a sign-in: it keeps its files apart, since another Tor may be running. */
        val apart: String? = null,
        val progress: (Int, String) -> Unit = { _, _ -> },
        val cancelled: () -> Boolean,
    )

    /** The network's own API didn't answer, so there was no server to try. */
    private class SignInFailed(message: String) : IOException(message)

    fun installed(kind: WayKind): Boolean = isInstalled(context, kind)

    /** Ends every program started here. */
    fun stop() {
        for (p in running) p.destroy()
        running.clear()
    }

    private fun run(args: List<String>, env: Map<String, String> = emptyMap(), onLine: (String) -> Unit): Process {
        dir.mkdirs()
        val builder = ProcessBuilder(args).directory(dir).redirectErrorStream(true)
        // Go looks for certificates in Linux folders; Android keeps them here.
        CaCerts.apply(context, builder.environment())
        builder.environment()["HOME"] = dir.path
        builder.environment()["TMPDIR"] = context.cacheDir.path
        builder.environment().putAll(env)
        val p = builder.start()
        running += p
        Thread {
            runCatching { p.inputStream.bufferedReader().useLines { lines -> lines.forEach { if (it.isNotBlank()) onLine(it.trim()) } } }
            running -= p
        }.apply { isDaemon = true }.start()
        return p
    }

    private fun end(p: Process) {
        p.destroy()
        running -= p
    }

    /** libfree.so prints one JSON event a line. */
    private fun runFree(args: List<String>, tag: String, onEvent: (JSONObject) -> Unit): Process {
        if (!exe.exists()) throw IOException("this build has no libfree.so")
        return run(listOf(exe.path) + args) { line ->
            val e = runCatching { JSONObject(line) }.getOrNull() ?: return@run note("[$tag] $line")
            if (e.optString("type") == "log") note("[$tag] ${e.optString("text")}")
            onEvent(e)
        }
    }

    // ---------- Opera, VeePN and VPN Gate ----------

    private fun placesFile(kind: WayKind) = File(dir, "bridge-places-${kind.id}.json")

    /** The locations a network offered last; empty until it has been asked once. */
    fun knownPlaces(kind: WayKind): List<FreePlace> = runCatching { readPlaces(JSONArray(placesFile(kind).readText())) }.getOrDefault(emptyList())

    private fun readPlaces(a: JSONArray): List<FreePlace> = (0 until a.length()).map { a.getJSONObject(it) }.map {
        FreePlace(it.getString("code"), it.optString("country").ifEmpty { null }?.uppercase(), it.optString("name"))
    }

    private fun keepPlaces(kind: WayKind, e: JSONObject) {
        val a = e.optJSONArray("locations")?.takeIf { it.length() > 0 } ?: return
        runCatching { placesFile(kind).writeText(a.toString()) }
    }

    /** Asks a network for its locations, when none are known yet. Takes a few seconds. */
    fun findPlaces(kind: WayKind): List<FreePlace> {
        knownPlaces(kind).takeIf { it.isNotEmpty() }?.let { return it }
        if (!installed(kind)) return emptyList()
        if (kind == WayKind.Lantern) return findLanternPlaces()
        if (kind == WayKind.Proton) return runCatching { Proton.places(context) }.getOrElse { note("Proton VPN: no countries (${it.message})"); emptyList() }
        val p = runFree(listOf(kind.id, "--locations", "--dir", dir.path), kind.id) { if (it.optString("type") == "locations") keepPlaces(kind, it) }
        Programs.pause(PLACES_MS) { Programs.exitCode(p) != null }
        // Its last line may still be on its way to the file.
        Programs.pause(500) { knownPlaces(kind).isNotEmpty() }
        end(p)
        return knownPlaces(kind)
    }

    /**
     * `patient` (see native/free): the network is asked again for a while when it has no server to give.
     * Without it that counts as signing in not working from here, and Tor is tried for it. As on Windows (ways.ts).
     */
    fun openNetwork(kind: WayKind, location: String, o: Options): Opened = try {
        startNetwork(kind, location, o, null, patient = o.through != null || !installed(WayKind.Tor))
    } catch (e: SignInFailed) {
        if (o.through != null || o.cancelled() || !installed(WayKind.Tor)) throw e
        // Only signing in fails from here: do that one thing through Tor, then go straight to the servers.
        // Opera's API tells Iranian addresses it has no server, whatever the hour; its servers take them.
        note("${kind.label}: signing in from this network gives no server (${e.message}), so Bridge signs in through Tor")
        o.progress(R.string.progress_sign_in_tor, kind.label)
        val tor = try {
            openTor("", Options(apart = "sign-in-${kind.id}", cancelled = o.cancelled))
        } catch (why: IOException) {
            if (o.cancelled()) throw why
            note("${kind.label}: Tor didn't open either (${why.message}), so Bridge goes on asking from here")
            null
        }
        if (tor == null) {
            startNetwork(kind, location, o, null, patient = true)
        } else {
            try {
                startNetwork(kind, location, o, tor.port, patient = true)
            } finally {
                tor.stop()
            }
        }
    }

    private fun startNetwork(kind: WayKind, location: String, o: Options, signInThrough: Int?, patient: Boolean): Opened {
        val port = Programs.freePort()
        val args = buildList {
            addAll(listOf(kind.id, "--bind", "127.0.0.1:$port", "--dir", dir.path))
            if (location.isNotEmpty()) addAll(listOf("--region", location))
            o.through?.let { addAll(listOf("--upstream", "127.0.0.1:$it")) }
            if (patient) add("--patient")
            signInThrough?.let { addAll(listOf("--api-proxy", "127.0.0.1:$it")) }
        }
        val said = LinkedBlockingQueue<Any>()
        val p = runFree(args, kind.id) { e ->
            when (e.optString("type")) {
                "locations" -> keepPlaces(kind, e)
                "ready" -> said.offer(true)
                "error" -> said.offer(if (e.optBoolean("signIn")) SignInFailed(e.optString("text")) else IOException(e.optString("text")))
            }
        }
        val until = System.currentTimeMillis() + READY_MS
        while (true) {
            val answer = said.poll(150, TimeUnit.MILLISECONDS)
            if (answer == true) return Opened(port, p) { end(p) }
            val ended = Programs.exitCode(p) != null
            if (answer == null && !ended && !o.cancelled() && System.currentTimeMillis() < until) continue
            // Its reason may come just after it ended.
            val why = answer as? IOException ?: (if (ended) said.poll(500, TimeUnit.MILLISECONDS) as? IOException else null)
            end(p)
            throw why ?: IOException(if (o.cancelled()) "cancelled" else if (ended) "${kind.label} stopped" else "${kind.label} did not connect within ${READY_MS / 1000} s")
        }
    }

    // ---------- Lantern ----------

    private val lanternDir get() = File(dir, "lantern")

    /** "BRIDGE-LANTERN PLACES [...]": Lantern's countries, kept as the other networks' are. */
    private fun lanternPlaces(line: String): Boolean {
        val json = line.removePrefix("BRIDGE-LANTERN PLACES ").takeIf { it != line } ?: return false
        runCatching { keepPlaces(WayKind.Lantern, JSONObject().put("locations", JSONArray(json))) }
        return true
    }

    /**
     * One Lantern at a time: its settings and its device id live in one folder, which two cores
     * shouldn't share. Null when another one is still running.
     */
    private fun runLantern(args: List<String>, onLine: (String) -> Unit): Process? = synchronized(LANTERN_LOCK) {
        val listing = "--list" in args
        lantern?.takeIf { Programs.exitCode(it) == null }?.let { running ->
            // A connection doesn't wait for, or fail on, a run that only asks for the countries (Windows
            // never makes it wait either): that one ends. Another connection's Lantern stays.
            if (listing || !lanternListing) return null
            end(running)
            runCatching { running.waitFor(2, TimeUnit.SECONDS) }
        }
        lanternDir.mkdirs()
        run(listOf(lanternExe.path) + args + listOf("--data", lanternDir.path) + realNetwork(), onLine = onLine).also {
            lantern = it
            lanternListing = listing
        }
    }

    /**
     * The phone's real network (Wi-Fi or mobile data) for Lantern's core: Android doesn't let its
     * sing-box look it up (netlink), so Bridge tells it. Bridge is left out of its own VPN, so the
     * active network is the real one; when it isn't, the first network with internet that isn't a VPN.
     */
    private fun realNetwork(): List<String> = runCatching {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        fun real(n: android.net.Network) = connectivity.getNetworkCapabilities(n)?.let {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } == true
        @Suppress("DEPRECATION")
        val network = connectivity.activeNetwork?.takeIf { real(it) } ?: connectivity.allNetworks.firstOrNull { real(it) } ?: return emptyList()
        val name = connectivity.getLinkProperties(network)?.interfaceName ?: return emptyList()
        val index = runCatching { NetworkInterface.getByName(name)?.index }.getOrNull() ?: 0
        val caps = connectivity.getNetworkCapabilities(network)
        val type = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
            else -> "wifi"
        }
        listOf("--iface", name, "--iface-index", "$index", "--iface-type", type)
    }.getOrDefault(emptyList())

    private fun findLanternPlaces(): List<FreePlace> {
        val p = runLantern(listOf("--list", "--timeout", "90s")) { line -> if (!lanternPlaces(line) && Regex("could not|level=(WARN|ERROR)").containsMatchIn(line)) noteLantern(line) } ?: return knownPlaces(WayKind.Lantern)
        Programs.pause(LANTERN_PLACES_MS) { Programs.exitCode(p) != null }
        Programs.pause(500) { knownPlaces(WayKind.Lantern).isNotEmpty() }
        end(p)
        return knownPlaces(WayKind.Lantern)
    }

    /**
     * Lantern's own client core (radiance) as a local SOCKS/HTTP proxy: it fetches its servers through
     * its own ways past filtering. Inside a relay (`o.through`), its servers are dialled through that
     * relay's local SOCKS port (--through; Bridge's small hook inside radiance), and that run keeps its
     * files apart from the one without a relay. As on Windows (openLantern).
     */
    fun openLantern(location: String, o: Options): Opened {
        val port = Programs.freePort()
        note("Lantern: connecting${if (location.isNotEmpty()) ", leaving from $location" else ""}${o.through?.let { " through local SOCKS $it" } ?: ""}")
        val ready = AtomicBoolean(false)
        val problem = AtomicReference("")
        // Its last lines, and a Go crash's first line, for when it stops without saying why.
        val tail = ArrayDeque<String>()
        val crash = AtomicReference("")
        val args = listOf("--port", "$port", "--timeout", "${LANTERN_READY_MS / 1000}s") + (if (location.isNotEmpty()) listOf("--country", location) else emptyList()) +
            (o.through?.let { listOf("--through", "127.0.0.1:$it") } ?: emptyList())
        val p = runLantern(args) { line ->
            if (line.isNotBlank() && !line.startsWith("BRIDGE-LANTERN ")) synchronized(tail) {
                tail.addLast(line.trim())
                while (tail.size > LANTERN_TAIL) tail.removeFirst()
            }
            if (crash.get().isEmpty() && LANTERN_CRASH.containsMatchIn(line)) crash.set(line.trim())
            when {
                lanternPlaces(line) -> {}
                line.startsWith("BRIDGE-LANTERN CAP ") -> runCatching {
                    val c = JSONObject(line.removePrefix("BRIDGE-LANTERN CAP "))
                    val u = c.optJSONObject("usage")
                    fun mb(key: String) = ((u?.optString(key)?.toDoubleOrNull() ?: 0.0) / 1e6).toLong()
                    if (c.optBoolean("enabled") && u != null) note("Lantern: ${mb("bytesUsed")} of ${mb("bytesAllotted")} MB used; the free allowance renews ${u.optString("allotmentEndTime").ifEmpty { "later" }}")
                }
                line.startsWith("BRIDGE-LANTERN READY") -> {
                    ready.set(true)
                    note("Lantern: connected (local proxy $port)")
                }
                else -> {
                    if (Regex("could not|error|failed", RegexOption.IGNORE_CASE).containsMatchIn(line)) problem.set(line)
                    if (Regex("could not|level=(WARN|ERROR)").containsMatchIn(line)) noteLantern(line)
                }
            }
        } ?: throw IOException("Lantern is already open for another connection; it runs one at a time")
        val until = System.currentTimeMillis() + LANTERN_READY_MS + 10_000
        while (System.currentTimeMillis() < until && !o.cancelled() && Programs.exitCode(p) == null) {
            if (ready.get() && Net.pingThroughSocks(port, 10_000)) return Opened(port, p) { end(p) }
            Thread.sleep(250)
        }
        val code = Programs.exitCode(p)
        end(p)
        if (o.cancelled()) throw IOException("cancelled")
        if (code != null) Thread.sleep(300) // its last lines may still be on their way
        val last = synchronized(tail) { tail.toList() }
        if (code != null && last.isNotEmpty()) note("Lantern stopped (exit $code); its last lines:\n${last.joinToString("\n") { "  " + it.take(300) }}")
        throw IOException(
            when {
                code != null -> {
                    val why = crash.get().ifEmpty { problem.get() }.ifEmpty { last.lastOrNull().orEmpty() }
                    "Lantern stopped (${if (why.isNotEmpty()) "${why.take(300)}; " else ""}exit $code)"
                }
                ready.get() -> "Lantern connected, but nothing passed through it"
                else -> "Lantern did not connect within ${LANTERN_READY_MS / 1000} s"
            },
        )
    }

    // ---------- Proton VPN ----------

    /**
     * Proton VPN with the user's own account (see Proton): Proton's WireGuard servers in Bridge's own
     * network stack, as a local SOCKS port. WireGuard is UDP, so through another way (`o.through`) it
     * only goes inside one that carries UDP (Ways.CARRIES_UDP, or one of the user's own servers); then
     * WireGuard and Proton's API both go through it.
     */
    fun openProton(location: String, o: Options): Opened {
        if (Proton.user(context) == null) throw IOException("Sign in to Proton VPN first, on the Servers page")
        if (o.through != null) return startProton(location, o, null, o.through)
        // With this phone's key and the saved server list, Proton's site isn't needed: WireGuard goes straight.
        if (!Proton.needsApi(context)) {
            try {
                return startProton(location, o, null)
            } catch (e: IOException) {
                if (o.cancelled() || !Proton.unreachable(e.message.orEmpty())) throw e
            }
        }
        // Proton's site is filtered here: ask it through another of Bridge's ways, then go straight to the server.
        val route = Proton.apiRoute(context, o.cancelled)
        return try {
            startProton(location, o, route)
        } finally {
            route?.stop()
        }
    }

    private fun startProton(location: String, o: Options, route: Opened?, through: Int? = null): Opened {
        val port = Programs.freePort()
        note("Proton VPN: connecting${if (location.isNotEmpty()) ", leaving from $location" else ""}${through?.let { " through local SOCKS $it" } ?: ""}")
        val ready = AtomicBoolean(false)
        val problem = AtomicReference("")
        val args = listOf(Proton.exe(context).path, "connect", "--port", "$port", "--data", Proton.dir(context).path) + (if (location.isNotEmpty()) listOf("--country", location) else emptyList()) + Proton.proxyArgs(route) +
            (through?.let { listOf("--relay", "127.0.0.1:$it") } ?: emptyList())
        val p = run(args) { line ->
            val t = line.removePrefix("BRIDGE-PROTON ")
            when {
                t.startsWith("READY") -> {
                    ready.set(true)
                    note("Proton VPN: connected (local SOCKS $port)")
                }
                t.startsWith("SERVER ") -> note("Proton VPN: server ${t.removePrefix("SERVER ")}")
                t.startsWith("ERROR ") -> {
                    problem.set(t.removePrefix("ERROR "))
                    note("[proton] $t")
                }
                else -> note("[proton] ${t.take(300)}")
            }
        }
        val until = System.currentTimeMillis() + PROTON_READY_MS
        while (System.currentTimeMillis() < until && !o.cancelled() && Programs.exitCode(p) == null) {
            if (ready.get() && Net.pingThroughSocks(port, 10_000)) return Opened(port, p) { end(p) }
            Thread.sleep(250)
        }
        val ended = Programs.exitCode(p) != null
        // Its reason may come just after it ended.
        if (ended) Programs.pause(300) { problem.get().isNotEmpty() }
        end(p)
        if (o.cancelled()) throw IOException("cancelled")
        throw IOException(
            when {
                problem.get().isNotEmpty() -> "Proton VPN: ${problem.get().take(200)}"
                ended -> "Proton VPN stopped"
                ready.get() -> "Proton VPN connected, but nothing passed through it"
                else -> "Proton VPN did not connect within ${PROTON_READY_MS / 1000} s"
            },
        )
    }

    // ---------- Tor ----------

    /** Straight to Tor, over obfs4 and webtunnel bridges that answered, and over its two ways that look like other traffic; `startsAt` is when each begins if none is known to work here. */
    private enum class TorWay(val startsAt: Long) { Direct(0), Bridges(2_000), Snowflake(10_000), Meek(25_000) }

    private val stateFile get() = File(torDir, "bridge-state.json")

    private fun state(): JSONObject = runCatching { JSONObject(stateFile.readText()) }.getOrDefault(JSONObject())

    private fun saveState(change: JSONObject.() -> Unit): Unit = synchronized(STATE_LOCK) {
        torDir.mkdirs()
        runCatching { stateFile.writeText(state().apply(change).toString()) }
    }

    private fun lines(key: String): List<String> = state().optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()

    private val ownFile get() = File(torDir, "own-bridges.txt")

    /** The user's own bridges. */
    val ownBridges: List<String> get() = runCatching { Tor.bridgeLines(ownFile.readText()) }.getOrDefault(emptyList())

    fun setOwnBridges(text: String): List<String> {
        val lines = Tor.bridgeLines(text)
        torDir.mkdirs()
        ownFile.writeText(lines.joinToString("\n"))
        saveState {
            remove("last")
            if (lines.isNotEmpty()) put("last", TorWay.Bridges.name)
        }
        return lines
    }

    /** The bridges the Tor Project ships with its programs. */
    private fun shipped(kind: String): List<String> = runCatching {
        val all = context.assets.open("tor/pt_config.json").use { JSONObject(it.readBytes().toString(Charsets.UTF_8)) }.getJSONObject("bridges").getJSONArray(kind)
        Tor.bridgeLines((0 until all.length()).joinToString("\n") { all.getString(it) })
    }.getOrDefault(emptyList())

    /** Asks the Tor Project's own service which bridges it suggests for Iran, at most once a day. */
    private fun refreshBridges() {
        if (System.currentTimeMillis() - state().optLong("fetchedAt") < BRIDGES_FRESH_MS) return
        // Blocked on many networks in Iran: the bridges that ship with Tor are still there.
        runCatching {
            val c = URL(BRIDGES_URL).openConnection() as HttpsURLConnection
            try {
                c.connectTimeout = 8_000
                c.readTimeout = 8_000
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/vnd.api+json")
                c.outputStream.use { it.write("""{"country":"ir","transports":["obfs4","webtunnel","snowflake"]}""".toByteArray()) }
                val found = Tor.suggested(c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
                if (found.isEmpty()) return
                note("Tor: the Tor Project suggested ${found.size} bridge(s) for Iran")
                saveState { put("fetched", JSONArray(found)).put("fetchedAt", System.currentTimeMillis()) }
            } finally {
                c.disconnect()
            }
        }
    }

    /**
     * Tests the user's own bridges (or, without any, the suggested and shipped ones) with each
     * bridge's real handshake and returns the ones that answered, fastest first. Null when the test
     * itself couldn't run here: that says nothing about the bridges.
     */
    fun testBridges(cancelled: () -> Boolean = { false }): List<TorBridge>? {
        val all = bridgesToTest()
        if (all.isEmpty()) return emptyList()
        torDir.mkdirs()
        val file = File(torDir, "to-test-${System.nanoTime()}.txt")
        file.writeText(all.joinToString("\n"))
        val found = java.util.Collections.synchronizedList(mutableListOf<TorBridge>())
        return try {
            val p = runFree(listOf("bridges", "--lyrebird", lyrebird.path, "--file", file.path, "--dir", torDir.path, "--want", "$BRIDGES_WANTED"), "tor") { e ->
                if (e.optString("type") == "bridge" && e.optString("text").isNotEmpty()) found += TorBridge(e.getString("text"), e.optInt("ms"))
            }
            Programs.pause(BRIDGE_TEST_MS) { cancelled() || Programs.exitCode(p) != null }
            val code = Programs.exitCode(p)
            end(p)
            Thread.sleep(100)
            found.toList().ifEmpty { if (code != null && code != 0) null else emptyList() }
        } catch (_: IOException) {
            null
        } finally {
            file.delete()
        }
    }

    private fun bridgesToTest(): List<String> {
        val own = ownBridges
        if (own.isEmpty()) refreshBridges()
        return own.ifEmpty { lines("fetched") + shipped("obfs4") }.filter { it.startsWith("obfs4 ") || it.startsWith("webtunnel ") }.distinct()
    }

    private fun linesFor(way: TorWay, cancelled: () -> Boolean): List<String> = when (way) {
        TorWay.Direct -> emptyList()
        TorWay.Snowflake -> (ownBridges + lines("fetched") + shipped("snowflake")).filter { it.startsWith("snowflake ") }.take(2)
        TorWay.Meek -> (ownBridges + shipped("meek")).filter { it.startsWith("meek_lite ") }.take(1)
        // Where the test can't run (Android 11 and older may not let it start lyrebird), Tor tries them itself.
        TorWay.Bridges -> testBridges(cancelled)?.map { it.line }?.take(BRIDGES_WANTED) ?: bridgesToTest().take(BRIDGES_UNTESTED)
    }

    /**
     * Opens Tor. Straight to it, over bridges, over snowflake and over meek are tried side by side,
     * starting with what worked last; the first that really carries traffic stays. Inside another
     * tunnel it goes straight.
     */
    fun openTor(country: String, o: Options): Opened {
        if (!installed(WayKind.Tor)) throw IOException("this build has no Tor")
        if (o.through != null) return startTor(TorWay.Direct, country, o, TOR_INSIDE_MS)
        val last = runCatching { TorWay.valueOf(state().optString("last")) }.getOrNull()
        val results = LinkedBlockingQueue<Any>()
        val won = java.util.concurrent.atomic.AtomicBoolean()
        val failed = java.util.concurrent.atomic.AtomicInteger()
        val over = { won.get() || o.cancelled() }
        val until = System.currentTimeMillis() + TOR_READY_MS
        for (way in TorWay.entries) {
            Thread {
                val wait = if (last == null) way.startsAt else if (way == last) 0 else TOR_LAST_ALONE_MS + way.startsAt
                // Doesn't wait once one of them is out.
                Programs.pause(wait) { over() || failed.get() > 0 }
                try {
                    if (over()) throw IOException("not needed")
                    val mine = Options(null, null, o.apart, o.progress) { over() }
                    val opened = startTor(way, country, mine, until - System.currentTimeMillis())
                    if (won.compareAndSet(false, true)) {
                        saveState { put("last", way.name) }
                        results.offer(opened)
                    } else {
                        opened.stop()
                    }
                } catch (e: Exception) {
                    failed.incrementAndGet()
                    results.offer("${way.name.lowercase()}: ${e.message}")
                }
            }.apply { isDaemon = true }.start()
        }
        val reasons = mutableListOf<String>()
        while (reasons.size < TorWay.entries.size) {
            if (o.cancelled()) {
                won.set(true)
                throw IOException("cancelled")
            }
            when (val r = results.poll(200, TimeUnit.MILLISECONDS)) {
                is Opened -> return r
                is String -> reasons += r
            }
        }
        throw IOException("Tor could not connect on this network (${reasons.joinToString("; ")})")
    }

    private fun startTor(way: TorWay, country: String, o: Options, timeoutMs: Long): Opened {
        val bridges = linesFor(way, o.cancelled)
        if (o.cancelled()) throw IOException("cancelled")
        if (way != TorWay.Direct && bridges.isEmpty()) throw IOException("no bridge answered")
        val port = Programs.freePort()
        // One folder belongs to one running Tor.
        val data = File(if (o.apart != null) File(torDir, o.apart) else torDir, if (o.through != null) "inside-${o.inside ?: "tunnel"}" else way.name.lowercase())
        data.mkdirs()
        data.setReadable(false, false)
        data.setReadable(true, true)
        val file = File(data, "bridge.torrc")
        file.writeText(Tor.torrc(port, data.path, geoip()?.path, country, o.through, bridges, lyrebird.path, android.os.Process.myPid()))
        val how = when {
            o.through != null -> "inside the tunnel"
            way == TorWay.Direct -> "straight"
            way == TorWay.Bridges -> "over ${bridges.size} bridge(s)"
            else -> "over ${way.name.lowercase()}"
        }
        note("Tor: connecting $how${if (country.isNotEmpty()) ", leaving from $country" else ""}")
        var percent = 0
        var problem = ""
        val tag = "tor ${way.name.lowercase()}"
        val p = run(listOf(torExe.path, "-f", file.path, "--defaults-torrc", "none-here", "--ignore-missing-torrc"), mapOf("LD_LIBRARY_PATH" to libs.path)) { line ->
            val text = line.replace(Regex("^\\w{3} \\d+ [\\d:.]+ "), "")
            val at = Regex("Bootstrapped (\\d+)%").find(text)?.groupValues?.get(1)?.toInt()
            if (at != null) {
                percent = at
                o.progress(R.string.progress_tor, "$at")
                if (at % 25 == 0 || at == 15) note("[$tag] ${text.replace(Regex("^\\[\\w+\\] "), "")}")
            } else if (text.startsWith("[warn]") || text.startsWith("[err]")) {
                problem = text.replace(Regex("^\\[\\w+\\] "), "")
                note("[$tag] $problem")
            }
        }
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until && !o.cancelled() && Programs.exitCode(p) == null) {
            if (percent == 100 && Net.pingThroughSocks(port, 10_000)) return Opened(port, p) { end(p) }
            Thread.sleep(250)
        }
        val ended = Programs.exitCode(p) != null
        end(p)
        throw IOException(if (o.cancelled()) "cancelled" else if (ended) "stopped${if (problem.isNotEmpty()) " (${problem.take(160)})" else ""}" else "stuck at $percent%")
    }

    /** Which country each relay is in, for choosing where to leave from; copied out of the APK once a version. */
    private fun geoip(): File? = synchronized(STATE_LOCK) {
        val file = File(torDir, "geoip-${BuildConfig.VERSION_CODE}")
        if (file.length() > 0) return file
        runCatching {
            torDir.mkdirs()
            torDir.listFiles { f -> f.name.startsWith("geoip-") }?.forEach { it.delete() }
            val part = File(torDir, "part-geoip")
            context.assets.open("tor/geoip").use { input -> part.outputStream().use { input.copyTo(it) } }
            part.renameTo(file)
        }.onFailure { Log.w("Bridge", "geoip", it) }
        file.takeIf { it.length() > 0 }
    }

    companion object {
        private val STATE_LOCK = Any()
        private val LANTERN_LOCK = Any()

        /** The Lantern core running now, if any (see runLantern). */
        @Volatile
        private var lantern: Process? = null
        /** Whether that one only asks for Lantern's countries (--list). */
        private var lanternListing = false
        private const val READY_MS = 75_000L
        private const val PLACES_MS = 25_000L

        /** Lantern fetches its servers first, which can take a while on a filtered line. */
        private const val LANTERN_READY_MS = 120_000L
        /** How many of Lantern's last lines go to the log when it stops. */
        private const val LANTERN_TAIL = 6
        /** A Go crash's first line: what killed it. */
        private val LANTERN_CRASH = Regex("^(panic:|fatal error:|runtime: |SIGSEGV|signal )")
        private const val PROTON_READY_MS = 130_000L
        private const val LANTERN_PLACES_MS = 95_000L

        /** Tor with its own start, and inside another tunnel. */
        private const val TOR_READY_MS = 150_000L
        private const val TOR_INSIDE_MS = 90_000L

        /** How long the way into Tor that worked last is tried alone. */
        private const val TOR_LAST_ALONE_MS = 12_000L
        private const val BRIDGES_WANTED = 5
        private const val BRIDGES_UNTESTED = 12
        private const val BRIDGE_TEST_MS = 45_000L
        private const val BRIDGES_FRESH_MS = 24 * 3_600_000L
        private const val BRIDGES_URL = "https://bridges.torproject.org/moat/circumvention/settings"

        fun isInstalled(context: Context, kind: WayKind): Boolean {
            val libs = context.applicationInfo.nativeLibraryDir
            return when (kind) {
                WayKind.Opera, WayKind.VeePN, WayKind.OneVPN, WayKind.VpnGate -> File(libs, "libfree.so").exists()
                WayKind.Tor -> File(libs, "libtor.so").exists()
                WayKind.Lantern -> File(libs, "liblantern.so").exists()
                WayKind.Proton -> File(libs, "libproton.so").exists()
                WayKind.Warp -> WarpRunner.isAvailable(context)
                WayKind.Psiphon -> WarpRunner.isAvailable(context) && File(libs, "libpsiphon.so").exists()
                WayKind.Firefox -> FoxCore.isAvailable(context)
            }
        }
    }
}

/** Tor's own configuration and bridge lines, without Android in them, so unit tests can check them. */
object Tor {
    private val LINE = Regex("^(obfs4|webtunnel|snowflake|meek_lite) (\\d{1,3}(\\.\\d{1,3}){3}|\\[[0-9a-fA-F:]+\\]):\\d{1,5}( [\\x21-\\x7e]+)+$")

    /** The bridge lines in `text` as Tor takes them; anything else (a setting, a comment) is dropped, since it goes into Tor's own configuration. */
    fun bridgeLines(text: String): List<String> = text.lines().map { it.trim().replace(Regex("^Bridge\\s+", RegexOption.IGNORE_CASE), "") }.filter { LINE.matches(it) }.distinct()

    /** The bridges in the answer of the Tor Project's service. */
    fun suggested(json: String): List<String> {
        val settings = JSONObject(json).optJSONArray("settings") ?: return emptyList()
        val all = (0 until settings.length()).mapNotNull { settings.getJSONObject(it).optJSONObject("bridges")?.optJSONArray("bridge_strings") }
        return bridgeLines(all.flatMap { a -> (0 until a.length()).map { a.getString(it) } }.joinToString("\n"))
    }

    private fun path(p: String) = "\"${p.replace("\"", "").replace('\\', '/')}\""

    /** Tor's settings for one way in. */
    fun torrc(port: Int, data: String, geoip: String?, country: String, through: Int?, bridges: List<String>, lyrebird: String, owner: Int): String = buildList {
        add("SocksPort 127.0.0.1:$port")
        add("DataDirectory ${path(data)}")
        geoip?.let { add("GeoIPFile ${path(it)}") }
        add("ClientOnly 1")
        add("AvoidDiskWrites 1")
        // Ends by itself when Bridge does.
        add("__OwningControllerProcess $owner")
        add("Log notice stdout")
        if (Regex("^[A-Za-z]{2}$").matches(country)) {
            add("ExitNodes {${country.lowercase()}}")
            add("StrictNodes 1")
        }
        // Tunnels that carry it may let only the web's ports out.
        if (through != null) {
            add("Socks5Proxy 127.0.0.1:$through")
            add("ReachableAddresses *:443,*:80,*:8443,*:8080")
        }
        if (bridges.isNotEmpty()) {
            add("UseBridges 1")
            add("ClientTransportPlugin obfs4,webtunnel,meek_lite,snowflake exec $lyrebird")
            bridges.forEach { add("Bridge $it") }
        }
        add("")
    }.joinToString("\n")
}
