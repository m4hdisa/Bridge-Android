package io.github.m4hdisa.bridge

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The free ways' rules: names, relays, the full test's order, its verdict, and Tor's settings. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = android.app.Application::class)
class WaysTest {
    @Test
    fun `every way has an id of its own that leads back to it`() {
        for (kind in WayKind.entries) assertEquals(kind, Ways.kindOf(Ways.idOf(kind)))
        assertTrue(Ways.isWay(Ways.CHAIN))
        assertNull(Ways.kindOf(Ways.CHAIN))
        assertFalse(Ways.isWay(AUTO))
        assertFalse(Ways.isWay("b831381d-6324-4d53-ad4f-8cda48b30811"))
    }

    @Test
    fun `hops and relays survive the settings`() {
        val hops = listOf(Hop(WayKind.Warp), Hop(WayKind.Psiphon, "DE"))
        assertEquals(hops, Hop.list(Hop.text(hops)))
        assertEquals(emptyList<Hop>(), Hop.list(null))
        for (r in listOf(Relay.AUTO, Relay.NONE, Relay(WayKind.Opera, location = "EU"), Relay(WayKind.Tor), Relay(server = "a1-b2"))) assertEquals(r, Relay.of(r.text()))
        assertFalse(Relay(server = "a1").auto)
        assertEquals(Relay.AUTO, Relay.of("something@else"))
    }

    @Test
    fun `a relay is only used when the own line doesn't work`() {
        assertEquals(listOf(null, WayKind.Warp, WayKind.VeePN, WayKind.Tor), Ways.relayOrder(WayKind.Opera))
        // The one that worked last goes second; one that just died, last.
        assertEquals(listOf(null, WayKind.Tor, WayKind.Warp, WayKind.VeePN), Ways.relayOrder(WayKind.Opera, last = Ways.Past(WayKind.Tor)))
        assertNull(Ways.relayOrder(WayKind.Opera, dead = Ways.Past(null)).last())
        // Never the user's monthly Firefox VPN data, nor a volunteer's server, unless chosen.
        for (kind in WayKind.entries) assertTrue(Ways.relayOrder(kind).none { it == WayKind.Firefox || it == WayKind.VpnGate || it == kind })
        // Lantern goes inside any TCP way chosen as its relay, but never moves to one by itself, nor is a relay of its own accord.
        assertEquals(listOf(null), Ways.relayOrder(WayKind.Lantern))
        assertTrue(WayKind.Lantern in Ways.STRAIGHT_UNLESS_CHOSEN)
        for (kind in WayKind.entries) assertTrue(WayKind.Lantern !in Ways.relayOrder(kind))
        for (k in listOf(WayKind.Warp, WayKind.Opera, WayKind.VeePN, WayKind.Tor, WayKind.Psiphon, WayKind.Firefox)) assertTrue(Ways.canNest(k, WayKind.Lantern))
        assertFalse(Ways.canNest(WayKind.Lantern, WayKind.Lantern))
        assertTrue(Ways.canNest(WayKind.Lantern, WayKind.Opera))
        // Proton VPN is WireGuard: its own line first, then WARP, which carries UDP; never picked as a relay by itself.
        assertEquals(listOf(null, WayKind.Warp), Ways.relayOrder(WayKind.Proton))
        assertEquals(listOf(null, WayKind.Warp), Ways.relayOrder(WayKind.Proton, last = Ways.Past(WayKind.Warp)))
        for (kind in WayKind.entries) assertTrue(WayKind.Proton !in Ways.relayOrder(kind))
        assertTrue(Ways.canNest(WayKind.Warp, WayKind.Proton))
        assertTrue(Ways.canNest(WayKind.Firefox, WayKind.Proton))
        // Only ways that carry UDP: never inside the TCP-only ones.
        for (k in listOf(WayKind.Psiphon, WayKind.Opera, WayKind.VeePN, WayKind.OneVPN, WayKind.Tor, WayKind.Lantern, WayKind.VpnGate)) assertFalse(Ways.canNest(k, WayKind.Proton))
    }

    @Test
    fun `the full test tries each alone, then the good combinations`() {
        val all = Ways.toTest(WayKind.entries)
        assertEquals(WayKind.entries.size, all.count { it.size == 1 })
        assertEquals(Ways.PRESETS.toSet(), all.filter { it.size == 2 }.take(Ways.PRESETS.size).map { it[0].kind to it[1].kind }.toSet())
        assertTrue(all.none { it.size == 2 && (it[0].kind == it[1].kind || it[0].kind == WayKind.VpnGate) })
        // Lantern alone and inside WARP only: each try spends its daily allowance.
        assertEquals(listOf(listOf(Hop(WayKind.Warp), Hop(WayKind.Lantern))), all.filter { it.size == 2 && WayKind.Lantern in it.map { h -> h.kind } })
        // Proton VPN only inside a way that carries its UDP, never around another.
        assertTrue(all.filter { it.size == 2 && WayKind.Proton in it.map { h -> h.kind } }.all { it[1].kind == WayKind.Proton && it[0].kind in Ways.CARRIES_UDP })
        assertEquals(all.size, all.toSet().size)
    }

