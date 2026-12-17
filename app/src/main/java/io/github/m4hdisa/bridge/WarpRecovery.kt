package io.github.m4hdisa.bridge

/**
 * When a Free WARP connection that stopped carrying traffic should be connected again. A tunnel
 * the network dropped doesn't always come back by itself, and Psiphon inside it never does, so
 * once the checks have failed for FAIL_FOR_MS without a break (with the phone's own internet still
 * working) Bridge connects again: a new WARP tunnel, and Psiphon again inside it. When that keeps
 * failing it waits longer before each next try; a check that works again resets this, so each new
 * drop is fixed at once. Bridge for Windows does the same (recoverWarp in src/main/index.ts).
 */
class WarpRecovery(private val waits: List<Long> = WAITS) {
    /** When the checks started failing, or -1 while they work. */
    private var failingSince = -1L
    private var lastAt = 0L

    /** How many times in a row Bridge has connected again without a check working in between. */
    var tries = 0
        private set

    /**
     * After each check: true when Bridge should connect again now. `internet` asks whether the
     * phone's own internet works; it is only asked when a try is due, since connecting again
     * can't help when the whole network is down. `otherName` asks whether Free WARP has another
     * server name the firewall hasn't cut: then there is something new to try, so no wait. Each one
     * that fails is marked as cut, so this ends. `slept`: the phone was asleep since the last check
     * that worked, which is how a tunnel usually dies; the user is waiting now, so it takes less.
     */
    fun afterCheck(ok: Boolean, now: Long, internet: () -> Boolean, slept: Boolean = false, otherName: () -> Boolean = { false }): Boolean {
        if (ok) {
            failingSince = -1
            tries = 0
            return false
        }
        if (failingSince < 0) failingSince = now
        if (now - failingSince < (if (slept) FAIL_FOR_ASLEEP_MS else FAIL_FOR_MS)) return false
        if (tries > 0 && now - lastAt < waits[minOf(tries, waits.lastIndex)] && !otherName()) return false
        if (!internet()) return false
        tries++
        lastAt = now
        failingSince = -1
        return true
    }

    companion object {
        /** How long the checks must fail without a break: a few lost answers are not yet a dead tunnel. */
        const val FAIL_FOR_MS = 15_000L

        /** The same once the phone has been asleep: two failed checks in a row, the second right after the first. */
        const val FAIL_FOR_ASLEEP_MS = 3_000L

        /** Asleep for at least this long since the last check that worked. */
        const val ASLEEP_MS = 30_000L

        /** How often the connection is checked. */
        const val CHECK_EVERY_MS = 5_000L

        /** Before each try: none for the first, then 1, 2, 5 and from then on 10 minutes after the last. */
        val WAITS = listOf(0L, 60_000L, 120_000L, 300_000L, 600_000L)
    }
}
