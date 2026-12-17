package io.github.m4hdisa.bridge

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URL
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** A WARP failure with a message for the user, in their language. */
class WarpException(val res: Int, message: String) : IOException(message)

/**
 * Runs Aether (shipped as libaether.so, like Xray) for Free WARP, the way Bridge on Windows does:
 * the account is made once and kept, the fast ways through the network are tried at once and
 * the first that carries real traffic wins. Bridge is left out of the VPN, so Aether reaches
 * Cloudflare directly. Psiphon, when chosen, runs inside the WARP tunnel for an exit outside Iran.
 */
class WarpRunner(private val context: Context, private val log: File) {
    private val dir = File(context.filesDir, "warp")
    private val libs = context.applicationInfo.nativeLibraryDir
    private val aether = File(libs, "libaether.so")
    private val psiphonBin = File(libs, "libpsiphon.so")
    private val hello = File(libs, "libhello.so")
    private val config get() = File(dir, "aether.toml").path
    private val processes = CopyOnWriteArraySet<Process>()

    @Volatile
    private var cancelled = false

    @Volatile
    private var winner: Process? = null

    /** The exit country Aether or Psiphon reported, e.g. "DE". */
    @Volatile
    var exit: String? = null
        private set

    /** The server name this tunnel shows the network. */
    @Volatile
    var sni: String? = null
        private set

    /** Whether the tunnel in use lost its traffic at least once, by Aether's own log. */
    @Volatile
    private var stalled = false

    /** Whether Psiphon has a part in this tunnel: inside it, or making its handshake for a full-speed exit. */
    @Volatile
    private var withPsiphon = false

    val available get() = isAvailable(context)

    /** Where the finder's quick check asks, whether there is IPv6, and what Aether is started with. Only FinderTest changes it, to stand in for a network that blocks some ways. */
    internal class Network(
        val address: String = Warp.FINDER_ADDRESS,
        val address6: String = Warp.FINDER_ADDRESS6,
        val ipv6: () -> Boolean = ::hasInternetIpv6,
        val args: (List<String>) -> List<String> = { it },
    )

    internal var network = Network()

    private class Won(val method: Warp.Method, val port: Int, val process: Process, val psiphonPort: Int?, val gateway: String?, val style: Int, val relay: Process? = null)

    private class Lost(val method: Warp.Method, val reason: String)

    /** The tunnel in use, and since when, for what it teaches about this network. */
    @Volatile
    private var live: Won? = null

    @Volatile
    private var onDied: () -> Unit = {}

    /** The network the connection was made on, as a code that says nothing about it. */
    private val networkCode by lazy { NetworkCode.of(context) }

    /** Whether the tunnel is WARP alone on the phone's own line, the kind that can be moved to another way while connected. */
    val movable get() = live != null && !withPsiphon

    /** A tunnel that is still opening gives up when this says so, besides when the runner is stopped. */
    private var halt: () -> Boolean = { false }

    private fun methods(): List<Warp.Method> = Warp.Method.entries.filter { it != Warp.Method.H2_HIDDEN || hello.exists() }

    /**
     * Connects and returns the local SOCKS port sing-box should use. `progress` gets a string
     * resource for the dashboard; `onDied` runs if the tunnel stops later on. `location` is
     * Free WARP's location (Warp.FASTEST and the rest): Psiphon rides inside WARP for a country.
     */
    fun start(location: String, progress: (Int) -> Unit, onDied: () -> Unit): Int {
        if (!available) throw WarpException(R.string.warp_unavailable, "Free WARP needs Android 10 or newer")
        dir.mkdirs()
        ensureAccount(progress)
        val psiphon = Warp.usesPsiphon(location) && psiphonBin.exists()
        val region = Warp.psiphonRegion(location)
        // The server name in MASQUE's ClientHello: one Iran's firewall hasn't learned (see Warp.MASQUE_SNIS).
        val names = names()
        val sni = names.current
        this.sni = sni
        // A name found clean over IPv6 may be one the firewall knows over IPv4: there its tunnel would win the race, then be cut.
        val overIpv6 = sni in names.ipv6 && hasIpv6()
        Warp.fullSpeedRegion(location)?.let { fast -> fullSpeed(fast, progress, sni)?.let { won -> return keep(won, onDied, sni, fullSpeed = true) } }
        // The way and gateway that worked last time on this network go first, alone and without a
        // scan: that takes seconds. Only if they don't work any more is every way tried.
        val last = knownWay()?.takeIf { !overIpv6 || it.method in Warp.IPV6_NAME_METHODS }
        val won = last?.let { way ->
            note("Free WARP: trying ${way.method.label}${way.gateway?.let { " on $it" } ?: ""}, which worked last time on this network")
            try {
                race(listOf(way.method), psiphon, region, progress, sni, way.gateway, if (psiphon) QUICK_MS * 2 else QUICK_MS, style = way.style)
            } catch (e: WarpException) {
                note("Free WARP: it doesn't work now; looking for another way")
                forgetWay()
                null
            }
        } ?: (if (overIpv6) ipv6First(psiphon, region, progress, sni) else null) ?: race(methods(), psiphon, region, progress, sni)
        val port = keep(won, onDied, sni)
        if (won.psiphonPort == null) return port
        progress(R.string.progress_psiphon)
        note("Free WARP: connecting Psiphon through WARP${region?.let { ", asking for an exit in $it" } ?: ""}")
        val deadline = System.currentTimeMillis() + PSIPHON_READY_MS
        while (System.currentTimeMillis() < deadline) {
            checkCancelled()
            val country = runCatching { traceCountry(port) }.getOrNull()
            if (country != null) {
                exit = country
                note("Free WARP: Psiphon connected, exit $country (local SOCKS $port)")
                return port
            }
            Thread.sleep(2_000)
        }
        // WARP itself works, so the connection goes on without Psiphon rather than failing.
        note("Psiphon didn't connect through WARP within ${PSIPHON_READY_MS / 1000} s, so Bridge connects with Fastest (WARP alone) instead")
        exit = null
        return won.port
    }

