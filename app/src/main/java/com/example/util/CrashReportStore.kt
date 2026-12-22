package com.example.util

import android.content.Context
import com.example.vpn.VpnRuntimeState
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Captures uncaught Java/Kotlin exceptions in both the UI process and the isolated `:vpn` process
 * into a small local file so the user can inspect and copy the exact crash report on next launch.
 */
object CrashReportStore {
    private const val CRASH_FILE_NAME = "vbpn_last_crash.txt"

    @Volatile
    private var installed = false

    fun installUncaughtHandler(context: Context, processName: String) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stackLines = sw.toString().lineSequence().take(28).joinToString("\n")
                val report = buildString {
                    appendLine("Time: $ts")
                    appendLine("Process: $processName")
                    appendLine("Thread: ${thread.name}")
                    appendLine("Error: ${throwable.javaClass.name}: ${throwable.message.orEmpty()}")
                    appendLine(stackLines)
                }
                val sanitizedReport = VpnRuntimeState.sanitizeLogMessage(report)
                val target = File(appContext.filesDir, CRASH_FILE_NAME)
                target.writeText(sanitizedReport, Charsets.UTF_8)
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun readCrashReport(context: Context): String? {
        return runCatching {
            val file = File(context.applicationContext.filesDir, CRASH_FILE_NAME)
            if (file.isFile && file.length() > 0L) {
                file.readText(Charsets.UTF_8).trim().takeIf { it.isNotBlank() }
            } else {
                null
            }
        }.getOrNull()
    }

    fun clearCrashReport(context: Context) {
        runCatching {
            File(context.applicationContext.filesDir, CRASH_FILE_NAME).delete()
        }
    }
}