    @Test
    fun `every way can be picked in the advanced connection, the other part changing to fit`() {
        val chain = listOf(Hop(WayKind.Opera, "EU"), Hop(WayKind.Warp))
        // Proton VPN as the tunnel inside a TCP-only relay: the relay becomes WARP.
        assertEquals(listOf(Hop(WayKind.Warp), Hop(WayKind.Proton)), Ways.pickInChain(chain, 1, WayKind.Proton))
        // Lantern fits inside any TCP relay: the relay stays.
        assertEquals(listOf(Hop(WayKind.Opera, "EU"), Hop(WayKind.Lantern)), Ways.pickInChain(chain, 1, WayKind.Lantern))
        // Opera as the relay around Proton VPN: the tunnel becomes WARP.
        assertEquals(listOf(Hop(WayKind.Opera), Hop(WayKind.Warp)), Ways.pickInChain(listOf(Hop(WayKind.Warp), Hop(WayKind.Proton)), 0, WayKind.Opera))
        // Lantern as the relay: fine around WARP.
        assertEquals(listOf(Hop(WayKind.Lantern), Hop(WayKind.Warp)), Ways.pickInChain(chain, 0, WayKind.Lantern))
        // The same network as the other part: the two change places.
        assertEquals(listOf(Hop(WayKind.Warp), Hop(WayKind.Opera, "EU")), Ways.pickInChain(chain, 1, WayKind.Opera))
        // Whatever is picked, the result always nests.
        for (k in WayKind.entries) for (i in 0..1) Ways.pickInChain(chain, i, k).let { assertTrue("$k at $i: $it", Ways.canNest(it[0].kind, it[1].kind)) }
    }

    private fun ok(mbps: Double, ping: Int, vararg kinds: WayKind) = WayTry(kinds.map { Hop(it) }, WayTry.State.Ok, pingMs = ping, jitterMs = 10, mbps = mbps, sites = listOf(SiteCheck("YouTube", SiteCheck.State.Ok)))
    private fun failed(vararg kinds: WayKind) = WayTry(kinds.map { Hop(it) }, WayTry.State.Fail)

    @Test
    fun `the verdict says what works, alone or only inside another, and what doesn't`() {
        val test = WayTest(false, 1, listOf(ok(20.0, 100, WayKind.Warp), failed(WayKind.Opera), failed(WayKind.Tor), ok(8.0, 200, WayKind.Warp, WayKind.Opera), failed(WayKind.Warp, WayKind.Tor)), best = 0)
        val v = test.verdict
        assertEquals(listOf(WayKind.Warp, WayKind.Opera), v.tunnels.map { it.kind })
        assertEquals(listOf(false, true), v.tunnels.map { it.nested })
        assertEquals(listOf(WayKind.Warp), v.relays.map { it.kind })
        assertEquals(listOf(WayKind.Tor), v.failed)
        assertFalse(v.noRelayNeeded)
        assertTrue(WayTest(false, 1, listOf(ok(20.0, 100, WayKind.Warp))).verdict.noRelayNeeded)
        assertEquals(0, WayTest.bestOf(test.tries))
        assertEquals(-1, WayTest.bestOf(listOf(failed(WayKind.Opera))))
    }

    @Test
    fun `a way that loses requests or opens fewer sites is worth less`() {
        val good = ok(20.0, 100, WayKind.Warp)
        assertTrue(good.copy(probes = 10, lost = 3).score < good.score)
        assertTrue(good.copy(sites = listOf(SiteCheck("YouTube", SiteCheck.State.Dead))).score == 0.0)
        assertTrue(good.copy(udp = true).score > good.score)
        assertEquals(0.0, good.copy(state = WayTry.State.Cut).score, 0.0)
    }

    @Test
    fun `the last test is kept as it was`() {
        val test = WayTest(false, 5, listOf(ok(20.5, 100, WayKind.Warp).copy(exit = "DE", udp = true, probes = 9, lost = 1), failed(WayKind.Opera)), 9, WayTest.Step.Confirm, 0, true)
        assertEquals(test, WayTest.fromJson(test.toJson().toString()))
        assertNull(WayTest.fromJson("{"))
    }

    @Test
    fun `each network remembers its own way, and the oldest is forgotten`() {
        var text: String? = null
        for (i in 1..14) text = Warp.KnownWays.with(text, "net$i", Warp.Way(Warp.Method.H2_HIDDEN, "162.159.198.4:443", i % 2))
        val all = Warp.KnownWays.read(text)
        assertEquals(12, all.size)
        assertNull(all["net1"])
        assertEquals(Warp.Way(Warp.Method.H2_HIDDEN, "162.159.198.4:443", 0), all["net14"])
        assertNull(Warp.KnownWays.read(Warp.KnownWays.with(text, "net14", null))["net14"])
        assertTrue(Warp.KnownWays.read("nonsense").isEmpty())
    }

