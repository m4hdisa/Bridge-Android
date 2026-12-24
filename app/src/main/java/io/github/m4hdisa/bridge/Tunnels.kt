package io.github.m4hdisa.bridge

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Opens the free ways for a connection: one tunnel, one inside another, and the relays Bridge moves
 * through when a way doesn't get through by itself. Each ends as a local SOCKS port that sing-box or
 * the next tunnel uses. As on Windows (openHop, openRelayed and viaWarpChecked in src/main/core.ts).
 */
class Tunnels(private val context: Context, private val log: File, private val apart: String? = null, private val cancelled: () -> Boolean) {
    /** What the screen shows while connecting: a string resource with its arguments, and the path being tried. */
    class Step(val res: Int, val args: List<String> = emptyList(), val hops: List<Hop>? = null)

    /** What came of it: the port for sing-box, the tunnels really opened (outer first), the relays that didn't answer, and Free WARP's runner when it is WARP on the own line. */
    class Result(val port: Int, val hops: List<Hop>, val relayed: Boolean, val failed: List<Ways.Past> = emptyList(), val warp: WarpRunner? = null, val note: Int? = null)

    private val free = FreeWays(context, ::note)
    private val open = CopyOnWriteArrayList<Opened>()
    private val runners = CopyOnWriteArrayList<WarpRunner>()
    private val relayFile = File(context.filesDir, "bridge-relays.json")

    var progress: (Step) -> Unit = {}

    @Volatile
    private var stopped = false
    private val off = { stopped || cancelled() }

    private fun note(text: String) {
        runCatching { synchronized(LOG_LOCK) { log.appendText("$text\n") } }
    }

    fun stop() {
        stopped = true
        for (r in runners) r.stop()
        for (o in open) o.stop()
        free.stop()
        runners.clear()
        open.clear()
    }

    /** Whether every tunnel of the connection still has its program running. */
    val alive get() = open.all { it.alive }

    // ---------- one tunnel ----------

    private fun runner() = WarpRunner(context, log).also {
        runners += it
        if (stopped) it.stop()
    }

    /** Opens one tunnel: straight from this phone, or through the one on `through`. */
    fun openHop(hop: Hop, through: Int?, inside: WayKind?, halt: () -> Boolean, say: (Int, String) -> Unit = { _, _ -> }): Opened {
        if (!free.installed(hop.kind)) throw IOException("${hop.kind.label} isn't available on this phone")
        val o = FreeWays.Options(through, inside?.id, apart, say, halt)
        val opened = when (hop.kind) {
            WayKind.Opera, WayKind.VeePN, WayKind.OneVPN, WayKind.VpnGate -> free.openNetwork(hop.kind, hop.location, o)
            WayKind.Tor -> free.openTor(hop.location, o)
            WayKind.Lantern -> free.openLantern(hop.location, o)
            WayKind.Proton -> free.openProton(hop.location, o)
            WayKind.Firefox -> FoxCore.get(context).let { core -> Opened(core.connect(hop.location, through) { halt() }) { core.disconnect() } }
            WayKind.Psiphon -> runner().openPsiphon(hop.location, through, listOfNotNull(apart, inside?.id).joinToString("-").ifEmpty { null }, halt)
            WayKind.Warp -> if (through != null) runner().openInside(through, halt) else runner().openApart(halt)
        }
        open += opened
        return opened
    }

    private fun close(o: Opened?) {
        o ?: return
        o.stop()
        open -= o
    }

    // ---------- the way the user chose ----------

