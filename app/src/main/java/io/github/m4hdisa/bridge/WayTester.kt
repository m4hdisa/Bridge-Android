package io.github.m4hdisa.bridge

import android.content.Context
import java.io.File
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The full test: opens each free way alone and inside each other, measures what comes through, and
 * opens the best few once more and watches them. Only local proxies: the phone's traffic isn't
 * touched, connected or not. As on Windows (src/main/waytest.ts), with fewer tunnels at once and a
 * shorter limit, since a phone has less memory and its data may cost money.
 */
class WayTester(private val context: Context, private val log: File, private val show: (WayTest) -> Unit) {
    private val file = File(context.filesDir, "bridge-way-test.json")

    @Volatile
    private var stopped = false

    @Volatile
    private var test = WayTest(false, 0, emptyList())
    private val lock = Any()
    private val speedOne = Semaphore(1)
    private val innerRoom = Semaphore(INNER_AT_ONCE)

    /** Firefox VPN's core has one proxy, so only one way at a time can go through it. */
    private val foxOne = Semaphore(1)

    fun last(): WayTest? = runCatching { WayTest.fromJson(file.readText()) }.getOrNull()

    fun stop() {
        stopped = true
    }

    private fun change(edit: (WayTest) -> WayTest) {
        val now = synchronized(lock) {
            test = edit(test)
            test
        }
        show(now)
    }

    private fun set(i: Int, edit: (WayTry) -> WayTry) = change { t -> t.copy(tries = t.tries.mapIndexed { n, w -> if (n == i) edit(w) else w }) }

    private fun note(text: String) {
        runCatching { log.appendText("$text\n") }
    }

    /** Runs the whole test; takes up to about three minutes. `kinds` are the ways that can run here now. */
    fun run(kinds: List<WayKind>): WayTest {
        val ways = Ways.toTest(kinds)
        val started = System.currentTimeMillis()
        val until = started + OPEN_LIMIT_MS
        change { WayTest(true, started, ways.map { WayTry(it) }) }
        note("Full test: ${ways.size} ways")
        val enough = { System.currentTimeMillis() - started > ENOUGH_AFTER_MS && test.tries.count { it.score >= GOOD_SCORE } >= FINALISTS }
        val over = { stopped || System.currentTimeMillis() > until || enough() }
        val outerRoom = Semaphore(OUTER_AT_ONCE)
        val groups = kinds.map { kind ->
            Thread { if (room(outerRoom, over)) try { group(kind, ways, over) } finally { outerRoom.release() } }.apply { isDaemon = true; start() }
        }
        groups.forEach { it.join() }
        change { t -> t.copy(tries = t.tries.map { if (it.state in UNFINISHED) it.copy(state = WayTry.State.Skipped) else it }) }
        if (!stopped) hold()
        val best = WayTest.bestOf(test.tries)
        change { it.copy(running = false, finishedAt = System.currentTimeMillis(), step = WayTest.Step.Confirm, best = best, confirmed = best >= 0 && test.tries[best].probes > 0, stopped = stopped) }
        val done = test
        note("Full test: ${done.tries.count { it.state == WayTry.State.Ok }} ways work${if (best >= 0) "; the best is ${done.tries[best].hops.joinToString(" > ") { it.kind.label }}" else ""}")
        if (done.tries.any { it.state == WayTry.State.Ok } || !stopped) runCatching { file.writeText(done.toJson().toString()) }
        Tunnels(context, log) { true }.learn(done)
        return done
    }

    private fun room(s: Semaphore, over: () -> Boolean): Boolean {
        while (!over()) if (s.tryAcquire(250, TimeUnit.MILLISECONDS)) return true
        return false
    }

    /** A network alone, then the others inside it while it is open. */
    private fun group(outer: WayKind, ways: List<List<Hop>>, over: () -> Boolean) {
        val fox = outer == WayKind.Firefox
        if (fox && !room(foxOne, over)) return
        val tunnels = Tunnels(context, log, apart = "test") { stopped }
        try {
            val alone = ways.indexOfFirst { it.size == 1 && it[0].kind == outer }
            val opened = open(tunnels, alone, Hop(outer), null, null, OUTER_MS, over) ?: return failInner(outer, ways)
            measure(alone, opened.port, over)
            // Without the outer one nothing goes through it.
            if (test.tries[alone].state != WayTry.State.Ok) return failInner(outer, ways)
            ways.indices.filter { ways[it].size == 2 && ways[it][0].kind == outer }.map { i ->
                Thread {
                    val inner = ways[i][1]
                    val foxInside = inner.kind == WayKind.Firefox
                    if (foxInside && !room(foxOne, over)) return@Thread
                    try {
                        if (!room(innerRoom, over)) return@Thread
                        try {
                            val one = open(tunnels, i, inner, opened.port, outer, INNER_MS, over) ?: return@Thread
                            try {
                                measure(i, one.port, over)
                            } finally {
                                one.stop()
                            }
                        } finally {
                            innerRoom.release()
                        }
                    } finally {
                        if (foxInside) foxOne.release()
                    }
                }.apply { isDaemon = true; start() }
            }.forEach { it.join() }
        } finally {
            tunnels.stop()
            if (fox) foxOne.release()
        }
    }

    private fun failInner(outer: WayKind, ways: List<List<Hop>>) = change { t ->
        t.copy(tries = t.tries.mapIndexed { i, w -> if (ways[i].size == 2 && ways[i][0].kind == outer && w.state == WayTry.State.Waiting) w.copy(state = WayTry.State.Skipped) else w })
    }

