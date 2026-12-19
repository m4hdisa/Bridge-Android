package io.github.m4hdisa.bridge

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.Writer

/**
 * Proton VPN with the user's own Proton account (the free plan is enough), through Bridge's own
 * libproton.so (native/proton): it signs in, keeps the session and this phone's WireGuard key in
 * the app's private folder, and opens Proton's WireGuard servers as a local SOCKS port. Bridge never
 * keeps the password: it goes to the program once, on its input, and only the session stays.
 * Not made, sponsored or endorsed by Proton AG.
 */
object Proton {
    fun exe(context: Context) = File(context.applicationInfo.nativeLibraryDir, "libproton.so")

    fun dir(context: Context) = File(context.filesDir, "free/proton").also { it.mkdirs() }

    private fun userFile(context: Context) = File(dir(context), "bridge-user.txt")

    /** The account signed in, or null. */
    fun user(context: Context): String? = userFile(context).takeIf { File(dir(context), "session.json").exists() }?.let { runCatching { it.readText().trim() }.getOrNull() }?.ifEmpty { null }

    /** Where signing in stands, for the Servers page. */
    sealed interface Step {
        data object Idle : Step
        data object Working : Step
        data object NeedCode : Step
        data class NeedCheck(val url: String) : Step
        data class Failed(val why: String) : Step
    }

    fun start(context: Context, args: List<String>): Process {
        val builder = ProcessBuilder(listOf(exe(context).path) + args + listOf("--data", dir(context).path)).directory(dir(context)).redirectErrorStream(true)
        builder.environment()["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
        builder.environment()["HOME"] = dir(context).path
        builder.environment()["TMPDIR"] = context.cacheDir.path
        return builder.start()
    }

    /** One sign-in: the program asks for a code or Proton's check when it needs one. */
    class Login(private val context: Context, user: String, password: String, private val onStep: (Step, String?) -> Unit) {
        private val process = start(context, listOf("login"))
        private val input: Writer = process.outputStream.bufferedWriter()

        init {
            write(user.trim())
            write(password)
            Thread {
                var last = ""
                var done = false
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            val t = line.removePrefix("BRIDGE-PROTON ")
                            if (t == line) { if (line.isNotBlank()) last = line.take(200); return@forEach }
                            when {
                                t == "CODE" -> onStep(Step.NeedCode, null)
                                t.startsWith("CHECK ") -> onStep(Step.NeedCheck(t.removePrefix("CHECK ")), null)
                                t.startsWith("OK ") -> {
                                    done = true
                                    val who = runCatching { JSONObject(t.removePrefix("OK ")).optString("user") }.getOrNull()?.ifEmpty { null } ?: user.trim()
                                    runCatching { userFile(context).writeText(who) }
                                    onStep(Step.Idle, who)
                                }
                                t.startsWith("ERROR ") -> { done = true; onStep(Step.Failed(t.removePrefix("ERROR ")), null) }
                            }
                        }
                    }
                }
                if (!done) onStep(Step.Failed(last.ifEmpty { "Proton's sign-in stopped" }), null)
            }.apply { isDaemon = true }.start()
        }

        private fun write(line: String) = runCatching {
            input.write(line + "\n")
            input.flush()
        }

        /** The code from the authenticator app. */
        fun code(code: String) = write(code.trim())

        /** Proton's check was passed: its token and the kind of check. */
        fun checked(token: String, type: String) = write("$token $type")

        fun cancel() = process.destroy()
    }

    fun signOut(context: Context) {
        runCatching {
            val p = start(context, listOf("logout"))
            p.inputStream.bufferedReader().readText()
        }
        File(dir(context), "session.json").delete()
        File(dir(context), "key.json").delete()
        userFile(context).delete()
        File(context.filesDir, "free/bridge-places-proton.json").delete()
    }

    /** The countries this account can use, as the other networks' places. */
    fun places(context: Context): List<FreePlace> {
        val p = start(context, listOf("places"))
        val out = p.inputStream.bufferedReader().readText()
        val line = out.lines().firstOrNull { it.startsWith("BRIDGE-PROTON PLACES ") } ?: run {
            val why = out.lines().firstOrNull { it.startsWith("BRIDGE-PROTON ERROR ") }?.removePrefix("BRIDGE-PROTON ERROR ")
            throw IOException(why ?: "Proton gave no countries")
        }
        val a = org.json.JSONArray(line.removePrefix("BRIDGE-PROTON PLACES "))
        runCatching { File(context.filesDir, "free/bridge-places-proton.json").writeText(a.toString()) }
        return (0 until a.length()).map { a.getJSONObject(it) }.map { FreePlace(it.getString("code"), it.optString("country").ifEmpty { null }?.uppercase(), it.optString("name")) }
    }
}