    /** The ways for a name whose clean tunnel went over IPv6 (see Warp.IPV6_NAME_METHODS), or null when none works now. */
    private fun ipv6First(psiphon: Boolean, region: String?, progress: (Int) -> Unit, sni: String): Won? {
        note("Free WARP: $sni was found clean over IPv6, so that and HTTP/3 go first")
        return try {
            race(Warp.IPV6_NAME_METHODS, psiphon, region, progress, sni, timeoutMs = IPV6_FIRST_MS)
        } catch (e: WarpException) {
            note("Free WARP: neither works now; trying every way")
            null
        }
    }

    /**
     * An exit in `region` at full speed: HTTP/3 alone, whose handshake Aether makes through Psiphon
     * there before moving the tunnel to this line (see Warp.FULL_SPEED). Null where UDP is blocked
     * or Psiphon doesn't start: Bridge then connects with Fastest, as with Psiphon inside WARP.
     */
    private fun fullSpeed(region: String, progress: (Int) -> Unit, sni: String, limitMs: Long = HANDOFF_MS, standIn: Boolean = false): Won? {
        if (!psiphonBin.exists()) return null
        note("Free WARP: exit in $region at full speed. Only the HTTP/3 handshake goes through Psiphon in $region; then the tunnel moves to your own line")
        return try {
            // A saved gateway may be another method's, so HTTP/3 scans for its own.
            race(listOf(Warp.Method.H3), false, null, progress, sni, timeoutMs = limitMs, handoff = Warp.Handoff(psiphonBin.path, region), searching = R.string.progress_handoff)
        } catch (e: WarpException) {
            checkCancelled()
            if (standIn) {
                note("Free WARP: no exit in $region at full speed within ${limitMs / 1000} s (${e.message})")
                return null
            }
            note("Free WARP: no exit in $region at full speed on this network now (${e.message}), so Bridge connects with Fastest (WARP alone) instead")
            progress(R.string.progress_fastest_instead)
            null
        }
    }

    /**
     * An exit in Germany at full speed in place of WARP alone, when that connects but carries nothing:
     * its handshake goes through Psiphon, where the firewall doesn't see it. Null when it didn't come
     * up within Warp.STAND_IN_MS. As on Windows (viaWarpChecked in src/main/core.ts).
     */
    fun standIn(progress: (Int) -> Unit, onDied: () -> Unit): Int? {
        if (!available) return null
        ensureAccount(progress)
        val sni = names().current
        this.sni = sni
        return fullSpeed(Warp.FULL_SPEED_REGIONS[0], progress, sni, Warp.STAND_IN_MS, standIn = true)?.let { keep(it, onDied, sni, fullSpeed = true) }
    }

    /** Ends a tunnel that connected but carries nothing, so the next try starts clean. */
    fun drop() {
        live = null
        stopProcesses()
        exit = null
    }

    private val waysFile get() = File(dir, WAYS_FILE)

    private fun knownWay(): Warp.Way? = networkCode?.let { code -> Warp.KnownWays.read(runCatching { waysFile.readText() }.getOrNull())[code] }

    private fun saveWay(way: Warp.Way?): Unit = synchronized(NAMES_LOCK) {
        val code = networkCode ?: return
        runCatching { waysFile.writeText(Warp.KnownWays.with(runCatching { waysFile.readText() }.getOrNull(), code, way)) }
    }

    private fun forgetWay() = saveWay(null)

    /** The connection has lasted a minute (Warp.WAY_PROVEN_MS): its way goes first next time on this network. */
    fun proven() {
        val w = live ?: return
        if (!withPsiphon || w.psiphonPort != null) saveWay(Warp.Way(w.method, w.gateway, w.style))
    }

    /**
     * Moves a live connection whose tunnel went silent to another way without taking the VPN down:
     * two other ways at once, each on one of `ports` (local ports sing-box already knows), and the
     * first that carries a real request takes over. Returns its port, or null when neither did. On
     * Windows a spare tunnel is kept ready for this; on a phone that would cost battery and data.
     */
    fun move(ports: List<Int>): Int? {
        val old = live ?: return null
        val now = System.currentTimeMillis()
        val others = synchronized(CUTS) {
            CUTS.removeAll { now - it.second > Warp.DEATHS_WINDOW_MS }
            methods().filter { it != old.method && (it != Warp.Method.H2_IPV6 || hasIpv6()) }
                .sortedWith(compareBy<Warp.Method> { m -> CUTS.count { it.first == m } }.thenBy { MOVE_ORDER.indexOf(it) })
        }.take(ports.size)
        val sni = names().current
        note("Free WARP: the tunnel went silent; trying ${others.joinToString(" and ") { it.label }} while the VPN stays on")
        val won = try {
            race(others, false, null, {}, sni, timeoutMs = MOVE_MS, ports = ports, fresh = true, check = { Net.pingThroughSocks(it, 8_000) })
        } catch (e: WarpException) {
            return null
        }
        this.sni = sni
        stalled = false
        keep(won, onDied, sni)
        note("Free WARP: moved to ${won.method.label}; the VPN stayed on")
        Thread {
            // What is still on its way through the old tunnel gets a moment.
            Thread.sleep(2_000)
            end(old.process)
        }.apply { isDaemon = true }.start()
        return won.port
    }

    /** Plain WARP beside whatever else runs, for another tunnel to run inside (see Tunnels); `over` gives it up. */
    fun openApart(over: () -> Boolean): Opened {
        halt = over
        dir.mkdirs()
        ensureAccount {}
        val won = race(listOf(Warp.Method.H3, Warp.Method.H2_HIDDEN, Warp.Method.H2).filter { it in methods() }, false, null, {}, names().current, timeoutMs = APART_MS, fresh = true)
        return Opened(won.port, won.process) { stop() }
    }

    /**
     * WARP inside the tunnel on `through`: nobody on this line reads its server name there, and only
     * TCP is sure to pass, so it is HTTP/2, on up to three gateways. The account is made through the
     * outer tunnel when there is none yet.
     */
    fun openInside(through: Int, over: () -> Boolean): Opened {
        halt = over
        dir.mkdirs()
        if (!File(dir, Warp.IDENTITY_FILE).exists()) synchronized(ACCOUNT_LOCK) {
            if (!File(dir, Warp.IDENTITY_FILE).exists()) {
                note("Free WARP: creating a WARP account through the outer tunnel")
                runToEnd(Warp.registerArgs(config, upstream = "socks5://127.0.0.1:$through"), 60_000)
                if (!File(dir, Warp.IDENTITY_FILE).exists()) throw IOException("could not create a WARP account through the outer tunnel")
            }
        }
        repeat(3) { i ->
            try {
                val won = race(listOf(Warp.Method.H2), false, null, {}, names().current, Warp.takeGateway(), INSIDE_MS, through = through, fresh = true)
                return Opened(won.port, won.process) { stop() }
            } catch (e: WarpException) {
                if (i == 2) throw e
            }
        }
        throw IOException("WARP did not connect")
    }