    private fun open(tunnels: Tunnels, i: Int, hop: Hop, through: Int?, inside: WayKind?, limitMs: Long, over: () -> Boolean): Opened? {
        val began = System.currentTimeMillis()
        set(i) { it.copy(state = WayTry.State.Connecting) }
        val halt = { over() || System.currentTimeMillis() - began > limitMs }
        return try {
            val opened = tunnels.openHop(hop, through, inside, halt)
            if (!Net.pingThroughSocks(opened.port, 8_000) && !Net.pingThroughSocks(opened.port, 8_000)) {
                opened.stop()
                throw java.io.IOException("nothing got through")
            }
            set(i) { it.copy(state = WayTry.State.Measuring, readyMs = System.currentTimeMillis() - began) }
            opened
        } catch (e: Exception) {
            // Out of time for the whole test says nothing about this way.
            val cutShort = over()
            set(i) { it.copy(state = if (cutShort) WayTry.State.Skipped else WayTry.State.Fail) }
            null
        }
    }

    private fun measure(i: Int, port: Int, over: () -> Boolean) {
        val pings = Net.pingsThroughSocks(port, 5, 8_000).sorted()
        if (pings.isEmpty()) return set(i) { it.copy(state = WayTry.State.Fail) }
        val ping = pings[pings.size / 2]
        set(i) { it.copy(pingMs = ping, jitterMs = pings.last() - pings.first()) }
        val sites = arrayOfNulls<SiteCheck>(SITES.size)
        var udp = false
        var exit: String? = null
        val checks = SITES.mapIndexed { n, s -> Thread { sites[n] = checkSite(port, s) } } + Thread { udp = Net.udpThroughSocks(port) } + Thread { exit = Net.countryThroughSocks(port) }
        checks.forEach { it.isDaemon = true; it.start() }
        checks.forEach { it.join(20_000) }
        set(i) { it.copy(sites = sites.filterNotNull(), udp = udp, exit = exit) }
        // One download at a time, or they would share the line and all look slow.
        if (!room(speedOne) { stopped }) return set(i) { it.copy(state = WayTry.State.Skipped) }
        val mbps = try {
            Net.speedThroughSocks(port, 3_000_000, 2_500)
        } finally {
            speedOne.release()
        }
        set(i) { it.copy(mbps = mbps, state = if (mbps == null && sites.none { s -> s?.state == SiteCheck.State.Ok }) WayTry.State.Fail else WayTry.State.Ok) }
    }

    private class Site(val name: String, val host: String, val path: String, val good: Set<Int>)

    private fun checkSite(port: Int, s: Site): SiteCheck {
        val code = Net.askThroughSocks(port, s.host, s.path, 7_000) ?: Net.askThroughSocks(port, s.host, s.path, 7_000)
        return SiteCheck(s.name, if (code == null) SiteCheck.State.Dead else if (code in s.good) SiteCheck.State.Ok else SiteCheck.State.Refused)
    }

    /**
     * Opens the best few once more and watches each for a while: the firewall lets many tunnels
     * through and cuts them seconds later. Opening them again also shows they come back.
     */
    private fun hold() {
        var foxes = 0
        val finalists = test.tries.indices.filter { test.tries[it].score > 0 }.sortedByDescending { test.tries[it].score }
            .filter { i -> test.tries[i].hops.none { it.kind == WayKind.Firefox } || foxes++ == 0 }.take(FINALISTS)
        if (finalists.isEmpty()) return
        change { it.copy(step = WayTest.Step.Hold) }
        finalists.map { i ->
            Thread {
                set(i) { it.copy(state = WayTry.State.Holding) }
                val lost = AtomicInteger()
                var probes = 0
                val tunnels = Tunnels(context, log, apart = "test-$i") { stopped }
                try {
                    val began = System.currentTimeMillis()
                    val halt = { stopped || System.currentTimeMillis() - began > OUTER_MS + INNER_MS }
                    var port: Int? = null
                    var before: WayKind? = null
                    for (hop in test.tries[i].hops) {
                        port = tunnels.openHop(hop, port, before, halt).port
                        before = hop.kind
                    }
                    val until = System.currentTimeMillis() + HOLD_MS
                    var row = 0
                    while (!stopped && System.currentTimeMillis() < until && row < 3) {
                        probes++
                        if (Net.pingThroughSocks(port!!, 5_000)) row = 0 else {
                            row++
                            lost.incrementAndGet()
                        }
                        Programs.pause(1_500) { stopped }
                    }
                    val cut = row >= 3
                    val n = probes
                    set(i) { it.copy(state = if (cut) WayTry.State.Cut else WayTry.State.Ok, probes = n, lost = lost.get()) }
                } catch (e: Exception) {
                    set(i) { it.copy(state = if (stopped) WayTry.State.Ok else WayTry.State.Cut) }
                } finally {
                    tunnels.stop()
                }
            }.apply { isDaemon = true; start() }
        }.forEach { it.join() }
    }

    private companion object {
        val UNFINISHED = setOf(WayTry.State.Waiting, WayTry.State.Connecting, WayTry.State.Measuring)
        const val OUTER_AT_ONCE = 4
        const val INNER_AT_ONCE = 3
        const val OUTER_MS = 40_000L
        const val INNER_MS = 25_000L
        const val OPEN_LIMIT_MS = 120_000L
        const val ENOUGH_AFTER_MS = 75_000L
        const val GOOD_SCORE = 2.0
        const val FINALISTS = 3
        const val HOLD_MS = 20_000L
        val SITES = listOf(
            Site("YouTube", "www.youtube.com", "/generate_204", setOf(204)),
            Site("Telegram", "web.telegram.org", "/", setOf(200, 301, 302)),
            Site("Instagram", "www.instagram.com", "/robots.txt", setOf(200)),
            Site("ChatGPT", "api.openai.com", "/v1/models", setOf(401)),
            Site("Discord", "discord.com", "/api/v9/gateway", setOf(200)),
        )
    }
}
