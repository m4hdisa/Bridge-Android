package io.github.m4hdisa.bridge

import android.content.Context
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate

/**
 * Where the Go programs Bridge runs (Firefox VPN's core, Aether, Xray, Proton, the free ways) find the
 * certificates they trust. Go looks in Linux folders; on Android they are in /system/etc/security/cacerts,
 * which newer Android (14 and up) no longer updates: the current list is in the Conscrypt APEX. A program
 * missing a newer root fails with "certificate signed by unknown authority" (Firefox VPN's proxy on a
 * Poco X3 Pro). So the phone's own system roots, as Android itself trusts them, go in one file too.
 * Certificates the user added by hand are left out: those are how a network reads encrypted traffic.
 */
object CaCerts {
    private const val SYSTEM = "/system/etc/security/cacerts"
    private const val APEX = "/apex/com.android.conscrypt/cacerts"
    private const val FILE = "ca-roots.pem"
    private const val MAX_AGE_MS = 24 * 3600_000L

    /** Sets SSL_CERT_FILE and SSL_CERT_DIR for a program about to start. */
    fun apply(context: Context, env: MutableMap<String, String>) {
        env["SSL_CERT_DIR"] = listOf(APEX, SYSTEM).filter { File(it).isDirectory }.ifEmpty { listOf(SYSTEM) }.joinToString(":")
        file(context)?.let { env["SSL_CERT_FILE"] = it.path }
    }

    @Synchronized
    private fun file(context: Context): File? = runCatching {
        val out = File(context.filesDir, FILE)
        if (out.length() > 0 && System.currentTimeMillis() - out.lastModified() < MAX_AGE_MS) return out
        val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        val text = StringBuilder()
        var n = 0
        for (alias in store.aliases()) {
            if (!alias.startsWith("system:")) continue
            val cert = store.getCertificate(alias) as? X509Certificate ?: continue
            text.append("-----BEGIN CERTIFICATE-----\n")
            text.append(Base64.encodeToString(cert.encoded, Base64.NO_WRAP).chunked(64).joinToString("\n"))
            text.append("\n-----END CERTIFICATE-----\n")
            n++
        }
        if (n == 0) return null
        val tmp = File(context.filesDir, "$FILE.tmp")
        tmp.writeText(text.toString())
        tmp.renameTo(out)
        out
    }.getOrNull()
}
