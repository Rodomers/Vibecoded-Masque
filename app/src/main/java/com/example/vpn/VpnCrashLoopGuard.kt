package com.example.vpn

import android.content.Context

/**
 * Synchronous crash-loop circuit breaker persisted via SharedPreferences.commit()
 * right before invoking native VPN cores (`libam-go.so`, `libgojni.so`).
 *
 * If a native core crashes the Linux process (SIGSEGV/SIGABRT/Go panic) before
 * connecting cleanly, the `in_flight` marker remains on disk. On the next process start,
 * `MasqueVpnApp`, `MasqueVpnService`, and `VpnBootReceiver` all see the crash marker
 * (without any race condition via [trippedInThisProcess]) and refuse to auto-start VPN
 * so the user can NEVER be locked out of the app in a crash loop.
 */
object VpnCrashLoopGuard {
    private const val PREFS_NAME = "vbpn_crash_guard"
    private const val KEY_IN_FLIGHT = "native_start_in_flight"
    private const val KEY_PROTOCOL = "native_start_protocol"
    private const val KEY_PROFILE_NAME = "native_start_profile_name"
    private const val KEY_TIMESTAMP = "native_start_ts"

    // Only treat a stale marker as a crash if it was set within the last 10 minutes
    private const val MAX_STALE_MS = 10 * 60 * 1000L

    @Volatile
    private var trippedInThisProcess: Boolean = false

    @Volatile
    private var lastTrippedSummary: String? = null

    fun markNativeStartAttempt(context: Context, protocolName: String, profileName: String) {
        trippedInThisProcess = false
        lastTrippedSummary = null
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_IN_FLIGHT, true)
                .putString(KEY_PROTOCOL, protocolName)
                .putString(KEY_PROFILE_NAME, profileName)
                .putLong(KEY_TIMESTAMP, System.currentTimeMillis())
                .commit() // MUST be synchronous before touching native JNI
        }
    }

    fun clearInFlight(context: Context) {
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_IN_FLIGHT, false)
                .commit()
        }
    }

    fun resetProcessTrip() {
        trippedInThisProcess = false
        lastTrippedSummary = null
    }

    fun hasUncleanNativeCrash(context: Context): Boolean {
        if (trippedInThisProcess) return true
        return runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_IN_FLIGHT, false)) return@runCatching false
            val ts = prefs.getLong(KEY_TIMESTAMP, 0L)
            (System.currentTimeMillis() - ts) in 0..MAX_STALE_MS
        }.getOrDefault(false)
    }

    /**
     * Checks whether the previous process died during native core startup and clears the disk marker.
     * Also latches [trippedInThisProcess] so any subsequent component in the same cold start
     * (e.g. MasqueVpnService right after MasqueVpnApp.onCreate) also sees the crash without races.
     */
    fun consumeUncleanNativeCrash(context: Context): String? {
        if (trippedInThisProcess) return lastTrippedSummary ?: "VPN"
        return runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_IN_FLIGHT, false)) return@runCatching null
            val ts = prefs.getLong(KEY_TIMESTAMP, 0L)
            val proto = prefs.getString(KEY_PROTOCOL, "VPN").orEmpty()
            val name = prefs.getString(KEY_PROFILE_NAME, "").orEmpty()
            prefs.edit().putBoolean(KEY_IN_FLIGHT, false).commit()
            if ((System.currentTimeMillis() - ts) in 0..MAX_STALE_MS) {
                val summary = if (name.isNotBlank()) "$proto ($name)" else proto
                trippedInThisProcess = true
                lastTrippedSummary = summary
                summary
            } else {
                null
            }
        }.getOrNull()
    }
}
