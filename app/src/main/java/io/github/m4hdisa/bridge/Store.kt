package io.github.m4hdisa.bridge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * A server the user added, by hand or from a subscription. Only the link is kept; it is parsed
 * when needed. `exit` is the country traffic left from when Bridge was connected through it.
 */
data class Server(
    val id: String,
    val name: String,
    val link: String,
    val subscription: String? = null,
    val delay: Int? = null,
    val exit: String? = null,
) {
    /** Where it is: the country seen when connected, or a guess from its name. */
    val country: String? get() = exit ?: Regions.guess(name)

    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("link", link).also { o ->
        subscription?.let { o.put("subscription", it) }
        delay?.let { o.put("delay", it) }
        exit?.let { o.put("exit", it) }
    }

    companion object {
        fun fromJson(o: JSONObject) = Server(
            o.getString("id"),
            o.optString("name"),
            o.getString("link"),
            o.optString("subscription").ifEmpty { null },
            if (o.has("delay")) o.getInt("delay") else null,
            o.optString("exit").ifEmpty { null },
        )

        fun fromLink(link: String, subscription: String? = null, name: String? = null) =
            Server(UUID.randomUUID().toString(), name ?: ShareLink.nameOf(link), link.trim(), subscription)
    }
}

/**
 * A subscription URL. `public` marks the free public configs, which Auto uses only when there is
 * nothing else. `usage` is the traffic and end date the panel reported, if it did.
 */
data class Subscription(val id: String, val url: String, val name: String, val public: Boolean = false, val updatedAt: Long = 0, val usage: Usage? = null) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("url", url).put("name", name).put("public", public).put("updatedAt", updatedAt).also { o ->
        usage?.let { o.put("used", it.used).put("total", it.total).put("expire", it.expire).put("remaining", it.remaining) }
    }

    companion object {
        fun fromJson(o: JSONObject) = Subscription(
            o.getString("id"),
            o.getString("url"),
            o.optString("name"),
            o.optBoolean("public"),
            o.optLong("updatedAt"),
            if (o.has("used") || o.has("total") || o.has("expire")) Usage(o.optLong("used"), o.optLong("total"), o.optLong("expire"), o.optLong("remaining")) else null,
        )
    }
}

/** A measured delay that failed. */
const val DELAY_FAILED = -1

/** The choice that lets sing-box pick the fastest working server. */
const val AUTO = "auto"