    /** Psiphon by itself, straight or through the tunnel on `through`, run by Aether. Open once a request gets through it. */
    fun openPsiphon(region: String, through: Int?, inside: String?, over: () -> Boolean): Opened {
        if (!psiphonBin.exists()) throw IOException("this build has no Psiphon")
        halt = over
        dir.mkdirs()
        val port = Programs.freePort()
        val process = launch(Warp.psiphonArgs(port, psiphonBin.path, File(dir, "${inside ?: "own"}-psiphon").path, region, through), "psiphon")
        val deadline = System.currentTimeMillis() + PSIPHON_READY_MS
        while (exitCode(process) == null && System.currentTimeMillis() < deadline && !over()) {
            checkCancelled()
            val country = runCatching { traceCountry(port) }.getOrNull()
            if (country != null) {
                exit = country
                return Opened(port, process) { stop() }
            }
            Programs.pause(1_000) { over() || cancelled }
        }
        val ended = exitCode(process) != null
        stop()
        throw IOException(if (over()) "cancelled" else if (ended) "Psiphon could not start" else "Psiphon did not connect within ${PSIPHON_READY_MS / 1000} s")
    }

    /** Keeps the winning tunnel, watches it, and returns the port sing-box should use (Psiphon's when it rides along). */
    private fun keep(won: Won, onDied: () -> Unit, sni: String, fullSpeed: Boolean = false): Int {
        winner = won.process
        live = won
        this.onDied = onDied
        // A hidden name isn't what the network sees, so it isn't shown as the one in use.
        liveName = sni.takeIf { won.method.showsName }
        onNames?.invoke()
        withPsiphon = won.psiphonPort != null || fullSpeed
        Thread {
            runCatching { won.process.waitFor() }
            if (!cancelled && winner === won.process) {
                note("WARP core stopped unexpectedly")
                onDied()
            }
        }.apply { isDaemon = true }.start()
        note("Free WARP connected with ${won.method.label}${exit?.let { ", exit $it" } ?: ""}${if (won.method.showsName) ", server name $sni" else ""} (local SOCKS ${won.port})")
        return won.psiphonPort ?: won.port
    }

    /** Free WARP's server names (see Warp.Names), from its folder. */
    fun names(): Warp.Names = runCatching { Warp.Names.fromJson(File(dir, NAMES_FILE).readText()) }.getOrDefault(Warp.Names())

    private fun saveNames(names: Warp.Names) {
        runCatching {
            dir.mkdirs()
            File(dir, NAMES_FILE).writeText(names.toJson())
        }
        onNames?.invoke()
    }

    /** The server name picked on the SNI page, or null to leave it to Bridge. Returns the names as they are now. */
    fun pickName(name: String?): Warp.Names = synchronized(NAMES_LOCK) {
        names().pick(name).also {
            saveNames(it)
            note("SNI: ${if (name != null) "you picked $name" else "automatic, now ${it.current}"}")
        }
    }

    /**
     * The tunnel keeps losing its traffic right after connecting, which is how Iran's firewall
     * treats a server name it has learned: the next connect uses the next name, even over one the
     * user picked, since a connection that works matters more. The VPN service's check connects
     * again by itself (see WarpRecovery).
     */
    private fun switchName(sni: String): Unit = synchronized(NAMES_LOCK) {
        val names = names()
        val after = names.afterCut(sni)
        saveNames(after)
        if (after.current == names.current) return
        note("Free WARP: the network keeps dropping the tunnel's traffic, as Iran's firewall does with a server name it has learned; the next connect names ${after.current} instead of $sni")
    }

    /**
     * The VPN service is about to connect again because nothing comes through, `livedMs` after the
     * tunnel came up. That is often before Aether itself has noticed twice, so without this the next
     * tunnel would show the same name and be cut again.
     */
    fun lostTraffic(livedMs: Long) {
        live?.let { w ->
            synchronized(CUTS) { CUTS += w.method to System.currentTimeMillis() }
            if (livedMs < Warp.CUT_WITHIN_MS) forgetWay()
        }
        if (blamesName(livedMs)) sni?.let { switchName(it) }
    }

    /** Whether there is a clean name to try in place of the one that was just cut. */
    fun hasOtherName(livedMs: Long): Boolean = blamesName(livedMs) && names().clean().any { it != sni }

    private fun blamesName(livedMs: Long): Boolean = live?.method?.showsName != false && Warp.blamesName(livedMs, withPsiphon, stalled)

    /** Gets the day's list of server names if the kept one is older (see SniList); `get` fetches a page. True when it is up to date. */
    fun refreshNames(quiet: Boolean = false, get: (String) -> Page): Boolean {
        if (SniList.isFresh(dir)) return true
        return try {
            val count = SniList.refresh(dir, get)
            if (!quiet) note("SNI list: $count server names from Bridge's list")
            true
        } catch (e: IOException) {
            if (!quiet) note("SNI list: it didn't come (${e.message}), so Bridge uses the one it has")
            false
        }
    }

    /** How far the finder is: `works` counts the clean names it found (with `more`, only new ones). */
    data class Progress(val done: Int, val total: Int, val works: Int)

    /** What testing a name of the user's own gave. */
    enum class Tried { Works, NotServed, Cut, Stopped }

    /** What a run of the finder gave: how many names worked, and whether HTTP/3 got through (null when that wasn't settled). */
    data class Found(val names: Int, val http3: Boolean?)

    private sealed interface Verdict {
        class Works(val readyMs: Long, val way: Warp.Method) : Verdict

        /** `connected`: a tunnel came up and was then cut; otherwise there never was one. */
        class Fails(val connected: Boolean) : Verdict
        object Stopped : Verdict
    }

