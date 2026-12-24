package io.github.m4hdisa.bridge

import org.json.JSONArray
import org.json.JSONObject

/**
 * The free ways in that Bridge can open, alone or one inside another, as on Windows
 * (src/shared/ways.ts). The names are the networks' own, the same in every language. None of them
 * is made, sponsored or endorsed by the companies and projects behind those networks.
 * `id` is a network's name in settings and for libfree.so.
 */
enum class WayKind(val label: String, val id: String) {
    Warp("WARP", "warp"),
    Firefox("Firefox VPN", "firefox"),
    Psiphon("Psiphon", "psiphon"),
    Opera("Opera", "opera"),
    VeePN("VeePN", "veepn"),
    OneVPN("1VPN", "onevpn"),
    VpnGate("VPN Gate", "vpngate"),
    Lantern("Lantern", "lantern"),
    Proton("Proton VPN", "proton"),
    Tor("Tor", "tor"),
    ;

    companion object {
        fun of(id: String?): WayKind? = entries.firstOrNull { it.id == id }
    }
}

/** One tunnel. `location` is a country code (for Opera and VeePN, their own location code); empty lets the network pick. */
data class Hop(val kind: WayKind, val location: String = "") {
    fun toJson(): JSONObject = JSONObject().put("kind", kind.id).put("location", location)

    companion object {
        fun fromJson(o: JSONObject): Hop? = WayKind.of(o.optString("kind"))?.let { Hop(it, o.optString("location")) }

        fun list(text: String?): List<Hop> = runCatching {
            val a = JSONArray(text)
            (0 until a.length()).mapNotNull { fromJson(a.getJSONObject(it)) }
        }.getOrDefault(emptyList())

        fun text(hops: List<Hop>): String = JSONArray(hops.map { it.toJson() }).toString()
    }
}

/**
 * What carries a way to its network: Bridge picks one when it is needed, the phone's own line only,
 * a free way the user chose, or one of the user's own servers (`server`, its id; see OwnRelay).
 */
data class Relay(val kind: WayKind? = null, val none: Boolean = false, val location: String = "", val server: String? = null) {
    val auto get() = kind == null && !none && server == null

    fun text(): String = if (none) "none" else server?.let { "server:$it" } ?: kind?.let { "${it.id}@$location" } ?: "auto"

    companion object {
        val AUTO = Relay()
        val NONE = Relay(none = true)

        fun of(text: String?): Relay = when {
            text == null || text == "auto" -> AUTO
            text == "none" -> NONE
            text.startsWith("server:") -> Relay(server = text.removePrefix("server:"))
            else -> WayKind.of(text.substringBefore('@'))?.let { Relay(it, location = text.substringAfter('@', "")) } ?: AUTO
        }
    }
}

object Ways {
    private const val PREFIX = "way:"

    /** What Store.selected holds for the advanced connection, one tunnel inside another. */
    const val CHAIN = "way:chain"

    /** Free, automatic: Bridge tries the free ways in turn and keeps the first that connects (see Tunnels.auto). */
    const val AUTO_FREE = "way:auto"

    /**
     * The order Auto tries the free ways in, the one that worked last time first. Never Firefox VPN, which
     * spends the user's monthly data with Mozilla; Proton VPN only with the user's own account, last.
     */
    private val AUTO_ORDER = listOf(WayKind.Warp, WayKind.Psiphon, WayKind.Opera, WayKind.VeePN, WayKind.OneVPN, WayKind.Lantern, WayKind.VpnGate, WayKind.Tor, WayKind.Proton)

    fun autoOrder(last: WayKind?): List<WayKind> = listOfNotNull(last?.takeIf { it in AUTO_ORDER }) + AUTO_ORDER.filter { it != last }

    /** What Auto saw of one free way on one network: when it last connected, when it last didn't (ms, 0 never), and how many times it didn't since it last did. */
    data class Seen(val ok: Long = 0, val fail: Long = 0, val n: Int = if (fail > ok) 1 else 0)

    /** A way that connected on a network goes first there for this long. */
    const val AUTO_OK_REMEMBER_MS = 14L * 24 * 3600_000
    /** A way that lately didn't connect waits at the end on that network for this long (one that connected there before: after failing twice in a row). */
    const val AUTO_FAIL_REMEMBER_MS = 6L * 3600_000