    /** Opens what `selected` names (one of Ways' ids) and returns where sing-box goes. */
    fun connect(selected: String, store: Store, onDied: () -> Unit): Result {
        if (selected == Ways.AUTO_FREE) return auto(store, onDied)
        val kind = Ways.kindOf(selected)
        val hops = if (kind == null) store.chain else listOf(Hop(kind, store.placeOf(kind)))
        val relay = if (kind == null) Relay.NONE else store.relayOf(kind)
        return when {
            hops.isEmpty() -> throw IOException("no way chosen")
            relay.server != null && kind != null -> viaServer(relay.server, hops[0], store)
            relay.kind != null && Ways.canNest(relay.kind, hops[0].kind) -> nested(listOf(Hop(relay.kind, relay.location)) + inside(hops[0]), true)
            hops.size > 1 -> nested(hops, false)
            kind == WayKind.Warp -> warp(store.warpLocation, relay.none, onDied)
            kind in Ways.STRAIGHT_UNLESS_CHOSEN || relay.none -> nested(hops, false)
            else -> relayed(hops[0])
        }
    }

    /**
     * Free, automatic: each free way in turn (Ways.autoOrder), with its own location and relay, until one
     * connects. On a network seen before, what connected there goes first and what lately didn't goes last;
     * on a new one, the way that connected last anywhere goes first.
     */
    private fun auto(store: Store, onDied: () -> Unit): Result {
        val network = NetworkCode.of(context)
        val seen = network?.let { store.autoSeen(it) }.orEmpty()
        val order = (if (seen.isNotEmpty()) Ways.autoOrderOn(seen, last = store.lastAuto) else Ways.autoOrder(store.lastAuto)).filter { FreeWays.isInstalled(context, it) && (it != WayKind.Proton || Proton.user(context) != null) }
        val missed = mutableListOf<String>()
        // Failures are written only once another way connects: when none does, the network itself is down
        // (or moving), and that says nothing about the ways, so it mustn't wipe out what was learned.
        val failedHere = mutableListOf<WayKind>()
        autoConnected = null
        order.firstOrNull()?.takeIf { (seen[it]?.ok ?: 0) > 0 }?.let { note("Auto: ${it.label} connected on this network before, so it goes first") }
        for (kind in order) {
            if (off()) throw IOException("cancelled")
            note("Auto: trying ${kind.label}")
            progress(Step(R.string.progress_auto, listOf(kind.label), listOf(Hop(kind))))
            try {
                val result = connect(Ways.idOf(kind), store, onDied)
                note("Auto: connected through ${kind.label}")
                store.lastAuto = kind
                network?.let { n ->
                    for (f in failedHere) store.noteAuto(n, f, false)
                    store.noteAuto(n, kind, true)
                }
                autoConnected = network?.let { it to kind }
                return result
            } catch (e: IOException) {
                if (off()) throw e
                note("Auto: ${kind.label} didn't connect (${e.message})")
                failedHere += kind
                missed += kind.label
                // Whatever this try left open goes before the next one starts.
                for (r in runners) r.stop()
                for (o in open) o.stop()
                runners.clear()
                open.clear()
            }
        }
        throw IOException("none of the free ways connected (${missed.joinToString()})")
    }

    /** Free WARP's own locations are about the phone's line; inside another tunnel a Psiphon country is Psiphon there. */
    private fun inside(hop: Hop): List<Hop> {
        if (hop.kind != WayKind.Warp) return listOf(hop)
        return listOf(Hop(WayKind.Warp))
    }

    private fun nested(hops: List<Hop>, relayed: Boolean): Result {
        var outer: Opened? = null
        var before: Hop? = null
        for ((i, hop) in hops.withIndex()) {
            val name = hop.kind.label
            val around = before?.kind?.label
            note("Connecting to $name${if (hop.location.isNotEmpty()) " (${hop.location})" else ""}${around?.let { " through $it" } ?: ""}")
            progress(if (around != null) Step(R.string.progress_through, listOf(name, around), hops) else Step(R.string.progress_to, listOf(name), hops))
            val opened = try {
                openHop(hop, outer?.port, before?.kind, off) { res, arg -> progress(Step(res, listOf(arg), hops)) }
            } catch (e: IOException) {
                if (off()) throw e
                // Psiphon inside Firefox VPN didn't answer: Firefox VPN alone works, and the Dashboard says so.
                if (i == 1 && before?.kind == WayKind.Firefox && hop.kind == WayKind.Psiphon) {
                    note("Psiphon didn't connect through Firefox VPN (${e.message}), so Bridge goes on with Firefox VPN alone")
                    return Result(outer!!.port, hops.take(1), false, note = R.string.way_firefox_alone)
                }
                throw e
            }
            if (off()) throw IOException("cancelled")
            note("$name connected (local SOCKS ${opened.port})")
            outer = opened
            before = hop
        }
        return Result(outer!!.port, hops, relayed)
    }