    /**
     * The SNI finder, as on Windows (diagnoseWarp with find): a quick TLS check of each name at a
     * WARP address, and a real WARP tunnel over HTTP/2 for each name that passes, as soon as it
     * passes, kept busy for half a minute: the firewall lets a tunnel with a name it has learned
     * connect and cuts it seconds later. Where the network has IPv6 both are done over it too, since
     * Hamrah-e Aval, for one, blocks WARP over IPv4 only. Some names get a tunnel whatever the check
     * says (SniList.always). HTTP/3 is tried beside them, for what to tell when no name works. Stops once Warp.FINDER_ENOUGH names carried traffic all
     * along. Those are kept for Free WARP (Warp.Names.found), also when stopped halfway. Runs on
     * the phone's own network; stop() ends it, and so does a finder started later, so only one runs.
     * With `more`, a scan the user asked for, only names that weren't known to be clean count
     * towards the end, so it always looks for new ones. In the `background`, beside a connection in
     * use, it opens fewer tunnels at once and gives up after a few names without any: then the
     * network cuts them all, and more tries would only load the line.
     */
    fun findNames(more: Boolean = false, background: Boolean = false, progress: (Progress) -> Unit = {}): Found {
        if (!available) return Found(0, null)
        synchronized(FINDER_LOCK) {
            finder?.takeIf { it !== this }?.stop()
            finder = this
        }
        try {
            return searchNames(more, background, progress)
        } finally {
            synchronized(FINDER_LOCK) { if (finder === this) finder = null }
        }
    }

