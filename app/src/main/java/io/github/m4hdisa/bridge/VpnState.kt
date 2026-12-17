package io.github.m4hdisa.bridge

import android.os.Handler
import android.os.Looper

/** The connection's state, shared between the VPN service and the screen. */
object VpnState {
    enum class Status { Stopped, Starting, Running, Stopping }

    /**
     * How to reach the running sing-box, and which outbound tag each server id has in its config.
     * Through a free way, `hops` are the tunnels really opened (outer first), `relayed` says the
     * outer one only carries the other there, `failed` are the relays that didn't answer before it
     * (null is the phone's own line), and `note` is something the dashboard should say about it.
     * `since` is when it came up: the screens may open long after.
     */
    class Session(val clash: LocalAccess, val proxy: LocalAccess, val tags: Map<String, String>, val hops: List<Hop> = emptyList(), val relayed: Boolean = false, val failed: List<Ways.Past> = emptyList(), val note: Int? = null, val since: Long = System.currentTimeMillis()) {
        fun idOf(tag: String): String? = if (tag == AUTO) AUTO else tags.entries.firstOrNull { it.value == tag }?.key ?: tags.entries.firstOrNull { BoxConfig.isWarpTag(tag) && BoxConfig.isWarpTag(it.value) }?.key
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()

    @Volatile
    var status = Status.Stopped
        private set

    @Volatile
    var error: String? = null
        private set

    @Volatile
    var session: Session? = null

    /** While connecting: what Bridge is doing now (a string resource), so a long connect is no mystery. */
    @Volatile
    var progress: Int? = null
        private set

    /** What fills in `progress`, and the path being tried, when it is a free way. */
    @Volatile
    var progressArgs: List<String> = emptyList()
        private set

    @Volatile
    var trying: List<Hop>? = null
        private set

    fun progress(res: Int?, args: List<String> = emptyList(), hops: List<Hop>? = null) {
        main.post {
            progress = res
            progressArgs = args
            if (hops != null) trying = hops
            listeners.toList().forEach { it() }
        }
    }

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    fun set(status: Status, error: String? = null) {
        main.post {
            this.status = status
            this.error = error
            if (status != Status.Starting) {
                progress = null
                progressArgs = emptyList()
                trying = null
            }
            listeners.toList().forEach { it() }
        }
    }
}