    // ---------- relays ----------

    /** One of the user's own configs as the relay another config connects inside (see Store.serverRelays). */
    fun ownServer(id: String, store: Store): Result {
        val server = store.servers.firstOrNull { it.id == id } ?: throw IOException("The config chosen as the relay is no longer in Bridge; choose another relay")
        note("Connecting to ${server.name} (your config) as the relay for your config")
        progress(Step(R.string.progress_to, listOf(server.name)))
        val relay = OwnRelay.open(context, server, log)
        open += relay
        if (off()) throw IOException("cancelled")
        note("${server.name} answered (local SOCKS ${relay.port})")
        return Result(relay.port, emptyList(), true)
    }

    /** The way through one of the user's own servers, which Xray runs as a local SOCKS port (see OwnRelay). */
    private fun viaServer(id: String, hop: Hop, store: Store): Result {
        val server = store.servers.firstOrNull { it.id == id } ?: throw IOException("The server chosen as the relay is no longer in Bridge; choose another relay")
        val name = hop.kind.label
        note("Connecting to ${server.name} (your server) as the relay for $name")
        progress(Step(R.string.progress_to, listOf(server.name), listOf(hop)))
        val relay = OwnRelay.open(context, server, log)
        open += relay
        if (off()) throw IOException("cancelled")
        note("${server.name} answered (local SOCKS ${relay.port}); connecting to $name through it")
        progress(Step(R.string.progress_through, listOf(name, server.name), listOf(hop)))
        val opened = try {
            openHop(inside(hop)[0], relay.port, null, off) { res, arg -> progress(Step(res, listOf(arg), listOf(hop))) }
        } catch (e: IOException) {
            if (off()) throw e
            throw IOException("$name didn't connect through ${server.name}: ${e.message}")
        }
        note("$name connected through ${server.name} (local SOCKS ${opened.port})")
        return Result(opened.port, listOf(hop), true)
    }

    private class Attempt(val relay: WayKind?, val outer: Opened?, val opened: Opened)

