package io.github.m4hdisa.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager.NameNotFoundException
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URL
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import io.nekohasekai.libbox.NetworkInterface as BoxInterface
import io.nekohasekai.libbox.Notification as BoxNotification

/**
 * Runs sing-box inside Android's VPN. Per-App comes from Android itself: sing-box passes the
 * chosen apps back through openTun, which allows only those on the VPN. Every other app keeps
 * using the network as if no VPN were running.
 */
class BridgeVpnService : VpnService(), PlatformInterface, CommandServerHandler {
    private var tun: ParcelFileDescriptor? = null
    private var server: CommandServer? = null
    private var monitor: NetworkMonitor? = null
    private var xray: XrayProcess? = null

    /** The free way in use, and Free WARP's runner when that is WARP on the phone's own line. */
    private var tunnels: Tunnels? = null
    private var warp: WarpRunner? = null

    /** The program behind the tunnel in use ended by itself: the next check needn't wait to see it fail. */
    @Volatile
    private var programEnded = false

    /** Held while starting and while cleaning up, so a disconnect during a long start waits for it to let go. */
    private val lock = Any()

    @Volatile
    private var stopping = false
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }

    /**
     * Sticky: when Android ends Bridge while it is connected (the phone ran short of memory, or its
     * battery saver did it), Android starts this again with no intent, and Bridge connects again.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopVpn()
            return START_NOT_STICKY
        }
        if (VpnState.status != VpnState.Status.Stopped) return START_STICKY
        if (intent == null) return startAfterPhone()
        KeepUp.ended(this)
        stopping = false
        recovery = WarpRecovery()
        VpnState.set(VpnState.Status.Starting)
        showNotification()
        // Connecting again after the SNI finder: its lines stay in the log, above this connection.
        val keepLogs = intent.getBooleanExtra(EXTRA_KEEP_LOGS, false)
        Thread { startVpn(again = keepLogs) }.start()
        return START_STICKY
    }

    /** Android ended Bridge and started this service again: connects as before, if that connection was a working one. */
    private fun startAfterPhone(): Int {
        val wasUp = KeepUp.wasCut(this)
        // Taken away first: a connection that ends Bridge itself is not started over and over.
        KeepUp.ended(this)
        // Another VPN may have taken over meanwhile.
        if (!wasUp || prepare(this) != null) {
            stopSelf()
            return START_NOT_STICKY
        }
        Store(this).cutByPhone = true
        stopping = false
        recovery = WarpRecovery()
        // Newer Android versions may refuse this with Bridge in the background; then it stays off.
        if (runCatching { showNotification() }.isFailure) {
            stopSelf()
            return START_NOT_STICKY
        }
        VpnState.set(VpnState.Status.Starting)
        warpNote("The phone closed Bridge while it was connected (${KeepUp.reason(this)}), so it connects again")
        Thread { startVpn(again = true) }.start()
        return START_STICKY
    }

    /** Free WARP's tries at connecting again, for the connection the user started. */
    @Volatile
    private var recovery = WarpRecovery()

    /** Connects. `again` is Bridge connecting Free WARP again by itself: the logs then go on, so they show why. */
    private fun startVpn(again: Boolean = false): Unit = synchronized(lock) {
        // A disconnect that came while this waited for the lock wins.
        if (stopping) return@synchronized
        try {
            val store = Store(this)
            val clash = LocalAccess(freePort(), "", secret())
            val proxy = LocalAccess(freePort(), secret().take(12), secret())
            val log = File(filesDir, LOG_FILE).apply { if (!again) delete() }
            if (!again) File(filesDir, XRAY_LOG_FILE).delete()
            val warpLog = File(filesDir, WARP_LOG_FILE).apply { if (!again) delete() }
            var input = Profile.input(store, Rules.install(this))
                // With FakeIP the made-up answers are kept in one file across connections, since
                // apps keep using them after a reconnect; otherwise each connection has a file of its own.
                .copy(logPath = log.path, clash = clash, proxy = proxy, cachePath = if (store.fakeIp) File(filesDir, FAKEIP_CACHE).path else freshCacheFile().path)
            var way: Tunnels.Result? = null
            // Only Auto's own connect says which way it went through; any other connection has none.
            Tunnels.autoConnected = null
            if (Ways.isWay(store.selected)) {
                programEnded = false
                val opening = Tunnels(this, warpLog) { stopping }.also { tunnels = it }
                opening.progress = { VpnState.progress(it.res, it.args, it.hops) }
                way = try {
                    opening.connect(store.selected, store) { programEnded = true }
                } catch (e: FoxException) {
                    throw e
                } catch (e: WarpException) {
                    throw e
                } catch (e: IOException) {
                    Log.e(TAG, "the way didn't open", e)
                    warpNote("It didn't connect: ${e.message}")
                    val name = Ways.kindOf(store.selected)?.label ?: if (store.selected == Ways.AUTO_FREE) getString(R.string.auto_free_name) else store.chain.joinToString(" → ") { it.kind.label }
                    // The way's own reason goes on the card too, so a screenshot says what went wrong.
                    val why = e.message?.lineSequence()?.firstOrNull { it.isNotBlank() }?.take(300)
                    if (!stopping) cleanUp(getString(R.string.way_failed, name) + if (why.isNullOrBlank() || why == "cancelled") "" else "\n" + getString(R.string.way_failed_why, why))
                    return@synchronized
                }
                if (stopping) return@synchronized
                warp = way.warp
                val spares = if (way.warp?.movable == true) listOf(freePort(), freePort()) else emptyList()
                input = input.copy(wayPort = way.port, warpSpares = spares, tcpOnly = Net.refusesUdp(way.port))
            } else if (store.throughFor(store.selected) != null) {
                // The user's own configs inside a free way, or inside another of their configs (that config's
                // own relay wins over the one for all of them): the relay opens first.
                val through = store.throughFor(store.selected)!!
                val relayServer = store.servers.firstOrNull { it.id == through }
                val name = relayServer?.name ?: Ways.kindOf(through)?.label ?: getString(R.string.auto_free_name)
                programEnded = false
                val opening = Tunnels(this, warpLog) { stopping }.also { tunnels = it }
                opening.progress = { VpnState.progress(it.res, it.args, it.hops) }
                val carrier = try {
                    if (relayServer != null) opening.ownServer(through, store) else opening.connect(through, store) { programEnded = true }
                } catch (e: Exception) {
                    Log.e(TAG, "the way for the configs didn't open", e)
                    warpNote("Your configs' way didn't connect: ${e.message}")
                    if (!stopping) cleanUp(getString(R.string.through_failed, name))
                    return@synchronized
                }
                if (stopping) return@synchronized
                warpNote("Your configs go through ${carrier.hops.joinToString(" › ") { it.kind.label }.ifEmpty { name }} (local SOCKS ${carrier.port})")
                input = input.copy(throughPort = carrier.port)
            }
            VpnState.progress(R.string.progress_starting)
            val forXray = input.servers.filter { it.second.usesXray }
            if (store.detailedLog) input = input.copy(logLevel = "debug")
            if (forXray.isNotEmpty()) input = startXray(input, forXray, store.includeSelf, store.detailedLog)
            var built = BoxConfig.build(input)
            val monitor = NetworkMonitor(this).also { this.monitor = it }
            monitor.start()
            val server = CommandServer(this, this).also { this.server = it }
            server.start()
            fun overrides() = OverrideOptions().apply {
                // Bridge's own requests (subscriptions, pings) stay outside the VPN, like any app left out.
                val self = if (store.includeSelf) setOf(packageName) else emptySet()
                if (store.perApp) {
                    includePackage = StringList((store.apps + self).toList())
                } else if (self.isEmpty()) {
                    excludePackage = StringList(listOf(packageName))
                }
            }
            try {
                server.startOrReloadService(built.json, overrides())
            } catch (e: Exception) {
                if (e.message?.contains("cache-file") != true) throw e
                // The kept file is still held by a connection that didn't end: start on a new one.
                Log.w(TAG, "cache file busy, starting with a new one", e)
                built = BoxConfig.build(input.copy(cachePath = freshCacheFile().path))
                server.startOrReloadService(built.json, overrides())
            }
            if (stopping) return@synchronized
            VpnState.session = VpnState.Session(clash, proxy, built.tags, way?.hops.orEmpty(), way?.relayed == true, way?.failed.orEmpty(), way?.note)
            VpnState.set(VpnState.Status.Running)
            showSpeed(clash)
            markProven(clash)
            // The account a public starter one stood in for, made through the tunnel now that it works.
            warp?.let { w -> Thread { runCatching { w.replaceStarterAccount(proxy) } }.apply { isDaemon = true }.start() }
            if (way != null) watchWay(clash, way, input.warpSpares)
            refreshNames(clash, proxy)
        } catch (e: FoxException) {
            Log.e(TAG, "Firefox VPN failed", e)
            if (!stopping) cleanUp(getString(e.res))
        } catch (e: WarpException) {
            Log.e(TAG, "WARP failed", e)
            if (!stopping) cleanUp(getString(e.res))
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            if (!stopping) cleanUp(e.message ?: e.toString())
        }
    }

    /**
     * Starts Xray for the servers only it can run, each on its own local SOCKS port, and returns
     * the input with those ports. Their addresses are looked up here first, on the phone's own
     * network: Xray is a plain Linux program to Android and can't use the phone's DNS settings.
     * If Xray can't start, those servers are left out and the rest still connect.
     */
    private fun startXray(input: BoxInput, servers: List<Pair<String, ParsedLink>>, bridgeOnVpn: Boolean, detailed: Boolean): BoxInput {
        val xray = XrayProcess(this).also { this.xray = it }
        val xrayLog = File(filesDir, XRAY_LOG_FILE)
        if (!xray.available) {
            xrayLog.writeText("This build has no Xray, so ${servers.size} servers that need it are left out\n")
            return input
        }
        val ips = resolveAll(servers.map { Xray.server(it.second.xray!!).first })
        val auth = LocalAccess(0, secret().take(12), secret())
        val ports = LinkedHashMap<String, Int>()
        val entries = servers.map { (id, parsed) ->
            val outbound = parsed.xray!!
            val pinned = ips[Xray.server(outbound).first]?.let { Xray.withServerIp(outbound, it) } ?: outbound
            val port = freePort()
            ports[id] = port
            Xray.Entry(port, pinned, if (Xray.needsRelay(pinned)) freePort() else null)
        }
        return try {
            xray.start(Xray.config(entries, auth.user, auth.secret, if (detailed) "info" else "warning", input.throughPort), entries.first().port, xrayLog)
            input.copy(xrayPorts = ports, xrayAuth = auth, directIps = if (bridgeOnVpn) ips.values.distinct() else emptyList())
        } catch (e: Exception) {
            Log.e(TAG, "Xray failed", e)
            xrayLog.appendText("Xray couldn't start, so ${servers.size} servers that need it are left out: ${e.message}\n")
            input
        }
    }

    /** Each name's first IPv4 address (or IPv6 if it has none), found in parallel within a few seconds. */
    private fun resolveAll(hosts: List<String>): Map<String, String> {
        val names = hosts.distinct().filter { it.isNotEmpty() }
        if (names.isEmpty()) return emptyMap()
        val pool = Executors.newFixedThreadPool(minOf(16, names.size))
        return try {
            pool.invokeAll(
                names.map { name ->
                    Callable {
                        val addresses = runCatching { InetAddress.getAllByName(name).toList() }.getOrDefault(emptyList())
                        val pick = addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull()
                        name to pick?.hostAddress
                    }
                },
                RESOLVE_TIMEOUT_MS,
                TimeUnit.MILLISECONDS,
            ).mapNotNull { f -> runCatching { f.get() }.getOrNull() }
                .mapNotNull { (name, ip) -> ip?.let { name to it } }
                .toMap()
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * A cache file of its own for this connection. On Android sing-box always keeps one (by
     * default files/cache.db) and locks it; if an earlier connection didn't let go of its lock,
     * every later start failed with "initialize cache-file: timeout" until the app was closed.
     * Older ones are deleted; one still held by a stuck instance just goes once that ends.
     */
    private fun freshCacheFile(): File {
        File(filesDir, "cache.db").delete()
        cacheDir.listFiles { f -> f.name.startsWith(CACHE_PREFIX) }?.forEach { it.delete() }
        return File(cacheDir, "$CACHE_PREFIX${System.currentTimeMillis()}.db")
    }

    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private fun secret(): String = UUID.randomUUID().toString().replace("-", "")

    private fun stopVpn() = fail(null)

    /** Disconnects, showing `error` if there is one. A start still running is stopped first. */
    private fun fail(error: String?) {
        if (stopping) return
        stopping = true
        KeepUp.ended(this)
        VpnState.set(VpnState.Status.Stopping)
        runCatching { tunnels?.stop() }
        runCatching { nameFinder?.stop() }
        Thread { synchronized(lock) { cleanUp(error) } }.start()
    }

    /** Once the connection has lasted a minute, Bridge brings it back if Android ends Bridge. */
    private fun markProven(clash: LocalAccess) {
        Thread {
            Thread.sleep(KeepUp.PROVEN_MS)
            // Under the lock, so a disconnect at the same moment can't be followed by the mark.
            synchronized(lock) { if (isLive(clash)) KeepUp.proven(this) }
        }.apply { isDaemon = true }.start()
    }

    private fun cleanUp(error: String?) {
        KeepUp.ended(this)
        tearDown()
        runCatching { nameFinder?.stop() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        VpnState.set(VpnState.Status.Stopped, error)
        stopSelf()
    }

    /** Ends the connection's parts: the tunnel, sing-box, Xray, WARP and the network watch. */
    private fun tearDown() {
        VpnState.session = null
        runCatching { tun?.close() }
        tun = null
        runCatching { server?.closeService() }
        runCatching { server?.close() }
        server = null
        runCatching { xray?.stop() }
        xray = null
        // Firefox VPN's core keeps running for the Servers page; only its proxy goes off.
        runCatching { tunnels?.stop() }
        tunnels = null
        warp = null
        runCatching { monitor?.stop() }
        monitor = null
    }

    override fun onRevoke() = stopVpn()

    /**
     * Checks a connection through a free way every few seconds with a real request through it, and
     * mends it when it stops carrying traffic (see WarpRecovery). Free WARP alone first moves to
     * another of its ways while the VPN stays on (WarpRunner.move); otherwise Bridge connects again.
     * This runs in the service, so it works with Bridge closed too; the dashboard's own check only
     * runs while it is open.
     */
    private fun watchWay(clash: LocalAccess, way: Tunnels.Result, spares: List<Int>) {
        val recovery = recovery
        // WARP and Firefox VPN by themselves keep the shorter wait, as on Windows.
        recovery.failFor = if (way.hops.size == 1 && way.hops[0].kind in setOf(WayKind.Warp, WayKind.Firefox)) WarpRecovery.FAIL_FOR_MS else WarpRecovery.WAY_FAIL_FOR_MS
        val runner = way.warp
        // sing-box's outbounds for Free WARP, and the port each leads to.
        val slots = listOf(BoxConfig.WARP_TAG to way.port) + spares.mapIndexed { i, port -> BoxConfig.warpSpareTag(i) to port }
        Thread {
            var upAt = SystemClock.elapsedRealtime()
            var inUse = slots[0].second
            var proven = false
            // Said once: after that the usual waits between tries go on.
            var endSeen = false
            // How long the phone had slept, in all, at the last check that worked: the first clock goes on in its sleep.
            fun asleep() = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis()
            var asleepAtOk = asleep()
            var again = false
            fun ended() = !endSeen && (programEnded || tunnels?.alive == false)
            if (runner != null) keepNameReserve(runner)
            while (true) {
                val until = SystemClock.elapsedRealtime() + if (again) 0 else WarpRecovery.CHECK_EVERY_MS
                while (isLive(clash) && !ended() && SystemClock.elapsedRealtime() < until) Thread.sleep(1_000)
                if (!isLive(clash)) return@Thread
                val gone = ended()
                if (gone) endSeen = true
                // Just moved to another network: a tunnel that stops answering now won't come back, as after sleep.
                val moved = SystemClock.elapsedRealtime() - (monitor?.movedAt ?: 0L) < WarpRecovery.MOVED_MS
                val slept = asleep() - asleepAtOk >= WarpRecovery.ASLEEP_MS || moved
                val ok = !gone && Clash.delay(clash, "proxy", if (slept) ASLEEP_TIMEOUT_MS else CHECK_TIMEOUT_MS) > 0
                if (!isLive(clash)) return@Thread
                if (ok) asleepAtOk = asleep()
                // Dead after the phone's sleep? Asked once more at once, not a few seconds later.
                again = slept && !ok && !again
                val lived = SystemClock.elapsedRealtime() - upAt
                if (ok && !proven && lived >= Warp.WAY_PROVEN_MS) {
                    proven = true
                    runner?.proven()
                }
                if (!ok && runner != null) keepNameReserve(runner)
                // A program that ended isn't coming back, so there is nothing to wait for.
                val now = gone && recovery.tries == 0 && internetWorks()
                if (!now && !recovery.afterCheck(ok, SystemClock.elapsedRealtime(), ::internetWorks, slept) { runner?.hasOtherName(lived) == true }) continue
                programEnded = false
                again = false
                asleepAtOk = asleep()
                runner?.lostTraffic(lived)
                if (runner?.movable == true && spares.isNotEmpty()) {
                    val port = runCatching { runner.move(slots.map { it.second }.filter { it != inUse }) }.getOrNull()
                    if (!isLive(clash)) return@Thread
                    val tag = slots.firstOrNull { it.second == port }?.first
                    if (tag != null && runCatching { Clash.select(clash, tag) }.getOrDefault(false)) {
                        inUse = port!!
                        upAt = SystemClock.elapsedRealtime()
                        proven = false
                        endSeen = false
                        continue
                    }
                }
                val tries = recovery.tries
                warpNote("${way.hops.last().kind.label} stopped carrying traffic, so Bridge connects it again${if (tries > 1) " (try $tries)" else ""}")
                Tunnels.died(way.hops)
                Tunnels.autoDied(this, Store(this))?.let { warpNote("Auto: ${it.label} stopped carrying traffic on this network, so it goes after the others that work here next time") }
                connectAgain(clash)
                return@Thread
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * Gets the day's list of server names through the VPN, whichever server it is, since GitHub is
     * often filtered: ready for when Free WARP needs names. A new connection gets a few seconds first.
     */
    private fun refreshNames(clash: LocalAccess, proxy: LocalAccess) {
        val runner = WarpRunner(this, File(filesDir, WARP_LOG_FILE))
        if (!runner.available) return
        Thread {
            for (wait in listOf(5_000L, 60_000L)) {
                Thread.sleep(wait)
                if (!isLive(clash) || runner.refreshNames(quiet = true) { Net.through(proxy, it) }) return@Thread
            }
        }.apply { isDaemon = true }.start()
    }

    /** Looks for new server names while connected; it goes on while Free WARP connects again, and ends with the VPN. */
    @Volatile
    private var nameFinder: WarpRunner? = null
    private var namesSearchedAt = -Warp.SNI_SEARCH_EVERY_MS

    /**
     * When the firewall has cut all but a name or so, runs the SNI finder in the background, on the
     * phone's own network, while the VPN stays up. If the tunnel in use then still shows a name that
     * was cut, Free WARP connects again with the best one found. As on Windows (keepSniReserve).
     */
    private fun keepNameReserve(inUse: WarpRunner) {
        val left = inUse.names().clean()
        val finder = synchronized(this) {
            val now = SystemClock.elapsedRealtime()
            if (left.size > Warp.SNI_RESERVE || stopping || nameFinder != null || WarpRunner.isFinding || now - namesSearchedAt < Warp.SNI_SEARCH_EVERY_MS) return
            namesSearchedAt = now
            WarpRunner(this, File(filesDir, WARP_LOG_FILE)).also { nameFinder = it }
        }
        warpNote("Free WARP: ${if (left.isEmpty()) "every server name was cut" else "only ${left.joinToString()} is left"}, so Bridge looks for new names in the background; the VPN stays connected")
        Thread {
            val found = runCatching { finder.findNames(background = true).names > 0 }.getOrDefault(false)
            synchronized(this) {
                // None at all: the network cuts every name, so looking again soon would only load the line.
                if (!found && nameFinder === finder) namesSearchedAt = SystemClock.elapsedRealtime() + Warp.HOPELESS_WAIT_MS - Warp.SNI_SEARCH_EVERY_MS
                if (nameFinder === finder) nameFinder = null
            }
            val clash = VpnState.session?.clash
            val name = WarpRunner.liveName.takeIf { warp != null }
            if (!found || stopping || clash == null || name == null) return@Thread
            val names = finder.names()
            if (names.current == name || !names.recentlyCut(name)) return@Thread
            warpNote("Free WARP: connecting again with ${names.current}, since $name was cut")
            connectAgain(clash)
        }.apply { isDaemon = true }.start()
    }

    // Not VpnState.status: that changes on the main thread, a moment after the session does.
    private fun isLive(clash: LocalAccess) = !stopping && VpnState.session?.clash === clash

    /**
     * Whether the phone's own internet works, asked on the real network (Wi-Fi or mobile data),
     * never through the VPN: Cloudflare first, Google's connectivity check if that is blocked.
     */
    private fun internetWorks(): Boolean {
        val network = monitor?.defaultNetwork ?: return false
        return INTERNET_CHECKS.any { url ->
            runCatching {
                val connection = network.openConnection(URL(url)) as HttpURLConnection
                try {
                    connection.connectTimeout = CHECK_TIMEOUT_MS
                    connection.readTimeout = CHECK_TIMEOUT_MS
                    connection.instanceFollowRedirects = false
                    connection.responseCode > 0
                } finally {
                    connection.disconnect()
                }
            }.getOrDefault(false)
        }
    }

    /**
     * Connects Free WARP again in place: the old connection's parts end and a new one starts, as
     * if the user had connected, but without leaving the notification. A disconnect meanwhile
     * cancels it like any connect. `from` is the connection it replaces: one that already ended is left alone.
     */
    private fun connectAgain(from: LocalAccess) {
        Thread {
            synchronized(lock) {
                if (!isLive(from)) return@synchronized
                tearDown()
                VpnState.set(VpnState.Status.Starting)
                runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(getString(R.string.status_starting))) }
                startVpn(again = true)
            }
        }.start()
    }

    /** A line in the Free WARP log, which the Logs page shows. */
    private fun warpNote(text: String) {
        runCatching { File(filesDir, WARP_LOG_FILE).appendText("$text\n") }
        Log.w(TAG, text)
    }

    /**
     * The speed in the notification, every second while connected, from the Clash API. Nothing is
     * read or drawn while the phone's screen is off, where it cost battery for a line nobody sees.
     */
    private fun showSpeed(clash: LocalAccess) {
        Thread {
            val manager = getSystemService(NotificationManager::class.java)
            val power = getSystemService(android.os.PowerManager::class.java)
            val live = { !stopping && VpnState.session?.clash === clash }
            var shown = ""
            while (live()) {
                if (!power.isInteractive) {
                    Thread.sleep(2_000)
                    continue
                }
                runCatching {
                    Clash.traffic(clash, { live() && power.isInteractive }) { up, down ->
                        val text = "↓ ${io.github.m4hdisa.bridge.ui.rate(down)}   ↑ ${io.github.m4hdisa.bridge.ui.rate(up)}"
                        if (live() && text != shown) {
                            shown = text
                            runCatching { manager.notify(NOTIFICATION_ID, notification(text)) }
                        }
                    }
                }
                if (live()) Thread.sleep(1_000)
            }
        }.apply { isDaemon = true }.start()
    }

    private fun showNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW))
        }
        val notification = notification(getString(R.string.status_starting))
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, BridgeVpnService::class.java).setAction(ACTION_STOP), flags)
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(getString(if (VpnState.session != null) R.string.status_on else R.string.status_starting))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .addAction(0, getString(R.string.disconnect), stop)
            .build()
    }

    override fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) error("android: missing VPN permission")
        val builder = Builder().setSession(getString(R.string.app_name)).setMtu(options.mtu)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)

        val inet4 = options.inet4Address
        while (inet4.hasNext()) inet4.next().let { builder.addAddress(it.address(), it.prefix()) }
        val inet6 = options.inet6Address
        while (inet6.hasNext()) inet6.next().let { builder.addAddress(it.address(), it.prefix()) }

        if (options.autoRoute) {
            if (options.dnsMode.value != Libbox.DNSModeDisabled) {
                val dns = options.dnsServerAddress
                while (dns.hasNext()) builder.addDnsServer(dns.next())
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val routes4 = options.inet4RouteAddress
                if (routes4.hasNext()) {
                    while (routes4.hasNext()) builder.addRoute(routes4.next().toIpPrefix())
                } else if (options.inet4Address.hasNext()) {
                    builder.addRoute("0.0.0.0", 0)
                }
                val routes6 = options.inet6RouteAddress
                if (routes6.hasNext()) {
                    while (routes6.hasNext()) builder.addRoute(routes6.next().toIpPrefix())
                } else if (options.inet6Address.hasNext()) {
                    builder.addRoute("::", 0)
                }
                val exclude4 = options.inet4RouteExcludeAddress
                while (exclude4.hasNext()) builder.excludeRoute(exclude4.next().toIpPrefix())
                val exclude6 = options.inet6RouteExcludeAddress
                while (exclude6.hasNext()) builder.excludeRoute(exclude6.next().toIpPrefix())
            } else {
                val routes4 = options.inet4RouteRange
                while (routes4.hasNext()) routes4.next().let { builder.addRoute(it.address(), it.prefix()) }
                val routes6 = options.inet6RouteRange
                while (routes6.hasNext()) routes6.next().let { builder.addRoute(it.address(), it.prefix()) }
            }
            val include = options.includePackage
            while (include.hasNext()) {
                val name = include.next()
                // An app removed since it was chosen shouldn't stop the VPN from starting.
                try {
                    builder.addAllowedApplication(name)
                } catch (e: NameNotFoundException) {
                    Log.w(TAG, "not installed: $name", e)
                }
            }
            val exclude = options.excludePackage
            while (exclude.hasNext()) {
                val name = exclude.next()
                try {
                    builder.addDisallowedApplication(name)
                } catch (e: NameNotFoundException) {
                    Log.w(TAG, "not installed: $name", e)
                }
            }
        }
        val descriptor = builder.establish() ?: error("android: the app is not prepared or was revoked")
        tun = descriptor
        return descriptor.fd
    }

    private fun RoutePrefix.toIpPrefix(): IpPrefix {
        // Hidden until Android 13, public from then; this code only runs there.
        return IpPrefix(InetAddress.getByName(address()), prefix())
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    /** Keeps sing-box's own connections to the VPN server out of the VPN. */
    override fun autoDetectInterfaceControl(fd: Int) {
        protect(fd)
    }

    override fun findConnectionOwner(ipProtocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int): ConnectionOwner {
        val owner = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uid = connectivity.getConnectionOwnerUid(ipProtocol, InetSocketAddress(sourceAddress, sourcePort), InetSocketAddress(destinationAddress, destinationPort))
            if (uid == Process.INVALID_UID) error("android: connection owner not found")
            ConnectionOwner().also { it.userId = uid }
        } else {
            Libbox.findConnectionOwner(ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort)
        }
        val packages = packageManager.getPackagesForUid(owner.userId)
        owner.userName = packages?.firstOrNull() ?: ""
        owner.setAndroidPackageNames(StringList(packages?.toList() ?: emptyList()))
        return owner
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        monitor?.setListener(listener)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        monitor?.setListener(null)
    }

    @Suppress("DEPRECATION")
    override fun getInterfaces(): NetworkInterfaceIterator {
        val system = NetworkInterface.getNetworkInterfaces().toList()
        val result = mutableListOf<BoxInterface>()
        for (network in connectivity.allNetworks) {
            val link = connectivity.getLinkProperties(network) ?: continue
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            val found = system.find { it.name == link.interfaceName } ?: continue
            val item = BoxInterface()
            item.name = link.interfaceName
            item.dnsServer = StringList(link.dnsServers.mapNotNull { it.hostAddress })
            item.gateway = StringList(link.routes.filter { it.destination.prefixLength == 0 }.mapNotNull { it.gateway }.filterNot { it.isAnyLocalAddress }.mapNotNull { it.hostAddress })
            item.type = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
            item.index = found.index
            runCatching { item.mtu = found.mtu }
            item.addresses = StringList(found.interfaceAddresses.map { it.toPrefix() })
            var flags = 0
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            if (found.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
            if (found.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
            if (found.supportsMulticast()) flags = flags or OsConstants.IFF_MULTICAST
            item.flags = flags
            item.metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            result.add(item)
        }
        val iterator = result.iterator()
        return object : NetworkInterfaceIterator {
            override fun hasNext() = iterator.hasNext()

            override fun next() = iterator.next()
        }
    }

    private fun InterfaceAddress.toPrefix(): String = if (address is Inet6Address) {
        "${Inet6Address.getByAddress(address.address).hostAddress}/$networkPrefixLength"
    } else {
        "${address.hostAddress}/$networkPrefixLength"
    }

    override fun localDNSTransport(): LocalDNSTransport = LocalResolver { monitor?.defaultNetwork }

    override fun underNetworkExtension(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun clearDNSCache() {}

    override fun readWIFIState(): WIFIState? = null

    override fun sendNotification(notification: BoxNotification) {}

    override fun cancelNotification(identifier: String, typeID: Int) {}

    override fun registerMyInterface(name: String?) {}

    // Features of sing-box that Bridge doesn't use.
    override fun startNeighborMonitor(listener: NeighborUpdateListener?) {}

    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) {}

    override fun usePlatformShell(): Boolean = false

    override fun checkPlatformShell() = error("not supported")

    override fun openShellSession(user: PlatformUser?, command: String?, environ: StringIterator?, term: String?, rows: Int, cols: Int): ShellSession = error("not supported")

    override fun lookupUser(username: String?): PlatformUser = error("not supported")

    override fun lookupSFTPServer(): String = error("not supported")

    override fun readSystemSSHHostKey(): String = error("not supported")

    override fun tailscaleHostname(): String = "${Build.MANUFACTURER} ${Build.MODEL}"

    override fun usePlatformBridge(): Boolean = false

    override fun createBridge(options: BridgeOptions?): BridgeSession = error("not supported")

    override fun serviceStop() = stopVpn()

    override fun serviceReload() {}

    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()

    override fun setSystemProxyEnabled(isEnabled: Boolean) {}

    override fun triggerNativeCrash() {}

    override fun writeDebugMessage(message: String?) {
        Log.d(TAG, message ?: "")
    }

    override fun connectSSHAgent(): Int = -1

    private class StringList(items: List<String>) : StringIterator {
        private val iterator = items.iterator()

        // sing-box doesn't call this.
        override fun len(): Int = 0

        override fun hasNext(): Boolean = iterator.hasNext()

        override fun next(): String = iterator.next()
    }

    companion object {
        const val ACTION_STOP = "io.github.m4hdisa.bridge.STOP"
        const val LOG_FILE = "box.log"
        const val XRAY_LOG_FILE = "xray.log"
        const val WARP_LOG_FILE = "warp.log"
        const val EXTRA_KEEP_LOGS = "keepLogs"
        private const val CACHE_PREFIX = "box-cache-"
        private const val FAKEIP_CACHE = "fakeip-cache.db"
        private const val RESOLVE_TIMEOUT_MS = 5_000L
        private const val CHECK_TIMEOUT_MS = 8_000
        private const val ASLEEP_TIMEOUT_MS = 5_000
        private val INTERNET_CHECKS = listOf(AppModel.TRACE_URL, "https://connectivitycheck.gstatic.com/generate_204")
        private const val TAG = "Bridge"
        private const val CHANNEL = "vpn"
        private const val NOTIFICATION_ID = 1
    }
}