/** Everything the user set. Stays on the phone; apps may not back it up (allowBackup is off). */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("bridge", Context.MODE_PRIVATE)

    companion object {
        /** A config's own relay that says "no relay", even when the other configs go through a free way (see serverRelays). */
        const val STRAIGHT = "straight"
    }

    init {
        migrate()
    }

    @get:Synchronized @set:Synchronized
    var servers: List<Server>
        get() = readArray("servers").map { Server.fromJson(it) }
        set(value) = prefs.edit().putString("servers", JSONArray(value.map { it.toJson() }).toString()).apply()

    @get:Synchronized @set:Synchronized
    var subscriptions: List<Subscription>
        get() = readArray("subscriptions").map { Subscription.fromJson(it) }
        set(value) = prefs.edit().putString("subscriptions", JSONArray(value.map { it.toJson() }).toString()).apply()

    /** A server id, or AUTO. */
    var selected: String
        get() = prefs.getString("selected", AUTO) ?: AUTO
        set(value) = prefs.edit().putString("selected", value).apply()

    /** On: only the chosen apps use the VPN. Off: every app does. */
    var perApp: Boolean
        get() = prefs.getBoolean("perApp", false)
        set(value) = prefs.edit().putBoolean("perApp", value).apply()

    var apps: Set<String>
        get() = prefs.getStringSet("apps", emptySet()) ?: emptySet()
        set(value) = prefs.edit().putStringSet("apps", value).apply()

    /** Iranian sites and addresses skip the VPN, as on Windows. */
    var bypassIran: Boolean
        get() = prefs.getBoolean("bypassIran", true)
        set(value) = prefs.edit().putBoolean("bypassIran", value).apply()

    var bypassRussia: Boolean
        get() = prefs.getBoolean("bypassRussia", false)
        set(value) = prefs.edit().putBoolean("bypassRussia", value).apply()

    var bypassChina: Boolean
        get() = prefs.getBoolean("bypassChina", false)
        set(value) = prefs.edit().putBoolean("bypassChina", value).apply()

    /**
     * Instant made-up DNS answers (see BoxConfig); off: real answers over DNS-over-HTTPS. Off by
     * default: Android and apps such as Instagram keep made-up answers after a reconnect, and
     * those only work while sing-box still knows what they stand for.
     */
    var fakeIp: Boolean
        get() = prefs.getBoolean("fakeIp2", false)
        set(value) = prefs.edit().putBoolean("fakeIp2", value).apply()

    /** Firefox VPN's country code, or empty for the one Mozilla recommends. */
    var foxLocation: String
        get() = prefs.getString("foxLocation", "") ?: ""
        set(value) = prefs.edit().putString("foxLocation", value).apply()

    /** Free WARP's location (Warp.FASTEST, Warp.IRAN, Warp.ANY or a country Psiphon leaves from). */
    var warpLocation: String
        get() = Warp.location(prefs.getString("warpLocation", null))
        set(value) = prefs.edit().putString("warpLocation", value).apply()

    /** Where each free way leaves from (a Hop's location); Free WARP's and Firefox VPN's are their own settings. */
    fun placeOf(kind: WayKind): String = when (kind) {
        WayKind.Warp -> ""
        WayKind.Firefox -> foxLocation
        else -> prefs.getString("place.${kind.id}", "") ?: ""
    }

    fun setPlace(kind: WayKind, location: String) = when (kind) {
        WayKind.Warp -> warpLocation = location
        WayKind.Firefox -> foxLocation = location
        else -> prefs.edit().putString("place.${kind.id}", location).apply()
    }

    /** What carries each way to its network. Lantern only ever uses the phone's own line. */
    fun relayOf(kind: WayKind): Relay = Relay.of(prefs.getString("relay.${kind.id}", null))

    fun setRelay(kind: WayKind, relay: Relay) = prefs.edit().putString("relay.${kind.id}", relay.text()).apply()

    /** The advanced connection's tunnels, outer first. */
    var chain: List<Hop>
        get() = Hop.list(prefs.getString("chain", null)).takeIf { it.size == 2 } ?: listOf(Hop(WayKind.Warp), Hop(WayKind.Opera))
        set(value) = prefs.edit().putString("chain", Hop.text(value)).apply()

    /** What Auto saw on each network (by NetworkCode, which says nothing about the network itself). */
    fun autoSeen(network: String): Map<WayKind, Ways.Seen> {
        val all = runCatching { org.json.JSONObject(prefs.getString("autoNetworks", null) ?: "{}") }.getOrNull() ?: return emptyMap()
        val one = all.optJSONObject(network) ?: return emptyMap()
        return one.keys().asSequence().mapNotNull { id -> WayKind.of(id)?.let { k -> one.optJSONObject(id)?.let { k to Ways.Seen(it.optLong("ok"), it.optLong("fail"), it.optInt("n", if (it.optLong("fail") > it.optLong("ok")) 1 else 0)) } } }.toMap()
    }

    /** Notes on this network that `kind` connected or didn't; only the 20 networks seen most lately are kept. */
    fun noteAuto(network: String, kind: WayKind, ok: Boolean) {
        val all = runCatching { org.json.JSONObject(prefs.getString("autoNetworks", null) ?: "{}") }.getOrNull() ?: org.json.JSONObject()
        val one = all.optJSONObject(network) ?: org.json.JSONObject()
        val seen = one.optJSONObject(kind.id) ?: org.json.JSONObject()
        seen.put(if (ok) "ok" else "fail", System.currentTimeMillis())
        // How many times in a row it didn't connect since it last did.
        seen.put("n", if (ok) 0 else seen.optInt("n", if (seen.optLong("fail") > seen.optLong("ok")) 1 else 0) + 1)
        one.put(kind.id, seen)
        all.put(network, one)
        fun newest(net: String): Long = all.optJSONObject(net)?.let { o -> o.keys().asSequence().maxOfOrNull { k -> o.optJSONObject(k)?.let { maxOf(it.optLong("ok"), it.optLong("fail")) } ?: 0L } } ?: 0L
        all.keys().asSequence().toList().sortedByDescending { newest(it) }.drop(20).forEach { all.remove(it) }
        prefs.edit().putString("autoNetworks", all.toString()).apply()
    }

    /** How long the last five connects to each server took (ms), the newest last. */
    fun connectTimes(id: String): List<Long> =
        runCatching { org.json.JSONObject(prefs.getString("connectTimes", null) ?: "{}").optJSONArray(id) }.getOrNull()
            ?.let { a -> List(a.length()) { a.optLong(it) } }.orEmpty()

    fun noteConnectTime(id: String, ms: Long) {
        val all = runCatching { org.json.JSONObject(prefs.getString("connectTimes", null) ?: "{}") }.getOrNull() ?: org.json.JSONObject()
        all.put(id, org.json.JSONArray((connectTimes(id) + ms).takeLast(5)))
        prefs.edit().putString("connectTimes", all.toString()).apply()
    }

    /** The free way Auto connected through last time; it is tried first next time. */
    var lastAuto: WayKind?
        get() = WayKind.of(prefs.getString("lastAuto", null).orEmpty())
        set(value) = prefs.edit().putString("lastAuto", value?.id).apply()

    /**
     * What the user's own configs go through: nothing (null, straight), one of the free ways (Ways.idOf),
     * or Ways.AUTO_FREE. The free way opens first, then the config connects inside it.
     */
    var through: String?
        get() = prefs.getString("through", null)?.takeIf { it == Ways.AUTO_FREE || Ways.kindOf(it) != null }
        set(value) = prefs.edit().putString("through", value).apply()

    /**
     * A config's own relay, which wins over `through` for that config: its id to STRAIGHT, a free way
     * (Ways.idOf or Ways.AUTO_FREE), or another of the user's configs (its id; see OwnRelay).
     * A config with no entry follows `through`.
     */
    var serverRelays: Map<String, String>
        get() = runCatching {
            val o = JSONObject(prefs.getString("serverRelays", null) ?: "{}")
            o.keys().asSequence().associateWith { o.getString(it) }
        }.getOrDefault(emptyMap())
        set(value) = prefs.edit().putString("serverRelays", JSONObject(value).toString()).apply()

    /** What the config `selected` goes through: its own relay when it has one that still makes sense, otherwise `through`. */
    fun throughFor(selected: String): String? {
        val own = serverRelays[selected] ?: return through
        return when {
            own == STRAIGHT -> null
            own == Ways.AUTO_FREE || Ways.kindOf(own) != null -> own
            own != selected && servers.any { it.id == own } -> own
            else -> through
        }
    }

    /** The free ways' part of the Servers page is folded away, for people who only use their own configs. */
    var waysFolded: Boolean
        get() = prefs.getBoolean("waysFolded", false)
        set(value) = prefs.edit().putBoolean("waysFolded", value).apply()

    /** The Dashboard's path shows the relay too and lets it be chosen. */
    var pro: Boolean
        get() = prefs.getBoolean("pro", false)
        set(value) = prefs.edit().putBoolean("pro", value).apply()

    /** The Telegram channel was offered once (see TelegramInvite); it is not offered again. */
    /** The background question shown once after Bridge is installed (or updated to 0.6.1 or later). */
    var backgroundAsked: Boolean
        get() = prefs.getBoolean("backgroundAsked", false)
        set(value) = prefs.edit().putBoolean("backgroundAsked", value).apply()

    var telegramAsked: Boolean
        get() = prefs.getBoolean("telegramAsked", false)
        set(value) = prefs.edit().putBoolean("telegramAsked", value).apply()

    /** When GitHub last answered about updates, in milliseconds. */
    var lastUpdateCheck: Long
        get() = prefs.getLong("lastUpdateCheck", 0)
        set(value) = prefs.edit().putLong("lastUpdateCheck", value).apply()

    /** The version the user chose to leave for later, and when. */
    var postponedUpdate: String?
        get() = prefs.getString("postponedUpdate", null)
        set(value) = prefs.edit().putString("postponedUpdate", value).apply()

    var postponedAt: Long
        get() = prefs.getLong("postponedAt", 0)
        set(value) = prefs.edit().putLong("postponedAt", value).apply()

    /** Every connection in the log, to find out why something doesn't load. */
    var detailedLog: Boolean
        get() = prefs.getBoolean("detailedLog", false)
        set(value) = prefs.edit().putBoolean("detailedLog", value).apply()

    /**
     * Set while a connection that has proven itself is up, and taken away when it ends in any way
     * Bridge takes part in (see KeepUp). Still there in a new process: Android ended Bridge.
     * Written at once, since the process may not last.
     */
    var upMark: String?
        get() = prefs.getString("upMark", null)
        set(value) {
            if (value != upMark) prefs.edit().putString("upMark", value).commit()
        }

    /** Android ended Bridge while it was connected, and the user hasn't been told yet. */
    var cutByPhone: Boolean
        get() = prefs.getBoolean("cutByPhone", false)
        set(value) = prefs.edit().putBoolean("cutByPhone", value).apply()

    /** For the emulator test only: Bridge's own traffic normally skips the VPN, so it can reach servers directly. */
    /** What Proton's sign-in goes through: "auto", "direct", a way's id or "server:<id>". */
    var protonSignInVia: String
        get() = prefs.getString("protonSignInVia", "auto") ?: "auto"
        set(value) = prefs.edit().putString("protonSignInVia", value).apply()

    var includeSelf: Boolean
        get() = prefs.getBoolean("includeSelf", false)
        set(value) = prefs.edit().putBoolean("includeSelf", value).apply()

    @Synchronized
    fun addLinks(links: List<String>, subscription: String? = null): Int {
        val known = servers.map { it.link }.toSet()
        val added = links.map { it.trim() }.filter { it !in known }.distinct().map { Server.fromLink(it, subscription) }
        servers = servers + added
        return added.size
    }

    @Synchronized
    fun replaceSubscription(subscription: Subscription, links: List<String>, names: (Int, String) -> String? = { _, _ -> null }) {
        servers = Servers.replace(servers, subscription.id, links, names)
        subscriptions = subscriptions.filter { it.id != subscription.id } + subscription
    }

    @Synchronized
    fun removeSubscription(id: String) {
        servers = servers.filter { it.subscription != id }
        subscriptions = subscriptions.filter { it.id != id }
        if (!Ways.isWay(selected) && servers.none { it.id == selected }) selected = AUTO
    }

    @Synchronized
    fun removeServer(id: String) {
        servers = servers.filter { it.id != id }
        if (selected == id) selected = AUTO
    }

    @Synchronized
    fun update(id: String, change: (Server) -> Server) {
        servers = servers.map { if (it.id == id) change(it) else it }
    }

    @Synchronized
    fun setDelays(delays: Map<String, Int>) {
        servers = servers.map { s -> delays[s.id]?.let { s.copy(delay = it) } ?: s }
    }

    /** Subscriptions saved before 0.4.2 still list their traffic-and-days configs as servers. */
    private fun dropInfoConfigs() {
        val all = servers
        val info = all.filter { it.subscription != null && SubInfo.isInfo(it.name) }
        if (info.isEmpty()) return
        val bySub = info.groupBy { it.subscription }
        // A subscription that is nothing but such names keeps them: they may be real servers.
        val drop = bySub.filter { (sub, list) -> all.count { it.subscription == sub } > list.size }.values.flatten().map { it.id }.toSet()
        if (drop.isEmpty()) return
        servers = all.filter { it.id !in drop }
        subscriptions = subscriptions.map { s ->
            val names = SubInfo.usage(info.filter { it.subscription == s.id && it.id in drop }.map { it.name })
            if (names == null) s else s.copy(usage = Usage.merge(s.usage, names))
        }
        if (selected in drop) selected = AUTO
    }

    private fun readArray(key: String): List<JSONObject> {
        val text = prefs.getString(key, null) ?: return emptyList()
        val array = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    /** Saved WARP configs are gone: whoever had one picked is on Free WARP. */
    private fun dropWarpConfigs() {
        if (selected.startsWith("${Warp.ID}:")) selected = Warp.ID
        prefs.edit().remove("warpConfigs").apply()
    }

    /** 0.1.0 kept one link. */
    /**
     * 0.4.5 and older had a connection method and a separate Psiphon country. Psiphon with a
     * country becomes that country, Psiphon with none "Any country", and the rest Fastest, since
     * the foreign-exit method is gone.
     */
    private fun moveWarpChoice() {
        if (!prefs.contains("warpChoice") && !prefs.contains("psiphonRegion")) return
        if (!prefs.contains("warpLocation")) {
            val location = if (prefs.getString("warpChoice", null) == "Psiphon") prefs.getString("psiphonRegion", null) ?: Warp.ANY else Warp.FASTEST
            prefs.edit().putString("warpLocation", Warp.location(location)).apply()
        }
        prefs.edit().remove("warpChoice").remove("psiphonRegion").apply()
    }

    private fun migrate() {
        dropInfoConfigs()
        dropWarpConfigs()
        moveWarpChoice()
        val old = prefs.getString("link", null) ?: return
        if (old.isNotBlank() && !prefs.contains("servers")) {
            val server = Server.fromLink(old)
            prefs.edit().putString("servers", JSONArray(listOf(server.toJson())).toString()).putString("selected", server.id).apply()
        }
        prefs.edit().remove("link").apply()
    }
}

