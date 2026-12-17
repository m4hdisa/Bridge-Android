package io.github.m4hdisa.bridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The free ways for real, on this machine's own network: set BRIDGE_PROGRAMS to the resources
 * folder of Bridge for Windows. It only opens local ports.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = android.app.Application::class)
class WaysLiveTest {
    private val programs = System.getenv("BRIDGE_PROGRAMS")
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val log = File.createTempFile("ways", ".log")

    @Before
    fun setUp() {
        assumeTrue("set BRIDGE_PROGRAMS", programs != null)
        // Tor ends with the process that owns it, so it wants a real one.
        org.robolectric.shadows.ShadowProcess.setPid((Class.forName("java.lang.ProcessHandle").let { it.getMethod("pid").invoke(it.getMethod("current").invoke(null)) } as Long).toInt())
        val libs = File(context.filesDir, "libs").apply { mkdirs() }
        for ((from, to) in listOf("free/bridge-free.exe" to "free", "tor/tor.exe" to "tor", "tor/lyrebird.exe" to "lyrebird", "hello/bridge-hello.exe" to "hello", "aether/aether.exe" to "aether", "aether/pt/psiphon-tunnel-core.exe" to "psiphon"))
            File(programs, from).copyTo(File(libs, "lib$to.so"))
        context.applicationInfo.nativeLibraryDir = libs.path
    }

    @After
    fun showLog() {
        if (programs != null) println(log.readLines().filter { !it.startsWith("[") || "free" in it }.joinToString("\n"))
    }

    private fun through(selected: String, store: Store = Store(context)): Tunnels.Result {
        val tunnels = Tunnels(context, log) { false }
        tunnels.progress = { println("  " + context.getString(it.res, *it.args.toTypedArray()) + " " + it.hops?.joinToString(">") { h -> h.kind.label }) }
        try {
            val began = System.currentTimeMillis()
            val r = tunnels.connect(selected, store) {}
            println("$selected: ${r.hops.joinToString(" > ") { it.kind.label }} in ${System.currentTimeMillis() - began} ms, exit ${Net.countryThroughSocks(r.port)}, pings ${Net.pingsThroughSocks(r.port, 5, 8_000)}, ${Net.speedThroughSocks(r.port, 3_000_000, 2_500)} Mbps, udp ${Net.udpThroughSocks(r.port)}, refuses udp ${Net.refusesUdp(r.port)}")
            assertTrue(Net.pingThroughSocks(r.port, 10_000))
            return r
        } finally {
            tunnels.stop()
        }
    }

    @Test fun warp() = through(Warp.ID).let {}
    @Test fun opera() = through(Ways.idOf(WayKind.Opera)).let {}
    @Test fun veepn() = through(Ways.idOf(WayKind.VeePN)).let {}
    @Test fun vpnGate() = through(Ways.idOf(WayKind.VpnGate)).let {}
    @Test fun psiphon() = through(Ways.idOf(WayKind.Psiphon)).let {}
    @Test fun tor() = through(Ways.idOf(WayKind.Tor)).let {}
    @Test fun warpInsideOpera() = through(Ways.CHAIN, Store(context).apply { chain = listOf(Hop(WayKind.Opera), Hop(WayKind.Warp)) }).let {}
    @Test fun operaInsideWarp() = through(Ways.CHAIN, Store(context).apply { chain = listOf(Hop(WayKind.Warp), Hop(WayKind.Opera)) }).let {}

    /** Each WARP method alone, the hidden name's two ways too, then a live tunnel moved to another way. */
    @Test
    fun aLiveTunnelMoves() {
        val runner = WarpRunner(context, log)
        try {
            runner.start(Warp.FASTEST, {}, {})
            assertTrue(runner.movable)
            runner.proven()
            val ports = listOf(Programs.freePort(), Programs.freePort())
            val began = System.currentTimeMillis()
            val port = runner.move(ports)
            println("moved to $port in ${System.currentTimeMillis() - began} ms; remembered ${File(context.filesDir, "warp/bridge-warp-ways.json").takeIf { it.exists() }?.readText()}")
            assertTrue(port in ports && Net.pingThroughSocks(port!!, 10_000))
        } finally {
            runner.stop()
        }
    }