    /**
     * Opens `hop` through whichever relay gets it there: the phone's own line or another free way. The
     * next relay starts when one fails, or has been silent for a while; the first that carries a
     * request wins and the others are stopped. Bridge starts with it next time.
     */
    private fun relayed(hop: Hop, skipOwn: Boolean = false): Result {
        val name = hop.kind.label
        fun called(r: WayKind?) = r?.label ?: "your own internet"
        val past = DEAD[hop.kind]?.takeIf { System.currentTimeMillis() - it.second < RELAY_DEAD_MS }?.first
        val network = NetworkCode.of(context)
        val here = network?.let { relayHere(hop.kind, it) }
        val last = here ?: lastRelay(hop.kind)
        val order = Ways.relayOrder(hop.kind, last, past, here).filter { !(skipOwn && it == null) && (it == null || free.installed(it)) }
        if (here?.kind != null && order.firstOrNull() == here.kind) note("$name: it connected through ${called(here.kind)} on this network last time, so that goes first")
        val failed = CopyOnWriteArrayList<Ways.Past>()
        val errors = CopyOnWriteArrayList<String>()
        val won = java.util.concurrent.atomic.AtomicReference<Attempt?>()
        val halt = { off() || won.get() != null }
        val lock = Object()

        fun attempt(relay: WayKind?) {
            var outer: Opened? = null
            var opened: Opened? = null
            try {
                if (relay != null) outer = openHop(Hop(relay), null, null, halt)
                if (halt()) throw IOException("cancelled")
                opened = openHop(hop, outer?.port, relay, halt)
                if (!Net.pingThroughSocks(opened.port, 8_000) && !Net.pingThroughSocks(opened.port, 8_000)) throw IOException("connected, but nothing got through")
                if (halt() || !won.compareAndSet(null, Attempt(relay, outer, opened))) throw IOException("not needed")
            } catch (e: Exception) {
                close(opened)
                close(outer)
                if (halt()) return
                failed += Ways.Past(relay)
                errors += "${called(relay)}: ${e.message}"
                note("$name: no answer through ${called(relay)} (${e.message})")
            }
        }

        val running = mutableListOf<Thread>()
        var before: WayKind? = null
        for ((i, relay) in order.withIndex()) {
            if (halt()) break
            val trying = if (relay == null) listOf(hop) else listOf(Hop(relay), hop)
            if (i > 0) note("$name: ${called(before)} doesn't answer, so Bridge tries ${called(relay)}")
            progress(if (relay == null) Step(R.string.progress_to, listOf(name), trying) else Step(if (i > 0) R.string.progress_switch_relay else R.string.progress_through, listOf(name, relay.label), trying))
            before = relay
            val one = Thread {
                attempt(relay)
                synchronized(lock) { lock.notifyAll() }
            }.apply { isDaemon = true; start() }
            running += one
            val slow = hop.kind == WayKind.Tor || relay == WayKind.Tor
            val helped = relay == null && last?.kind != null
            val patience = if (hop.kind == WayKind.Firefox) Long.MAX_VALUE / 2_000_000 else if (helped) (if (slow) 12_000L else 8_000L) else if (slow) 20_000L else 12_000L
            Programs.pause(patience) { halt() || !one.isAlive }
        }
        while (!halt() && running.any { it.isAlive }) Thread.sleep(100)
        val w = won.get()
        if (off()) {
            close(w?.opened)
            close(w?.outer)
            throw IOException("cancelled")
        }
        if (w == null) throw IOException("$name could not connect through any relay: ${errors.joinToString("; ")}")
        note("$name connected${w.relay?.let { " through ${it.label}" } ?: ""} (local SOCKS ${w.opened.port})")
        rememberRelay(hop.kind, w.relay, network)
        return Result(w.opened.port, if (w.relay == null) listOf(hop) else listOf(Hop(w.relay), hop), w.relay != null, failed.toList())
    }

    private fun relays(): JSONObject = runCatching { JSONObject(relayFile.readText()) }.getOrDefault(JSONObject())

    private fun lastRelay(kind: WayKind): Ways.Past? {
        val o = relays().optJSONObject(kind.id) ?: return null
        val relay = WayKind.of(o.optString("relay"))
        return Ways.Past(relay).takeIf { System.currentTimeMillis() - o.optLong("at") < (if (relay == WayKind.Tor) RELAY_REMEMBER_TOR_MS else RELAY_REMEMBER_MS) }
    }

    /** What `kind` connected through on this network last time (NetworkCode), if that isn't long ago. */
    private fun relayHere(kind: WayKind, network: String): Ways.Past? {
        val o = relays().optJSONObject("${kind.id}@$network") ?: return null
        return Ways.Past(WayKind.of(o.optString("relay"))).takeIf { System.currentTimeMillis() - o.optLong("at") < RELAY_HERE_REMEMBER_MS }
    }

