package io.github.m4hdisa.bridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The SNI finder with real tunnels, from the TLS check to what it saves, on this machine's own
 * network: set BRIDGE_AETHER to an Aether that runs here (aether.exe from Bridge for Windows). It
 * only opens local ports. A network like Hamrah-e Aval's, with HTTP/2 blocked over IPv4, is
 * played: there an IPv4 tunnel stands in for the one over IPv6.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = android.app.Application::class)
class FinderTest {
    private val aether = System.getenv("BRIDGE_AETHER")
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val log = File.createTempFile("finder", ".log")
    private val dir = File(context.filesDir, "warp")

    /** An address nothing answers at (kept for documentation). */
    private val nowhere = "192.0.2.1"

    private fun runner(network: WarpRunner.Network = WarpRunner.Network()) = WarpRunner(context, log).also { it.network = network }

    /** Aether's arguments where HTTP/2 over IPv4 is blocked, and over IPv6 too unless `six`. */
    private fun blocked(args: List<String>, six: Boolean) = when {
        "--h2" !in args -> args
        "-6" in args && six -> args.map { if (it == "-6") "-4" else it }
        else -> listOf("--version")
    }

    @Before
    fun setUp() {
        assumeTrue("set BRIDGE_AETHER to Aether's program", aether != null)
        val libs = File(context.filesDir, "libs").apply { mkdirs() }
        File(aether!!).copyTo(File(libs, "libaether.so"))
        context.applicationInfo.nativeLibraryDir = libs.path
        // A short list, so a run takes a minute or two.
        dir.mkdirs()
        File(dir, SniList.FILE).writeText(SniList.parse(File("src/main/assets/${SniList.ASSET}").readText()).take(30).joinToString("\n"))
    }

    @After
    fun showLog() {
        if (aether != null) println(log.readLines().filter { !it.startsWith("[") }.joinToString("\n"))
    }

    @Test
    fun `names are found, and one of the user's own is tested and picked`() {
        val found = runner().findNames()
        assertTrue("$found", found.names > 0)
        val names = runner().names()
        assertTrue("$names", names.current in names.working && names.current in names.took)
        assertEquals(WarpRunner.Tried.Works, runner().tryName("www.gsmarena.com"))
        assertEquals("www.gsmarena.com", runner().names().sni)
    }

    @Test
    fun `where only IPv6 gets through, names are found over it and Free WARP connects that way`() {
        val network = WarpRunner.Network(nowhere, Warp.FINDER_ADDRESS, { true }) { blocked(it, six = true) }
        val found = runner(network).findNames()
        assertTrue("$found", found.names > 0)
        val names = runner().names()
        assertEquals(names.working.toSet(), names.ipv6)
        val tunnel = runner(network)
        try {
            assertTrue(Net.pingThroughSocks(tunnel.start(Warp.FASTEST, {}, {})))
            assertTrue(log.readText().contains("found clean over IPv6"))
        } finally {
            tunnel.stop()
        }
        assertEquals(WarpRunner.Tried.Works, runner(network).tryName("www.gsmarena.com"))
        assertTrue("www.gsmarena.com" in runner().names().ipv6)
    }

    @Test
    fun `where only HTTP 3 gets through, the finder says so and blames no name`() {
        val network = WarpRunner.Network(nowhere, nowhere, { true }) { blocked(it, six = false) }
        assertEquals(WarpRunner.Found(0, true), runner(network).findNames())
        assertEquals(emptyMap<String, Long>(), runner().names().cut)
        assertEquals(WarpRunner.Tried.NotServed, runner(network).tryName("www.gsmarena.com"))
    }
}
