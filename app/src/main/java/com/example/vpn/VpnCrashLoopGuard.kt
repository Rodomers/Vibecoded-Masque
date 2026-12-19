package com.example.vpn

import android.content.Context
import java.io.File
import java.io.FileOutputStream

/**
 * Cross-process synchronous crash-loop circuit breaker persisted to a dedicated file
 * right before invoking native VPN cores (`libam-go.so`, `libgojni.so`).
 *
 * Uses a plain file (not SharedPreferences) so both the isolated `:vpn` process
 * and the main UI process always observe the exact same ground truth without
 * per-process SharedPreferences caching races.
 */
object VpnCrashLoopGuard {
    private const val MARKER_FILE_NAME = "vbpn_native_inflight.txt"

    // Only treat a stale marker as a crash if it was set within the last 10 minutes
    private const val MAX_STALE_MS = 10 * 60 * 1000L

    @Volatile
    private var trippedInThisProcess: Boolean = false

    @Volatile
    private var lastTrippedSummary: String? = null

    private fun markerFile(context: Context): File =
        File(context.applicationContext.filesDir, MARKER_FILE_NAME)

    fun markNativeStartAttempt(context: Context, protocolName: String, profileName: String) {
        trippedInThisProcess = false
        lastTrippedSummary = null
        runCatching {
            val file = markerFile(context)
            file.parentFile?.mkdirs()
            val safeProto = protocolName.replace("|", "/").replace("\n", " ")
            val safeName = profileName.replace("|", "/").replace("\n", " ")
            val line = "${System.currentTimeMillis()}|$safeProto|$safeName"
            FileOutputStream(file).use { out ->
                out.write(line.toByteArray(Charsets.UTF_8))
                out.flush()
                runCatching { out.fd.sync() }
            }
        }
    }

    fun clearInFlight(context: Context) {
        runCatching {
            markerFile(context).delete()
        }
    }

    fun resetProcessTrip() {
        trippedInThisProcess = false
        lastTrippedSummary = null
    }

    fun hasUncleanNativeCrash(context: Context): Boolean {
        if (trippedInThisProcess) return true
        return readActiveMarker(context) != null
    }

    /**
     * Checks whether the `:vpn` process died during native core startup and clears the disk marker.
     * Also latches [trippedInThisProcess] so subsequent components in the same start see the trip.
     */
    fun consumeUncleanNativeCrash(context: Context): String? {
        if (trippedInThisProcess) return lastTrippedSummary ?: "VPN"
        val summary = readActiveMarker(context) ?: return null
        clearInFlight(context)
        trippedInThisProcess = true
        lastTrippedSummary = summary
        return summary
    }

    private fun readActiveMarker(context: Context): String? {
        return runCatching {
            val file = markerFile(context)
            if (!file.isFile) return@runCatching null
            val raw = file.readText(Charsets.UTF_8).trim()
            val parts = raw.split("|", limit = 3)
            val ts = parts.getOrNull(0)?.toLongOrNull() ?: return@runCatching null
            if ((System.currentTimeMillis() - ts) !in 0..MAX_STALE_MS) {
                file.delete()
                return@runCatching null
            }
            val proto = parts.getOrNull(1).orEmpty().ifBlank { "VPN" }
            val name = parts.getOrNull(2).orEmpty()
            if (name.isNotBlank()) "$proto ($name)" else proto
        }.getOrNull()
    }
}