    /**
     * By kind, counted from when it was found, not from its last use: the faster ones get another chance in time.
     * On this network (`network`), from its last use, since it goes first there each time it still works.
     */
    private fun rememberRelay(kind: WayKind, relay: WayKind?, network: String? = null) {
        val all = relays()
        if (lastRelay(kind)?.let { it.kind == relay } != true) all.put(kind.id, JSONObject().put("relay", relay?.id ?: "none").put("at", System.currentTimeMillis()))
        if (network != null) all.put("${kind.id}@$network", JSONObject().put("relay", relay?.id ?: "none").put("at", System.currentTimeMillis()))
        // Only the networks used most lately are kept.
        all.keys().asSequence().filter { '@' in it }.toList().sortedByDescending { all.optJSONObject(it)?.optLong("at") ?: 0L }.drop(RELAY_HERE_KEPT).forEach { all.remove(it) }
        runCatching { relayFile.writeText(all.toString()) }
    }

    /** What the full test showed: for each network, the best thing to reach it through. */
    fun learn(test: WayTest) {
        for (kind in Ways.FREE + WayKind.Warp) {
            val best = test.tries.filter { t -> t.score > 0 && t.hops.last().kind == kind && (t.alone || Ways.relayOrder(kind).contains(t.hops[0].kind)) }.maxByOrNull { it.score } ?: continue
            rememberRelay(kind, if (best.alone) null else best.hops[0].kind)
        }
    }

    // ---------- Free WARP ----------

    /**
     * Free WARP. A country goes as always. With no country it is WARP alone, as long as a real
     * request gets through it: WARP can connect and still carry nothing (the firewall lets its
     * handshake through and then chokes it), so then Bridge tries an exit in Germany at full speed
     * (Fastest only), then WARP through the other free ways. When WARP alone went silent twice
     * lately, Germany goes first, but WARP alone still gets its turn. As on Windows (viaWarpChecked).
     */
    private fun warp(location: String, ownLineOnly: Boolean, onDied: () -> Unit): Result {
        val runner = runner()
        val hops = listOf(Hop(WayKind.Warp))
        val say = { res: Int -> progress(Step(res, hops = if (Warp.usesPsiphon(location)) hops + Hop(WayKind.Psiphon, Warp.psiphonRegion(location).orEmpty()) else hops)) }
        val plain = location == Warp.FASTEST || location == Warp.IRAN
        if (!plain || ownLineOnly) {
            val port = runner.start(location, say, onDied)
            return Result(port, if (Warp.usesPsiphon(location) && runner.exit != null) hops + Hop(WayKind.Psiphon, Warp.psiphonRegion(location).orEmpty()) else hops, false, warp = runner)
        }
        val now = System.currentTimeMillis()
        val deaths = synchronized(WARP_DEATHS) { WARP_DEATHS.removeAll { now - it > Warp.DEATHS_WINDOW_MS }; WARP_DEATHS.size }
        val cut = deaths >= Warp.DEATHS_TO_AVOID
        var failure: WarpException? = null

        fun own(): Result? {
            try {
                val port = runner.start(location, say, onDied)
                if (carries(port, "WARP")) return Result(port, hops, false, warp = runner)
                note("Free WARP: WARP connected, but nothing got through it")
                runner.lostTraffic(0)
                runner.drop()
            } catch (e: WarpException) {
                if (off()) throw e
                failure = e
                note("Free WARP: WARP didn't connect on your own internet (${e.message})")
            }
            return null
        }

        fun germany(): Result? {
            say(if (cut) R.string.progress_handoff else R.string.progress_germany)
            val port = runner.standIn({}, onDied) ?: return null
            if (carries(port, "the exit in Germany")) return Result(port, hops, false, warp = runner)
            note("Free WARP: the exit in Germany connected, but nothing got through it")
            runner.drop()
            return null
        }

        if (cut) note("Free WARP: WARP on your own internet stopped carrying traffic $deaths times in the last ${Warp.DEATHS_WINDOW_MS / 60_000} minutes, so something else goes first")
        val steps: List<() -> Result?> = if (location != Warp.FASTEST) listOf(::own) else if (cut) listOf(::germany, ::own) else listOf(::own, ::germany)
        for (step in steps) {
            val r = step()
            if (off()) throw IOException("cancelled")
            if (r != null) return r
        }
        note("Free WARP: trying WARP through another free way")
        return try {
            relayed(Hop(WayKind.Warp), skipOwn = true)
        } catch (e: IOException) {
            if (off()) throw e
            note("Free WARP: ${e.message}")
            throw failure ?: WarpException(R.string.warp_no_way, "Free WARP could not connect on this network")
        }
    }