    /**
     * The phone's own sing-box settings, checked by sing-box itself, then run without the VPN part:
     * a request through them reaches the internet, and still does after WARP moves to a spare port.
     */
    @Test
    fun singBoxFollowsTheMove() {
        val box = File(programs, "core/sing-box.exe").path
        val runner = WarpRunner(context, log)
        var process: Process? = null
        try {
            val port = runner.start(Warp.FASTEST, {}, {})
            val spares = listOf(Programs.freePort(), Programs.freePort())
            val clash = LocalAccess(Programs.freePort(), "bridge", "secret")
            val proxy = LocalAccess(Programs.freePort(), "bridge", "secret")
            fun input(selected: String, tcpOnly: Boolean) = BoxInput(
                emptyList(), selected, emptyList(), bypassIran = false, rulesDir = null, logPath = null, clash = clash, proxy = proxy,
                wayPort = port, warpSpares = if (selected == Warp.ID) spares else emptyList(), tcpOnly = tcpOnly, cachePath = File.createTempFile("cache", ".db").path.replace('\\', '/'),
            )
            for ((selected, tcpOnly) in listOf(Warp.ID to false, Ways.idOf(WayKind.Opera) to true, Ways.CHAIN to true)) {
                val file = File.createTempFile("box", ".json").apply { writeText(BoxConfig.build(input(selected, tcpOnly)).json) }
                val check = ProcessBuilder(box, "check", "-c", file.path).redirectErrorStream(true).start()
                val said = check.inputStream.bufferedReader().readText()
                assertTrue("$selected: $said", check.waitFor() == 0)
            }
            val json = org.json.JSONObject(BoxConfig.build(input(Warp.ID, false)).json)
            val inbounds = json.getJSONArray("inbounds")
            json.put("inbounds", org.json.JSONArray((0 until inbounds.length()).map { inbounds.getJSONObject(it) }.filter { it.getString("type") != "tun" }))
            val file = File.createTempFile("box", ".json").apply { writeText(json.toString()) }
            process = ProcessBuilder(box, "run", "-c", file.path).redirectErrorStream(true).redirectOutput(File.createTempFile("box", ".log")).start()
            Thread.sleep(2_000)
            val before = Clash.delay(clash, "proxy", 10_000)
            val moved = runner.move(spares)
            val began = System.currentTimeMillis()
            assertTrue(Clash.select(clash, BoxConfig.warpSpareTag(spares.indexOf(moved))))
            val after = Clash.delay(clash, "proxy", 10_000)
            println("through sing-box: $before ms, moved to spare ${spares.indexOf(moved)}, then $after ms (${System.currentTimeMillis() - began} ms in all)")
            assertTrue(before > 0 && after > 0)
        } finally {
            process?.destroy()
            runner.stop()
        }
    }

    @Test
    fun fullTest() {
        var last = ""
        val tester = WayTester(context, log) { t ->
            val now = t.tries.filter { it.state == WayTry.State.Ok }.size.toString() + " " + t.step
            if (now != last) println("test: " + now.also { last = now })
        }
        val done = tester.run(WayKind.entries.filter { it != WayKind.Firefox })
        for (t in done.tries) println("${t.hops.joinToString(" > ") { it.kind.label }}: ${t.state} ${t.mbps} Mbps ${t.pingMs} ms exit ${t.exit} udp ${t.udp} sites ${t.sites.joinToString { it.name + "=" + it.state }} lost ${t.lost}/${t.probes} score ${t.score}")
        val v = done.verdict
        println("took ${(done.finishedAt - done.startedAt) / 1000} s; best ${done.best}; tunnels ${v.tunnels.map { it.kind }}; relays ${v.relays.map { it.kind }}; failed ${v.failed}")
        assertTrue(done.best >= 0)
    }
}