    /**
     * The order Auto tries the free ways in on one network, as autoOrderOn in the Windows app:
     * 1. the ones that connected there and haven't failed since, the latest first;
     * 2. the ones that connected there but failed once since (one bad moment doesn't undo what was learned);
     * 3. the ones not seen there, the one that connected last anywhere first;
     * 4. last, the ones that lately didn't connect there (one that had connected: twice in a row).
     */
    fun autoOrderOn(seen: Map<WayKind, Seen>, now: Long = System.currentTimeMillis(), last: WayKind? = null): List<WayKind> {
        fun rank(k: WayKind): Int {
            val s = seen[k] ?: return 2
            val okRecent = s.ok > 0 && now - s.ok < AUTO_OK_REMEMBER_MS
            val failAfter = s.fail > s.ok
            val failRecent = failAfter && now - s.fail < AUTO_FAIL_REMEMBER_MS
            return when {
                okRecent && !failAfter -> 0
                okRecent && !(failRecent && s.n >= 2) -> 1
                failRecent -> 3
                else -> 2
            }
        }
        return autoOrder(last).withIndex().sortedWith(
            compareBy<IndexedValue<WayKind>> { rank(it.value) }
                .thenByDescending { if (rank(it.value) < 2) seen[it.value]?.ok ?: 0L else 0L }
                .thenBy { it.index },
        ).map { it.value }
    }

    /** The networks with a row of their own on the Servers page, besides Free WARP and Firefox VPN. */
    val FREE = listOf(WayKind.Psiphon, WayKind.Lantern, WayKind.Proton, WayKind.Opera, WayKind.VeePN, WayKind.OneVPN, WayKind.VpnGate, WayKind.Tor)

    /**
     * Ways that need UDP on the way to their servers: Proton VPN is WireGuard. They only go inside the
     * ways in CARRIES_UDP (and the user's own servers); Psiphon, Opera, VeePN, 1VPN, Tor and Lantern carry TCP only.
     */
    val NEEDS_UDP = setOf(WayKind.Proton)

    /**
     * Ways whose automatic relay is the phone's own line: they go through a relay only when one is chosen.
     * Firefox VPN, whose single program can't race relays; Lantern, which runs one at a time, spends its
     * daily allowance on each try, and without a relay runs exactly as before relays came to it.
     */
    val STRAIGHT_UNLESS_CHOSEN = setOf(WayKind.Firefox, WayKind.Lantern)
    val CARRIES_UDP = setOf(WayKind.Warp, WayKind.Firefox)

    /** What Store.selected holds for a way. */
    fun idOf(kind: WayKind): String = when (kind) {
        WayKind.Warp -> Warp.ID
        WayKind.Firefox -> Fox.ID
        else -> PREFIX + kind.id
    }

    fun kindOf(selected: String): WayKind? = when {
        Warp.isWarp(selected) -> WayKind.Warp
        Fox.isFox(selected) -> WayKind.Firefox
        else -> WayKind.of(selected.removePrefix(PREFIX)).takeIf { selected.startsWith(PREFIX) }
    }

    /** Whether this choice is one of the free ways, or the advanced connection, and not a server of the user's own. */
    fun isWay(selected: String): Boolean = selected == CHAIN || selected == AUTO_FREE || kindOf(selected) != null

    /**
     * Whether `inner` can run inside `outer`. A network inside itself adds nothing (one Lantern, or one
     * Proton VPN, runs at a time), and the ways in NEEDS_UDP only go inside one that carries UDP.
     */
    fun canNest(outer: WayKind, inner: WayKind): Boolean = outer != inner && (inner !in NEEDS_UDP || outer in CARRIES_UDP)

    /** What takes the other part of the advanced connection when the one picked doesn't fit with it, in this order. */
    private val FITS_FIRST = listOf(WayKind.Warp, WayKind.Opera, WayKind.VeePN, WayKind.Tor, WayKind.Psiphon, WayKind.OneVPN, WayKind.Firefox)

    /**
     * The advanced connection after `kind` is picked for part `index` (0 the relay, 1 the tunnel) of
     * `chain`. Every way can be picked: the same network as the other part makes the two change places,
     * and one that can't go with the other part (Proton VPN inside a TCP-only relay) changes that part
     * to one that fits, WARP first.
     */
    fun pickInChain(chain: List<Hop>, index: Int, kind: WayKind): List<Hop> {
        val here = chain[index]
        val other = chain[1 - index]
        var (mine, its) = if (other.kind == kind) other to here else (if (here.kind == kind) here else Hop(kind)) to other
        val fits = { m: WayKind, o: WayKind -> if (index == 0) canNest(m, o) else canNest(o, m) }
        if (!fits(mine.kind, its.kind)) FITS_FIRST.firstOrNull { it != mine.kind && fits(mine.kind, it) }?.let { its = Hop(it) }
        return if (index == 0) listOf(mine, its) else listOf(its, mine)
    }

    /** Tunnels worth trying first, outer then inner; the reasons are in strings.xml (way_why_*). */
    val PRESETS = listOf(
        WayKind.Warp to WayKind.Opera,
        WayKind.Opera to WayKind.Warp,
        WayKind.Firefox to WayKind.Warp,
        WayKind.Warp to WayKind.Psiphon,
        WayKind.Tor to WayKind.Warp,
        WayKind.Warp to WayKind.Tor,
    )

