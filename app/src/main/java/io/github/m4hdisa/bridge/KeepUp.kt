package io.github.m4hdisa.bridge

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * Keeps the connection when Bridge's window is closed. The VPN runs in a foreground service, which
 * Android leaves alone, but many phones' own battery savers end it all the same: Bridge then comes
 * back by itself where Android lets it (see BridgeVpnService.onStartCommand), and the user can have
 * the phone leave Bridge out of its battery saver.
 */
object KeepUp {
    /** A connection that lasted this long is worth bringing back. */
    const val PROVEN_MS = 60_000L

    /** Only good until the phone restarts or Bridge is updated: both end Bridge too, and neither is the battery saver. */
    private fun mark(context: Context): String {
        val boot = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0) }.getOrDefault(0)
        return "$boot|${BuildConfig.VERSION_CODE}"
    }

    fun proven(context: Context) {
        Store(context).upMark = mark(context)
    }

    fun ended(context: Context) {
        Store(context).upMark = null
    }

    /** A proven connection was up when the process that ran it ended. Asked only while none is up. */
    fun wasCut(context: Context): Boolean = Store(context).upMark == mark(context)

    fun isAllowed(context: Context): Boolean =
        runCatching { context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)

    /** Android's own question; when Bridge is allowed already, its page in the phone's settings, where that can be changed. */
    @SuppressLint("BatteryLife")
    fun ask(context: Context) {
        val self = Uri.parse("package:${context.packageName}")
        val pages = if (isAllowed(context)) {
            listOf(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self))
        } else {
            listOf(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, self), Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self))
        }
        // Some phones leave one of these out.
        pages.any { page -> runCatching { context.startActivity(page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess }
    }

    /** Why Android says the last process ended, for the log. */
    fun reason(context: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "no reason known"
        return runCatching {
            val last = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() ?: return "no reason known"
            "reason ${last.reason}, ${last.description ?: "no details"}"
        }.getOrDefault("no reason known")
    }
}
