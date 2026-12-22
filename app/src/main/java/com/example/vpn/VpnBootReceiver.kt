package com.example.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.example.MasqueVpnApp
import com.example.data.model.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Restores the active VPN tunnel automatically after device reboot or app update
 * when the user enabled "Auto-start on boot" and VPN consent was previously granted.
 */
class VpnBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val app = appContext as? MasqueVpnApp
        if (app == null) {
            pendingResult.finish()
            return
        }

        val bootScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        bootScope.launch {
            try {
                if (VpnCrashLoopGuard.hasUncleanNativeCrash(appContext)) {
                    VpnCrashLoopGuard.consumeUncleanNativeCrash(appContext)
                    runCatching { app.repository.setShouldRestoreVpn(false) }
                    VpnRuntimeState.appendLog(
                        LogLevel.WARN,
                        "Автозапуск VPN пропущен после предыдущего аварийного сбоя нативного ядра"
                    )
                    return@launch
                }

                val settings = app.repository.getCoreSettingsNow()
                val shouldRestore = app.repository.getShouldRestoreVpnNow()

                val wantsAutoStart = when (action) {
                    Intent.ACTION_BOOT_COMPLETED -> settings.autoStartOnBoot
                    Intent.ACTION_MY_PACKAGE_REPLACED -> settings.autoStartOnBoot || (settings.autoReconnect && shouldRestore)
                    else -> false
                }
                if (!wantsAutoStart) return@launch

                // Never launch consent Activity from background; only connect if Android VPN consent is already granted.
                val needsConsent = runCatching { VpnService.prepare(appContext) != null }.getOrDefault(true)
                if (needsConsent) {
                    VpnRuntimeState.appendLog(
                        LogLevel.WARN,
                        "Автозапуск после перезагрузки пропущен: требуется подтверждение VPN-разрешения в приложении"
                    )
                    return@launch
                }

                val activeProfile = app.repository.getActiveProfileNow() ?: return@launch
                VpnRuntimeState.appendLog(
                    LogLevel.INFO,
                    "Автовосстановление VPN после события $action (${activeProfile.name})"
                )
                VpnConnectionLauncher.startConnect(appContext, activeProfile.id)
            } finally {
                pendingResult.finish()
                bootScope.cancel()
            }
        }
    }
}