/** Server list rules that don't need Android, so unit tests can check them. */
object Servers {
    /** The subscription's new links, keeping the id (and so the selection) of links it already had. */
    fun replace(servers: List<Server>, subscription: String, links: List<String>, names: (Int, String) -> String? = { _, _ -> null }): List<Server> {
        val old = servers.filter { it.subscription == subscription }.associateBy { it.link }
        val fresh = links.map { it.trim() }.distinct().mapIndexed { i, link ->
            val name = names(i, link)
            old[link]?.let { if (name != null) it.copy(name = name) else it } ?: Server.fromLink(link, subscription, name)
        }
        val firstAt = servers.indexOfFirst { it.subscription == subscription }.takeIf { it >= 0 } ?: servers.size
        val others = servers.filter { it.subscription != subscription }
        val before = others.take(servers.take(firstAt).count { it.subscription != subscription })
        return before + fresh + others.drop(before.size)
    }

    /**
     * The servers Auto picks from: the user's own, or the public ones when there are none. The best
     * measured first, so the group stays small enough to test often.
     */
    fun autoGroup(servers: List<Server>, publicSubscriptions: Set<String>, max: Int): List<Server> {
        val own = servers.filter { it.subscription !in publicSubscriptions }
        val pool = own.ifEmpty { servers }
        return pool.sortedBy { s -> s.delay?.takeIf { it > 0 } ?: Int.MAX_VALUE }.take(max)
    }
}