    /** What Lantern's free servers offered from Iran on 2026-12-18, shown until it gives its own list. */
    val LANTERN_COUNTRIES = listOf("DE", "NL", "SE")

    /** The places each network offers; VeePN's, VPN Gate's and Lantern's come from the network (FreeWays.places) and Firefox VPN's from its core. */
    val TOR_COUNTRIES = listOf("DE", "NL", "US", "FR", "SE", "CH", "AT", "GB", "PL", "RO", "FI", "CA")
    val OPERA_REGIONS = listOf("EU", "AM", "AS")

    /**
     * The relays Bridge may pick by itself, in this order; null is the phone's own line. Never Firefox
     * VPN, which spends the user's monthly data, nor VPN Gate, whose servers belong to volunteers
     * who may log who connects: those only when chosen.
     */
    private val RELAYS = listOf(null, WayKind.Warp, WayKind.Opera, WayKind.VeePN, WayKind.Tor)

    /** What went before: `kind` null is the phone's own line. */
    data class Past(val kind: WayKind?)

    /**
     * The order to try relays in. A way picked by itself goes by itself: the own line always has the
     * first go, then the relay that worked last. Only one that just died, also the own line, waits for the end.
     * `here`: what connected this way on this network last time; it goes first, even before the own line, since
     * the own line lost to it then (a way that needed a relay here would otherwise go straight first each time).
     */
    fun relayOrder(inner: WayKind, last: Past? = null, dead: Past? = null, here: Past? = null): List<WayKind?> = RELAYS.filter { it != inner && (it == null || canNest(it, inner) && inner != WayKind.Lantern) }.sortedBy { r ->
        when {
            dead != null && r == dead.kind -> 3
            here != null && r == here.kind -> -1
            r == null -> 0
            last != null && r == last.kind -> 1
            else -> 2
        }
    }

    /** VPN Gate is only tried alone and inside the fast ways that carry it best. */
    private val CARRIES_GATE = setOf(WayKind.Warp, WayKind.Firefox, WayKind.Opera, WayKind.VeePN, WayKind.OneVPN)

    /**
     * What the full test tries: each free way alone, then each inside each other, the ones worth trying
     * first in front. Lantern only alone and inside WARP: each try spends its daily allowance. Proton VPN
     * only inside the ways that carry its UDP, never around another (its free plan is slow).
     */
    fun toTest(kinds: List<WayKind>): List<List<Hop>> {
        fun fits(outer: WayKind, inner: WayKind) = canNest(outer, inner) && outer != WayKind.VpnGate && outer != WayKind.Lantern && outer !in NEEDS_UDP &&
            (inner != WayKind.VpnGate || outer in CARRIES_GATE) && (inner != WayKind.Lantern || outer == WayKind.Warp)
        val pairs = kinds.flatMap { o -> kinds.filter { fits(o, it) }.map { o to it } }.sortedBy { if (it in PRESETS) 0 else 1 }
        return kinds.map { listOf(Hop(it)) } + pairs.map { (o, i) -> listOf(Hop(o), Hop(i)) }
    }
}

/** A site the full test opens. Refused: it answered, but doesn't serve this exit. Dead: nothing came back. */
data class SiteCheck(val name: String, val state: State) {
    enum class State { Ok, Refused, Dead }
}

