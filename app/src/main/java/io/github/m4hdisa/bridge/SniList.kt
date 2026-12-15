package io.github.m4hdisa.bridge

import java.io.File
import java.io.IOException

/**
 * The server names the SNI finder tries, from Bridge's public list (m4hdisa/Bridge-sni), so new
 * names reach the phone without an update. The last one fetched is kept in Free WARP's folder; a
 * copy from when this version was built (assets/sni.txt) stands in until then. The list only says
 * which names Cloudflare serves: the finder tries each in a real tunnel on the phone's own network.
 */
object SniList {
    /** GitHub, then a CDN for networks where GitHub's file host is filtered. */
    val URLS = listOf(
        "https://raw.githubusercontent.com/m4hdisa/Bridge-sni/main/sni.txt",
        "https://cdn.jsdelivr.net/gh/m4hdisa/Bridge-sni@main/sni.txt",
    )
    const val ASSET = "sni.txt"
    const val FILE = "bridge-sni.txt"

    /** The list changes at most once a day. */
    const val FRESH_MS = 24 * 60 * 60 * 1000L
    const val MAX = 500

    /** The host names in a list, best first; comments and anything else are left out. */
    fun parse(text: String): List<String> = text.lineSequence().map { it.trim().lowercase() }.filter { Warp.isHostName(it) }.distinct().take(MAX).toList()

    fun isFresh(dir: File, now: Long = System.currentTimeMillis()): Boolean = File(dir, FILE).let { it.exists() && now - it.lastModified() in 0 until FRESH_MS }

    /** Fetches the list with `get` and keeps it. Returns how many names it has, or throws when no address gave a list. */
    fun refresh(dir: File, get: (String) -> Page): Int {
        val reasons = mutableListOf<String>()
        for (url in URLS) {
            try {
                val page = get(url)
                if (!page.ok) throw IOException("HTTP ${page.code}")
                val names = parse(page.body)
                // A filter's own page can come back instead of the list.
                if (names.size < MIN) throw IOException("not the list")
                dir.mkdirs()
                File(dir, FILE).writeText(names.joinToString("\n", postfix = "\n"))
                return names.size
            } catch (e: Exception) {
                reasons += e.message ?: e.toString()
            }
        }
        throw IOException(reasons.joinToString("; "))
    }

    /** The newest list there is: the one fetched, else `bundled`. */
    fun load(dir: File, bundled: () -> String): List<String> =
        runCatching { parse(File(dir, FILE).readText()) }.getOrDefault(emptyList()).ifEmpty { runCatching { parse(bundled()) }.getOrDefault(emptyList()) }

    /**
     * What the finder goes through: the names that always get a tunnel and the ones that worked
     * before, then the list (Bridge's built-in names stand in if there is none). Of the rest, those
     * the firewall cut lately are left out, unless hardly any would remain, so each run goes further
     * down the list. As on Windows (sniFinderNames).
     */
    fun pool(names: Warp.Names, list: List<String>, now: Long = System.currentTimeMillis()): List<String> {
        val always = always(names)
        val all = (always.filter { it !in Warp.MASQUE_SNIS } + names.order + list.ifEmpty { Warp.SNI_FINDER_POOL }).distinct()
        val fresh = all.filter { it !in always && !names.recentlyCut(it, now) }.toSet()
        return if (fresh.size < MIN) all else all.filter { it in always || it in fresh }
    }

    /**
     * The names that get a real tunnel in every run, whatever the quick TLS check or an earlier run
     * said: the one the user picked and Bridge's own. The check asks one WARP address; Aether knows many more.
     */
    fun always(names: Warp.Names): Set<String> = (listOfNotNull(names.sni?.takeIf { names.chosen && Warp.isHostName(it) }) + Warp.MASQUE_SNIS).toSet()

    private const val MIN = 10
}