    /**
     * Whether a real request through this port gets an answer within Warp.CARRY_MS: Google's and
     * Cloudflare's at once, again and again, and either one is enough. A tunnel on a slow line may
     * take a while for its first one; only one that answers neither in all that time is given up.
     */
    private fun carries(port: Int, what: String): Boolean {
        val until = System.currentTimeMillis() + Warp.CARRY_MS
        var tries = 0
        while (!off()) {
            val left = (until - System.currentTimeMillis()).toInt()
            if (left < 500) break
            tries++
            val answers = java.util.concurrent.LinkedBlockingQueue<Boolean>()
            val timeout = minOf(8_000, left)
            for ((host, path) in listOf("www.google.com" to "/generate_204", "www.cloudflare.com" to "/cdn-cgi/trace")) {
                Thread { answers.offer(Net.askThroughSocks(port, host, path, timeout) in setOf(200, 204)) }.apply { isDaemon = true }.start()
            }
            for (i in 1..2) if (answers.poll(timeout + 1_000L, java.util.concurrent.TimeUnit.MILLISECONDS) == true) return true
            Programs.pause(1_000) { off() || System.currentTimeMillis() >= until }
        }
        if (!off()) note("Free WARP: neither www.google.com nor www.cloudflare.com answered through $what in ${Warp.CARRY_MS / 1000} s ($tries tries)")
        return false
    }

    companion object {
        private val LOG_LOCK = Any()

        /** The relay that stopped carrying a way while connected, and when: the next connect leaves it for last. */
        private val DEAD = java.util.concurrent.ConcurrentHashMap<WayKind, Pair<Ways.Past, Long>>()

        /** When WARP on the own line went silent. */
        private val WARP_DEATHS = mutableListOf<Long>()
        private const val RELAY_DEAD_MS = 10 * 60 * 1000L
        private const val RELAY_REMEMBER_MS = 12 * 60 * 60 * 1000L
        /** What a way connected through on one network goes first there for this long after it was last used. */
        private const val RELAY_HERE_REMEMBER_MS = 7 * 24 * 60 * 60 * 1000L
        /** At most this many way-and-network records are kept. */
        private const val RELAY_HERE_KEPT = 200
        private const val RELAY_REMEMBER_TOR_MS = 60 * 60 * 1000L

        /** The connection on these tunnels went silent and Bridge is about to connect again. */
        /** The network and way Auto connected through on this connection: noted as failed there if it stops carrying traffic. */
        @Volatile
        var autoConnected: Pair<String, WayKind>? = null

        /** Auto's way connected and then stopped carrying traffic: next time the other ways that work on this network go first. */
        fun autoDied(context: Context, store: Store): WayKind? {
            val (network, kind) = autoConnected ?: return null
            autoConnected = null
            // Not when the phone moved to another network meanwhile: the tunnel died with the move, not because of the old network.
            if (NetworkCode.of(context) != network) return null
            store.noteAuto(network, kind, false)
            return kind
        }

        fun died(hops: List<Hop>) {
            val inner = hops.lastOrNull()?.kind ?: return
            val now = System.currentTimeMillis()
            if (hops.size == 1 && inner == WayKind.Warp) synchronized(WARP_DEATHS) { WARP_DEATHS += now }
            else DEAD[inner] = Ways.Past(if (hops.size > 1) hops[0].kind else null) to now
        }
    }
}