/** One way the full test tried. */
data class WayTry(
    val hops: List<Hop>,
    val state: State = State.Waiting,
    /** How long it took to open. */
    val readyMs: Long? = null,
    /** A request's time through it (the middle of several), and how much that varies. */
    val pingMs: Int? = null,
    val jitterMs: Int? = null,
    val mbps: Double? = null,
    /** The country it leaves from. */
    val exit: String? = null,
    val sites: List<SiteCheck> = emptyList(),
    /** Calls and games: whether UDP passes. */
    val udp: Boolean = false,
    /** Its speed wasn't measured: even a fast line couldn't have made it one of the best. */
    val slower: Boolean = false,
    /** Requests over the time it was watched, and how many got no answer. */
    val probes: Int = 0,
    val lost: Int = 0,
) {
    /** Cut: it carried traffic, then stopped while it was watched. Skipped: enough good ways were found before its turn. */
    enum class State { Waiting, Connecting, Measuring, Holding, Ok, Cut, Fail, Skipped }

    val alone get() = hops.size == 1

    /**
     * How good a way is for everyday use, as on Windows (wayScore): its speed, less the longer each
     * request takes (above 50 Mbps more speed hardly shows), less for every site that didn't open
     * and every request that got lost, and a little more when calls and games pass too.
     */
    val score: Double get() {
        if (state != State.Ok || pingMs == null) return 0.0
        val speed = (mbps ?: 0.2).coerceAtMost(50.0)
        val open = if (sites.isEmpty()) 1.0 else sites.sumOf { if (it.state == SiteCheck.State.Ok) 1.0 else if (it.state == SiteCheck.State.Refused) 0.3 else 0.0 } / sites.size
        val kept = if (probes > 0) 1 - lost.toDouble() / probes else 1.0
        return speed / (1 + (pingMs + (jitterMs ?: 0)) / 400.0) * open * kept * kept * kept * (if (udp) 1.2 else 1.0)
    }

    fun toJson(): JSONObject = JSONObject().put("hops", JSONArray(hops.map { it.toJson() })).put("state", state.name).put("udp", udp).put("slower", slower).put("probes", probes).put("lost", lost).also { o ->
        readyMs?.let { o.put("ready", it) }
        pingMs?.let { o.put("ping", it) }
        jitterMs?.let { o.put("jitter", it) }
        mbps?.let { o.put("mbps", it) }
        exit?.let { o.put("exit", it) }
        o.put("sites", JSONArray(sites.map { JSONObject().put("name", it.name).put("state", it.state.name) }))
    }

    companion object {
        fun fromJson(o: JSONObject): WayTry {
            val sites = o.optJSONArray("sites") ?: JSONArray()
            return WayTry(
                Hop.list(o.optString("hops")),
                State.valueOf(o.getString("state")),
                if (o.has("ready")) o.getLong("ready") else null,
                if (o.has("ping")) o.getInt("ping") else null,
                if (o.has("jitter")) o.getInt("jitter") else null,
                if (o.has("mbps")) o.getDouble("mbps") else null,
                o.optString("exit").ifEmpty { null },
                (0 until sites.length()).map { i -> sites.getJSONObject(i).let { SiteCheck(it.getString("name"), SiteCheck.State.valueOf(it.getString("state"))) } },
                o.optBoolean("udp"),
                o.optBoolean("slower"),
                o.optInt("probes"),
                o.optInt("lost"),
            )
        }
    }
}

/** A run of the full test, and what it found. */
data class WayTest(val running: Boolean, val startedAt: Long, val tries: List<WayTry>, val finishedAt: Long = 0, val step: Step = Step.Open, val best: Int = -1, val confirmed: Boolean = false, val stopped: Boolean = false) {
    /** What it does now: opens the ways, watches the best few, or opens the winner once more. */
    enum class Step { Open, Hold, Confirm }

    fun tryOf(kind: WayKind): WayTry? = tries.firstOrNull { it.alone && it.hops[0].kind == kind }

    /** One network in the "On your internet" verdict. Nested: it only worked inside another. */
    data class Fit(val kind: WayKind, val mbps: Double?, val nested: Boolean, val score: Double)

    /** What the test showed about this internet: the tunnels that got through, the relays that carried one, and what got nowhere. As on Windows (fits). */
    class Verdict(val tunnels: List<Fit>, val relays: List<Fit>, val failed: List<WayKind>) {
        val noRelayNeeded get() = relays.isEmpty() && tunnels.any { !it.nested }
    }

    val verdict: Verdict get() {
        val worked = tries.filter { it.state == WayTry.State.Ok }
        fun fits(list: List<Pair<WayKind, WayTry>>) = list.groupBy({ it.first }, { it.second }).map { (kind, ways) ->
            val top = ways.maxBy { it.score }
            Fit(kind, top.mbps, ways.none { it.alone }, top.score)
        }.sortedByDescending { it.score }
        val tunnels = fits(worked.map { it.hops.last().kind to it })
        val relays = fits(worked.filter { !it.alone }.map { it.hops[0].kind to it })
        val failed = tries.filter { it.state == WayTry.State.Fail || it.state == WayTry.State.Cut }.map { it.hops.last().kind }.distinct()
            .filter { k -> tunnels.none { it.kind == k } && relays.none { it.kind == k } }
        return Verdict(tunnels, relays, failed)
    }

    fun toJson(): JSONObject = JSONObject().put("at", startedAt).put("end", finishedAt).put("best", best).put("confirmed", confirmed).put("stopped", stopped).put("tries", JSONArray(tries.map { it.toJson() }))

    companion object {
        /** The index of the best way that held, or -1. */
        fun bestOf(tries: List<WayTry>): Int = tries.indices.filter { tries[it].score > 0 }.maxByOrNull { tries[it].score } ?: -1

        fun fromJson(text: String): WayTest? = runCatching {
            val o = JSONObject(text)
            val a = o.getJSONArray("tries")
            WayTest(false, o.getLong("at"), (0 until a.length()).map { WayTry.fromJson(a.getJSONObject(it)) }, o.optLong("end"), Step.Confirm, o.optInt("best", -1), o.optBoolean("confirmed"), o.optBoolean("stopped"))
        }.getOrNull()
    }
}