    private fun searchNames(more: Boolean, background: Boolean, progress: (Progress) -> Unit): Found {
        dir.mkdirs()
        ensureAccount {}
        refreshNames { Net.direct(it, LIST_MS) }
        if (cancelled) return Found(0, null)
        val known = if (more) names().working.toSet() else emptySet()
        val names = SniList.pool(names(), SniList.load(dir) { context.assets.open(SniList.ASSET).use { it.readBytes().toString(Charsets.UTF_8) } })
        val always = SniList.always(names())
        val ipv6 = hasIpv6()
        val ways = nameWays(ipv6)
        val tally = Warp.Tally()
        note("SNI finder: ${names.size} server names, on your own network, ${if (ipv6) "over IPv4 and IPv6" else "over IPv4 (this network has no IPv6)"}")
        val works = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Verdict.Works>>())
        val tested = java.util.Collections.synchronizedList(mutableListOf<String>())
        val noTunnel = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        // The names to try in a tunnel, with the ways their check left; the ones that always get one don't wait for it.
        val passed = LinkedBlockingQueue<Pair<String, List<Warp.Method>>>()
        names.filter { it in always }.forEach { passed.offer(it to ways) }
        val next = java.util.concurrent.atomic.AtomicInteger()
        val passedCount = java.util.concurrent.atomic.AtomicInteger()
        val until = System.currentTimeMillis() + Warp.FINDER_MAX_MS
        val fresh = { synchronized(works) { works.count { it.first !in known } } }
        val hopeless = { background && works.isEmpty() && tested.size >= Warp.HOPELESS_AFTER }
        val enough = { fresh() >= Warp.FINDER_ENOUGH || System.currentTimeMillis() > until || hopeless() }
        // A name is done once the TLS check dropped it or its tunnel had its answer.
        val done = java.util.concurrent.atomic.AtomicInteger()
        val told = { progress(Progress(done.get(), names.size, fresh())) }
        told()
        val http3Over = java.util.concurrent.atomic.AtomicBoolean()
        val http3 = java.util.concurrent.atomic.AtomicReference<Boolean?>()
        val http3Check = Thread { http3.set(http3Works { http3Over.get() }) }.apply { isDaemon = true; start() }
        val screeners = List(if (background) Warp.BACKGROUND_SCREEN else Warp.SCREEN_PARALLEL) {
            Thread {
                while (!cancelled && !enough()) {
                    val i = next.getAndIncrement()
                    if (i >= names.size) break
                    val name = names[i]
                    val answered = answeringWays(name, ipv6)
                    if (answered.isNotEmpty()) passedCount.incrementAndGet()
                    if (name in always) continue
                    if (answered.isNotEmpty()) {
                        passed.offer(name to answered)
                    } else {
                        done.incrementAndGet()
                        told()
                    }
                }
            }.apply { isDaemon = true; start() }
        }
        val workers = List(if (background) Warp.BACKGROUND_PARALLEL else Warp.FINDER_PARALLEL) {
            Thread {
                while (!cancelled && !enough()) {
                    val (name, open) = passed.poll(300, TimeUnit.MILLISECONDS)
                        ?: if (screeners.any { it.isAlive } || passed.isNotEmpty()) continue else break
                    when (val v = testName(name, open, tally, enough)) {
                        is Verdict.Works -> {
                            tested += name
                            works += name to v
                        }
                        is Verdict.Fails -> {
                            tested += name
                            if (!v.connected) noTunnel += name
                        }
                        Verdict.Stopped -> continue
                    }
                    done.incrementAndGet()
                    told()
                }
            }.apply { isDaemon = true; start() }
        }
        workers.forEach { it.join() }
        screeners.forEach { it.join() }
        // Only worth the wait when there is no name.
        if (works.isEmpty() && !cancelled) http3Check.join()
        http3Over.set(true)
        val working = works.sortedBy { it.second.readyMs }.map { it.first }
        val sixes = works.filter { it.second.way == Warp.Method.H2_IPV6 }.map { it.first }.toSet()
        val now = synchronized(NAMES_LOCK) {
            val updated = names().found(
                working, tested.toList(), took = works.associate { it.first to it.second.readyMs }, ipv6 = sixes,
                // When no name passed the TLS check, the network is to blame, not the names.
                blameless = if (passedCount.get() == 0) noTunnel.toSet() else emptySet(),
            )
            saveNames(updated)
            updated.current
        }
        note(
            "SNI finder${if (cancelled) " (stopped)" else ""}: ${passedCount.get()} of ${names.size} passed the TLS check; " +
                "${working.size} carried a tunnel${if (working.isNotEmpty()) " (${working.joinToString { if (it in sixes) "$it over IPv6" else it }})" else ""}; " +
                "HTTP/3 ${when (http3.get()) { true -> "works"; false -> "doesn't get through"; null -> "not settled" }}. Server name now: $now",
        )
        return Found(working.size, http3.get())
    }

    /**
     * A name of the user's own, checked as the finder checks one. One that works is kept and picked;
     * one the firewall cuts is marked. Runs on the phone's own network; stop() ends it.
     */
    fun tryName(name: String): Tried {
        if (!available) return Tried.Stopped
        dir.mkdirs()
        ensureAccount {}
        note("SNI: testing $name in a real tunnel, on your own network")
        val ipv6 = hasIpv6()
        val answered = answeringWays(name, ipv6)
        if (cancelled) return Tried.Stopped
        if (answered.isEmpty()) note("SNI: $name didn't finish a TLS handshake at a WARP address; trying a tunnel all the same")
        // The way that answered goes first.
        val ways = nameWays(ipv6)
        val tally = Warp.Tally().apply { ways.filter { it !in answered }.forEach { add(it, carried = false) } }
        return when (val v = testName(name, ways, tally)) {
            is Verdict.Works -> {
                val six = if (v.way == Warp.Method.H2_IPV6) setOf(name) else emptySet()
                synchronized(NAMES_LOCK) { saveNames(names().found(listOf(name), listOf(name), took = mapOf(name to v.readyMs), ipv6 = six).pick(name)) }
                Tried.Works
            }
            is Verdict.Fails -> if (!v.connected && answered.isEmpty()) Tried.NotServed else {
                synchronized(NAMES_LOCK) { saveNames(names().found(emptyList(), listOf(name))) }
                Tried.Cut
            }
            Verdict.Stopped -> Tried.Stopped
        }
    }

    private fun hasIpv6(): Boolean = network.ipv6()

    /** The ways a name is tried: HTTP/2 over IPv4 and, where there is one, IPv6. */
    private fun nameWays(ipv6: Boolean) = if (ipv6) listOf(Warp.Method.H2, Warp.Method.H2_IPV6) else listOf(Warp.Method.H2)

    /** The ways over which `name` passes the quick TLS check, asked at once. */
    private fun answeringWays(name: String, ipv6: Boolean): List<Warp.Method> {
        var six = false
        val asked = if (ipv6) Thread { six = tlsScreen(name, network.address6, anyCertificate = true) }.apply { isDaemon = true; start() } else null
        val four = tlsScreen(name, network.address)
        asked?.join()
        return listOfNotNull(Warp.Method.H2.takeIf { four }, Warp.Method.H2_IPV6.takeIf { six })
    }

    /**
     * Whether the WARP address finishes a TLS handshake for `name`, with a certificate for that name.
     * WARP's own gateway over IPv6 shows one certificate for every name, so there any will do: this
     * only asks whether the firewall lets the name by, and nothing is sent after the handshake.
     */
    private fun tlsScreen(name: String, address: String, anyCertificate: Boolean = false): Boolean = try {
        java.net.Socket().use { raw ->
            raw.connect(InetSocketAddress(address, 443), Warp.SCREEN_MS)
            raw.soTimeout = Warp.SCREEN_MS
            val factory = if (anyCertificate) ANY_CERTIFICATE else javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
            (factory.createSocket(raw, name, 443, true) as javax.net.ssl.SSLSocket).use { s ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    s.sslParameters = s.sslParameters.apply { serverNames = listOf(javax.net.ssl.SNIHostName(name)) }
                }
                // Android's TLS sockets keep a timeout of their own; without it a silenced name would hang the scan.
                s.soTimeout = Warp.SCREEN_MS
                s.startHandshake()
                anyCertificate || HttpsURLConnection.getDefaultHostnameVerifier().verify(name, s.session)
            }
        }
    } catch (_: Exception) {
        false
    }

    private class Tunnel(val port: Int, val process: Process, val readyMs: Long)

    /** Starts one Aether and waits until it serves; null when it didn't within `limitMs`, or `over`. Throws when Bridge is stopping. */
    private fun openTunnel(way: Warp.Method, name: String, tag: String, limitMs: Long, over: () -> Boolean = { false }): Tunnel? {
        val port = freePort()
        val ready = LinkedBlockingQueue<Boolean>()
        val started = System.currentTimeMillis()
        val process = launch(Warp.args(way, port, config, sni = name), tag, quiet = true) { _, text ->
            if (Warp.ready(text, port)) ready.offer(true) else if (Warp.NO_IPV6.containsMatchIn(text)) ready.offer(false)
        }
        while (!cancelled && !over() && System.currentTimeMillis() - started < limitMs) {
            val up = ready.poll(500, TimeUnit.MILLISECONDS)
            if (up == true) return Tunnel(port, process, System.currentTimeMillis() - started)
            if (up == false || exitCode(process) != null) break
        }
        end(process)
        return null
    }

    private fun end(process: Process) {
        process.destroy()
        processes -= process
    }

    /** One name, each way in turn until one carries it. `over` is asked before another way is begun. */
    private fun testName(name: String, ways: List<Warp.Method>, tally: Warp.Tally, over: () -> Boolean = { false }): Verdict {
        val left = ways.toMutableList()
        var connected = false
        while (left.isNotEmpty()) {
            // Asked again for each way: other names may have shown meanwhile which one gets through.
            val way = tally.order(left).first()
            left -= way
            val v = testNameOver(way, name)
            if (v == Verdict.Stopped) return v
            tally.add(way, carried = v is Verdict.Works)
            if (v is Verdict.Works) return v
            if ((v as Verdict.Fails).connected) connected = true
            left.retainAll(tally.order(ways))
            if (left.isNotEmpty() && over()) return Verdict.Stopped
        }
        return Verdict.Fails(connected)
    }

    /** One name in a real tunnel: connects, then a small request every few seconds for half a minute (see Warp.lasted). */
    private fun testNameOver(way: Warp.Method, name: String): Verdict {
        val shown = if (way == Warp.Method.H2_IPV6) "$name over IPv6" else name
        val tunnel = try {
            openTunnel(way, name, "sni $shown", Warp.FINDER_NAME_MS)
        } catch (_: IOException) {
            return Verdict.Stopped
        }
        if (tunnel == null) {
            if (cancelled) return Verdict.Stopped
            note("SNI finder: $shown gave no tunnel")
            return Verdict.Fails(connected = false)
        }
        try {
            val t0 = System.currentTimeMillis()
            var lastOk = -1L
            val answers = mutableListOf<Boolean>()
            while (System.currentTimeMillis() - t0 < Warp.PROBE_MS && answers.count { !it } <= Warp.PROBES_LOST) {
                if (cancelled) return Verdict.Stopped
                val at = System.currentTimeMillis()
                val ok = Net.pingThroughSocks(tunnel.port)
                answers += ok
                if (ok) lastOk = System.currentTimeMillis() - t0
                Thread.sleep((Warp.PROBE_EVERY_MS - (System.currentTimeMillis() - at)).coerceAtLeast(0))
            }
            if (cancelled) return Verdict.Stopped
            if (!Warp.lasted(answers)) {
                note("SNI finder: $shown ${if (lastOk >= 0) "connected, then was cut after ${lastOk / 1000} s" else "connected, but nothing came through"}")
                return Verdict.Fails(connected = true)
            }
            note("SNI finder: $shown works (tunnel in ${tunnel.readyMs / 100 / 10.0} s${if (false in answers) ", one answer lost" else ""})")
            return Verdict.Works(tunnel.readyMs, way)
        } finally {
            end(tunnel.process)
        }
    }

    /** Whether HTTP/3 carries traffic here, as it does on networks that block or cut HTTP/2; null when stopped or `over` before that was clear. */
    private fun http3Works(over: () -> Boolean): Boolean? {
        val tunnel = try {
            openTunnel(Warp.Method.H3, names().current, "sni check, HTTP/3", Warp.FINDER_H3_MS, over)
        } catch (_: IOException) {
            return null
        }
        if (tunnel == null) return if (cancelled || over()) null else false
        try {
            val ok = Net.pingThroughSocks(tunnel.port) || Net.pingThroughSocks(tunnel.port)
            return ok.takeIf { it || !cancelled }
        } finally {
            end(tunnel.process)
        }
    }

    /** Stops every Aether this runner started (each stops its own Psiphon). */
    fun stop() {
        cancelled = true
        live = null
        stopProcesses()
    }

    /** Ends the Aethers without cancelling. */
    private fun stopProcesses() {
        if (winner != null) {
            liveName = null
            onNames?.invoke()
        }
        winner = null
        for (p in processes) p.destroy()
        processes.clear()
    }

    /**
     * Swaps a public starter account for the user's own, made through the VPN that is up now
     * (where Cloudflare's sign-up can be reached). It is used from the next connection.
     */
    fun replaceStarterAccount(proxy: LocalAccess) {
        if (!File(dir, Warp.STARTER_MARK).exists()) return
        val own = File(dir, "own-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            note("Free WARP: making your own WARP account through the tunnel")
            runToEnd(Warp.registerArgs(File(own, "aether.toml").path, upstream = "socks5://${proxy.user}:${proxy.secret}@127.0.0.1:${proxy.port}"), 60_000)
            val made = File(own, Warp.IDENTITY_FILE)
            if (!made.exists()) return note("Free WARP: your own account could not be made yet; Bridge tries again next time")
            made.copyTo(File(dir, Warp.IDENTITY_FILE), overwrite = true)
            File(dir, Warp.STARTER_MARK).delete()
            note("Free WARP: your own WARP account is ready and is used from the next connection")
        } finally {
            own.deleteRecursively()
        }
    }

    /** Makes the WARP account ahead of time, when Free WARP is chosen, so connecting needn't wait for it. */
    fun prepareAccount() {
        if (!available) return
        dir.mkdirs()
        runCatching { ensureAccount {} }
    }

    /**
     * Makes the WARP account once. Iran's firewall often resets the TLS handshake to Cloudflare's
     * sign-up service; a fragmented handshake gets through on many networks. If nothing does, a
     * starter account from Bridge's daily list connects, and replaceStarterAccount then makes the
     * user's own through that tunnel.
     */
    private fun ensureAccount(progress: (Int) -> Unit) {
        val identity = File(dir, Warp.IDENTITY_FILE)
        if (identity.exists()) return
        progress(R.string.progress_warp_account)
        // One at a time: an account made ahead of time and a connect must not both sign up.
        synchronized(ACCOUNT_LOCK) { makeAccount(identity) }
    }

    private fun makeAccount(identity: File) {
        if (identity.exists()) return
        note("Free WARP: creating a WARP account (first use only)")
        note("Free WARP: creating the account directly, with TLS fragment")
        runToEnd(Warp.registerArgs(config, listOf("--fragment")), REGISTER_MS)
        if (identity.exists()) return note("Free WARP: account created")
        checkCancelled()
        if (useStarterAccount()) return
        note("Free WARP: creating the account directly")
        runToEnd(Warp.registerArgs(config), REGISTER_MS)
        if (identity.exists()) return note("Free WARP: account created")
        checkCancelled()
        throw WarpException(R.string.warp_no_account, "Free WARP could not create a WARP account: Cloudflare's WARP service is blocked on this network right now")
    }

    private fun useStarterAccount(): Boolean {
        for (url in Warp.STARTER_LIST) {
            try {
                val page = Net.direct(url)
                if (!page.ok) throw IOException("HTTP ${page.code}")
                val links = page.body.lines().map { it.trim() }.filter { it.startsWith(Warp.SHARE_SCHEME) }
                if (links.isEmpty()) throw IOException("the list is empty")
                File(dir, Warp.IDENTITY_FILE).writeText(Warp.identityOf(links.random()))
                File(dir, Warp.STARTER_MARK).writeText(url)
                note("Free WARP: Cloudflare's sign-up is blocked here, so Bridge connects with a starter account from its daily list and then makes your own account through it")
                return true
            } catch (e: Exception) {
                note("Free WARP: the starter accounts from ${URL(url).host} didn't come (${e.message})")
            }
        }
        return false
    }

    /**
     * Runs the methods at once, each on its own port (from `ports`, when sing-box already knows them).
     * The first that works wins, and with `check` only if that says so of its port. `through` puts
     * the whole tunnel in another one; `fresh` is a tunnel beside others, which finds its own gateway.
     */
    private fun race(
        methods: List<Warp.Method>,
        psiphon: Boolean,
        region: String?,
        progress: (Int) -> Unit,
        sni: String,
        peer: String? = null,
        timeoutMs: Long = ATTEMPT_MS,
        handoff: Warp.Handoff? = null,
        searching: Int = R.string.progress_warp_search,
        style: Int = 0,
        ports: List<Int>? = null,
        through: Int? = null,
        fresh: Boolean = false,
        check: ((Int) -> Boolean)? = null,
    ): Won {
        val results = LinkedBlockingQueue<Any>()
        val over = java.util.concurrent.atomic.AtomicBoolean()
        val mine = CopyOnWriteArraySet<Process>()
        if (peer == null && !fresh) note("Free WARP: looking for a way through (${methods.joinToString { it.label }})")
        progress(if (peer != null) R.string.progress_starting else searching)
        val deadline = System.currentTimeMillis() + timeoutMs
        methods.forEachIndexed { i, method ->
            Thread {
                var reason = "didn't connect"
                // On a gateway of its own, then on another, and what time is left on the ones Aether's scan
                // finds. A hidden name is tried the other way round on the second.
                val tries = if (peer == null && through == null && method.takesGateway) listOf(Warp.takeGateway() to style, Warp.takeGateway() to 1 - style, null to style) else listOf(peer to style)
                for ((gateway, hidden) in tries) {
                    val left = deadline - System.currentTimeMillis()
                    if (over.get() || cancelled || left <= 0) break
                    val limit = if (tries.size > 1 && gateway != null) minOf(left, Warp.OWN_GATEWAY_MS) else left
                    val one = try {
                        attempt(method, psiphon, region, sni, gateway, limit, handoff, hidden, ports?.get(i), through, fresh, mine) { over.get() }
                    } catch (e: IOException) {
                        Lost(method, e.message ?: "stopped")
                    }
                    if (one is Won) {
                        if (check == null || check(one.port)) {
                            results.offer(one)
                            return@Thread
                        }
                        end(one.process)
                        reason = "connected, but nothing came through"
                    } else {
                        reason = (one as Lost).reason
                    }
                }
                results.offer(Lost(method, reason))
            }.apply { isDaemon = true }.start()
        }
        var pending = methods.size
        val reasons = mutableListOf<String>()
        try {
            while (pending > 0 && System.currentTimeMillis() < deadline + 2_000) {
                checkCancelled()
                if (halt()) throw IOException("cancelled")
                when (val r = results.poll(250, TimeUnit.MILLISECONDS)) {
                    is Won -> {
                        over.set(true)
                        for (p in mine) if (p !== r.process && p !== r.relay) end(p)
                        mine.clear()
                        return r
                    }
                    is Lost -> {
                        pending--
                        reasons += "${r.method.label}: ${r.reason}"
                        note("Free WARP: ${r.method.label} ${r.reason}")
                    }
                }
            }
        } finally {
            // Only this race's Aethers end: clearing a cancel here once let a cancelled connect start the next race.
            over.set(true)
            for (p in mine) end(p)
        }
        throw WarpException(R.string.warp_no_way, "Free WARP could not connect on this network. ${reasons.joinToString("; ")}")
    }

    /** One Aether on one gateway: Won once it serves, or Lost with why. Its programs are in `mine`, for the race to end. */
    private fun attempt(
        method: Warp.Method,
        psiphon: Boolean,
        region: String?,
        sni: String,
        peer: String?,
        limitMs: Long,
        handoff: Warp.Handoff?,
        style: Int,
        fixedPort: Int?,
        through: Int?,
        fresh: Boolean,
        mine: MutableSet<Process>,
        over: () -> Boolean,
    ): Any {
        val relay = if (method == Warp.Method.H2_HIDDEN) startRelay(style).also { mine += it.second } else null
        val port = fixedPort ?: freePort()
        val psiphonPort = if (psiphon) freePort() else null
        val args = Warp.args(method, port, config, psiphonPort?.let { Warp.Psiphon(psiphonBin.path, it, region) }, peer, sni, handoff, relay?.first ?: through, fresh)
        val said = LinkedBlockingQueue<String>()
        var won = false
        var gateway: String? = null
        val stalls = ArrayDeque<Long>()
        val process = launch(args, "warp ${method.name.lowercase()}", quiet = fresh && through != null) { _, text ->
            if (won) {
                if (exit == null) exit = Warp.exitCountry(text)
                // The tunnel keeps losing its traffic: what Iran's firewall does to a name it has learned.
                if (Warp.STALLED.containsMatchIn(text)) {
                    stalled = true
                    val now = System.currentTimeMillis()
                    while (stalls.isNotEmpty() && now - stalls.first() >= Warp.STALL_WINDOW_MS) stalls.removeFirst()
                    stalls.addLast(now)
                    if (stalls.size >= Warp.STALLS_TO_SWITCH) {
                        stalls.clear()
                        if (method.showsName && through == null) switchName(sni)
                    }
                }
                return@launch
            }
            Warp.exitCountry(text)?.let { exit = it }
            // The gateway, to try first next time.
            if (gateway == null) gateway = Warp.gateway(text)
            if (Warp.NO_IPV6.containsMatchIn(text)) {
                said.offer("this network has no IPv6")
            } else if (Warp.ready(text, port)) {
                won = true
                said.offer("")
            }
        }
        mine += process
        relay?.let { (_, program) ->
            // The relay ends with its tunnel.
            Thread {
                runCatching { process.waitFor() }
                end(program)
            }.apply { isDaemon = true }.start()
        }
        val until = System.currentTimeMillis() + limitMs
        while (true) {
            val text = said.poll(200, TimeUnit.MILLISECONDS)
            if (text == "") return Won(method, port, process, psiphonPort, gateway ?: peer, style, relay?.second)
            val reason = text ?: when {
                over() || cancelled -> "stopped"
                exitCode(process) != null -> "stopped"
                System.currentTimeMillis() >= until -> "didn't connect in time"
                else -> null
            } ?: continue
            end(process)
            // The next try may want the same port.
            Programs.pause(1_000) { exitCode(process) != null }
            return Lost(method, reason)
        }
    }

    /** Starts the relay that hides the server name (libhello.so, one of two ways by `style`): its port and program. */
    private fun startRelay(style: Int): Pair<Int, Process> {
        val port = freePort()
        checkCancelled()
        val p = ProcessBuilder(hello.path, "relay", "$port", "$style").directory(dir).redirectErrorStream(true).start()
        processes += p
        val ready = LinkedBlockingQueue<Boolean>()
        Thread {
            runCatching { p.inputStream.bufferedReader().useLines { lines -> lines.forEach { if (it.trim() == "ready") ready.offer(true) } } }
            ready.offer(false)
        }.apply { isDaemon = true }.start()
        if (ready.poll(5, TimeUnit.SECONDS) == true) return port to p
        end(p)
        throw IOException("the relay that hides the name did not start")
    }

    /** Starts Aether with its output in the log, unless `quiet`; `onLine` sees each message. */
    private fun launch(args: List<String>, tag: String, quiet: Boolean = false, onLine: (Process, String) -> Unit = { _, _ -> }): Process {
        val builder = ProcessBuilder(listOf(aether.path) + network.args(args)).directory(dir).redirectErrorStream(true)
        builder.environment()["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
        // No new Aether after a cancel, even one that was starting just as it came.
        checkCancelled()
        val process = builder.start()
        processes += process
        if (cancelled) {
            process.destroy()
            processes -= process
            checkCancelled()
        }
        runCatching { process.outputStream.close() }
        Thread {
            runCatching {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.isBlank()) return@forEach
                        val text = Warp.message(line)
                        if (!quiet) append("[$tag] $text")
                        onLine(process, text)
                    }
                }
            }
            processes -= process
        }.apply { isDaemon = true }.start()
        return process
    }

    /** Runs one Aether to the end, or stops it after `timeoutMs`. */
    private fun runToEnd(args: List<String>, timeoutMs: Long) {
        val process = launch(args, "warp")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (exitCode(process) == null) {
            if (cancelled || System.currentTimeMillis() > deadline) {
                process.destroy()
                break
            }
            Thread.sleep(250)
        }
        processes -= process
    }

    private fun exitCode(p: Process): Int? = try {
        p.exitValue()
    } catch (_: IllegalThreadStateException) {
        null
    }

    private fun checkCancelled() {
        if (cancelled) throw IOException("cancelled")
    }

    /** Cloudflare's view of a request through `port`: its country, or null if nothing came through. */
    private fun traceCountry(port: Int): String? {
        val connection = URL(TRACE_URL).openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) as HttpsURLConnection
        try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            if (connection.responseCode != 200) return null
            val body = connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            return body.lines().firstOrNull { it.startsWith("loc=") }?.removePrefix("loc=")?.takeIf { it.isNotBlank() }
        } finally {
            connection.disconnect()
        }
    }

    private fun note(text: String) = append(text)

    @Synchronized
    private fun append(text: String) {
        runCatching { log.appendText("$text\n") }
        Log.i(TAG, text)
    }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    companion object {
        private const val TAG = "Bridge"
        private const val WAYS_FILE = "bridge-warp-ways.json"

        /** The ways that were cut while connected, and when: the next move leaves them for last. */
        private val CUTS = mutableListOf<Pair<Warp.Method, Long>>()

        /** Which ways a silent tunnel moves to first. */
        private val MOVE_ORDER = listOf(Warp.Method.H3, Warp.Method.H2_HIDDEN, Warp.Method.H2, Warp.Method.H2_FRAGMENT, Warp.Method.H2_IPV6)
        private const val NAMES_FILE = "bridge-warp-names.json"
        private val NAMES_LOCK = Any()
        private val FINDER_LOCK = Any()

        /** The SNI finder that runs now; the service's and the user's share this, so there is never more than one. */
        private var finder: WarpRunner? = null

        val isFinding get() = synchronized(FINDER_LOCK) { finder != null }

        /** The server name the tunnel in use shows the network, or null without one. */
        @Volatile
        var liveName: String? = null
            private set

        /** Runs, on any thread, when the server names or the one in use change: the SNI page shows them. */
        @Volatile
        var onNames: (() -> Unit)? = null

        /** How long each address of the SNI list gets; many networks in Iran never answer for GitHub. */
        private const val LIST_MS = 8_000
        private const val QUICK_MS = 10_000L

        /** How long two other ways get while the VPN stays on, a tunnel beside others, and one inside another. */
        private const val MOVE_MS = 25_000L
        private const val APART_MS = 40_000L
        private const val INSIDE_MS = 30_000L

        /** As long as the finder gives a name's tunnel to connect. */
        private const val IPV6_FIRST_MS = Warp.FINDER_NAME_MS

        /** TLS that takes any certificate, for the finder's check over IPv6 only (see tlsScreen). */
        private val ANY_CERTIFICATE: javax.net.ssl.SSLSocketFactory by lazy {
            @android.annotation.SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
            val any = object : javax.net.ssl.X509TrustManager {
                override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) = Unit
                override fun getAcceptedIssuers() = emptyArray<java.security.cert.X509Certificate>()
            }
            javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, arrayOf(any), null) }.socketFactory
        }
        private val ACCOUNT_LOCK = Any()
        private const val TRACE_URL = "https://www.cloudflare.com/cdn-cgi/trace"
        private const val ATTEMPT_MS = 75_000L
        private const val REGISTER_MS = 90_000L
        private const val PSIPHON_READY_MS = 90_000L

        /** With a full-speed exit abroad, Psiphon has to start in that country before the handshake. */
        private const val HANDOFF_MS = 180_000L

        /** Whether the phone's own network has the IPv6 internet: the address it would send from. Connecting a UDP socket sends nothing. */
        private fun hasInternetIpv6(): Boolean = try {
            java.net.DatagramSocket().use {
                it.connect(InetSocketAddress(Warp.FINDER_ADDRESS6, 443))
                Warp.isInternetIpv6(it.localAddress)
            }
        } catch (_: Exception) {
            false
        }

        fun isAvailable(context: Context) =
            Build.VERSION.SDK_INT >= Warp.MIN_SDK && File(context.applicationInfo.nativeLibraryDir, "libaether.so").exists()
    }
}