    @Test
    fun `each tunnel gets a gateway of its own`() {
        assertEquals(292, Warp.GATEWAYS.toSet().size)
        val used = HashMap<String, Long>()
        val taken = (1..292).map { Warp.takeGateway(1_000, used) }
        assertEquals(292, taken.toSet().size)
        assertTrue(taken.all { Warp.isGateway(it) })
        // All resting: one is used again rather than none.
        assertNotNull(Warp.takeGateway(2_000, used))
    }

    @Test
    fun `a tunnel inside another and Psiphon alone get their arguments`() {
        val inside = Warp.args(Warp.Method.H2, 1, "c", null, "162.159.198.4:443", through = 9, fresh = true)
        assertEquals("socks5://127.0.0.1:9", inside[inside.indexOf("--upstream") + 1])
        assertFalse("--quick-reconnect" in inside)
        val psiphon = Warp.psiphonArgs(5, "bin", "data", "DE", 9)
        assertTrue("--psiphon-only" in psiphon && "DE" in psiphon && "socks5://127.0.0.1:9" in psiphon)
        assertFalse("--upstream" in Warp.psiphonArgs(5, "bin", "data", "", null))
    }

    @Test
    fun `Tor's settings take bridges, a country and an outer tunnel`() {
        val line = "obfs4 192.0.2.1:443 0123456789ABCDEF0123456789ABCDEF01234567 cert=abc iat-mode=0"
        assertEquals(listOf(line), Tor.bridgeLines("Bridge $line\nnot a bridge\n$line"))
        val with = Tor.torrc(9050, "d", "g", "DE", null, listOf(line), "lyrebird", 7)
        assertTrue(with, "UseBridges 1" in with && "{de}" in with.lowercase() && line in with)
        val inside = Tor.torrc(9050, "d", null, "", 1080, emptyList(), "lyrebird", 7)
        assertTrue(inside, "127.0.0.1:1080" in inside && "UseBridges" !in inside)
    }

    @Test
    fun `Auto puts what connected on this network first and what lately didn't last`() {
        val now = 1_000_000_000_000L
        val h = 3_600_000L
        assertEquals(Ways.autoOrder(null), Ways.autoOrderOn(emptyMap(), now))
        val order = Ways.autoOrderOn(mapOf(WayKind.Psiphon to Ways.Seen(ok = now - h), WayKind.Lantern to Ways.Seen(ok = now - 2 * h), WayKind.Warp to Ways.Seen(fail = now - h)), now)
        assertEquals(listOf(WayKind.Psiphon, WayKind.Lantern), order.take(2))
        assertEquals(WayKind.Warp, order.last())
        // Newer failures (twice in a row) outweigh an older success; a success weeks old counts for nothing.
        assertEquals(WayKind.Warp, Ways.autoOrderOn(mapOf(WayKind.Warp to Ways.Seen(ok = now - 5 * h, fail = now - h, n = 2)), now).last())
        assertEquals(Ways.autoOrder(null), Ways.autoOrderOn(mapOf(WayKind.Tor to Ways.Seen(ok = now - 20 * 24 * h)), now))
    }

    @Test
    fun `One failure doesn't undo what Auto learned on a network, two in a row do`() {
        val now = 1_000_000_000_000L
        val h = 3_600_000L
        // Psiphon connected, then failed once: after Opera (which hasn't failed) but before the ways never seen here.
        val once = Ways.autoOrderOn(mapOf(WayKind.Psiphon to Ways.Seen(ok = now - 5 * h, fail = now - h, n = 1), WayKind.Opera to Ways.Seen(ok = now - 2 * h)), now)
        assertEquals(listOf(WayKind.Opera, WayKind.Psiphon), once.take(2))
        // Twice in a row: last.
        assertEquals(WayKind.Psiphon, Ways.autoOrderOn(mapOf(WayKind.Psiphon to Ways.Seen(ok = now - 5 * h, fail = now - h, n = 2)), now).last())
        // The ways not seen here start with the one that connected last anywhere.
        assertEquals(WayKind.Tor, Ways.autoOrderOn(mapOf(WayKind.Warp to Ways.Seen(fail = now - h)), now, WayKind.Tor).first())
    }

    @Test
    fun `A relay that carried a way on this network goes first there, before the own line`() {
        assertEquals(listOf(WayKind.Opera, null), Ways.relayOrder(WayKind.Psiphon, Ways.Past(WayKind.Opera), null, Ways.Past(WayKind.Opera)).take(2))
        // Without a record here, the own line still goes first.
        assertEquals(null, Ways.relayOrder(WayKind.Psiphon, Ways.Past(WayKind.Opera)).first())
        // One that just died waits for the end, even when it worked here.
        assertEquals(WayKind.Opera, Ways.relayOrder(WayKind.Psiphon, Ways.Past(WayKind.Opera), Ways.Past(WayKind.Opera), Ways.Past(WayKind.Opera)).last())
    }
}
