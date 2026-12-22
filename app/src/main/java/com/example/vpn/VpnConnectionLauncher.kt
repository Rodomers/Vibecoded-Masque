package com.example.vpn

import android.content.Context
import com.example.MasqueVpnApp
import com.example.core.GoNativeRuntimeGuard
import com.example.data.model.LogLevel
import com.example.data.model.VpnConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * UI-process coordinator that prepares the cross-process [VpnProcessIpc.StartPayload] from
 * Room/DataStore and launches or cleanly restarts the isolated `:vpn` process when switching
 * between incompatible Go native runtimes (`libam-go.so` <-> `libgojni.so`).
 */
object VpnConnectionLauncher {

    private val launcherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var activeLaunchJob: Job? = null

    fun startConnect(context: Context, requestedProfileId: Long = -1L) {
        val appContext = context.applicationContext
        val app = appContext as? MasqueVpnApp ?: return
        activeLaunchJob?.cancel()
        activeLaunchJob = launcherScope.launch {
            val repository = app.repository
            val profile = if (requestedProfileId > 0L) {
                repository.getProfileById(requestedProfileId)
            } else {
                repository.getActiveProfileNow()
            }

            if (profile == null) {
                runCatching { repository.setShouldRestoreVpn(false) }
                VpnRuntimeState.setState(
                    VpnConnectionState.ERROR,
                    error = "Не выбран VPN-профиль для подключения"
                )
                VpnRuntimeState.appendLog(LogLevel.ERROR, "Подключение отменено: нет активного профиля")
                return@launch
            }

            val settings = repository.getCoreSettingsNow()
            val splitMode = repository.getSplitTunnelModeNow()
            val splitPackages = repository.getSelectedSplitPackagesNow()
            val coreProfile = profile.toCoreProfile()

            VpnProcessIpc.writeStartPayload(
                appContext,
                VpnProcessIpc.StartPayload(
                    profileId = profile.id,
                    profile = coreProfile,
                    settings = settings,
                    splitMode = splitMode,
                    splitPackages = splitPackages
                )
            )
            // Keep shouldRestoreVpn false until the tunnel confirms CONNECTED
            runCatching { repository.setShouldRestoreVpn(false) }
            VpnCrashLoopGuard.resetProcessTrip()
            VpnRuntimeState.setState(VpnConnectionState.CONNECTING, profile.name)

            val neededFamily = VpnProcessIpc.requiredGoFamilyForProfile(coreProfile, settings)
            val loadedFamily = VpnRuntimeState.loadedGoRuntimeFamily.value
            val vpnAlive = VpnProcessIpc.isVpnProcessAlive(appContext)

            if (vpnAlive &&
                loadedFamily != GoNativeRuntimeGuard.GoRuntimeFamily.NONE &&
                neededFamily != GoNativeRuntimeGuard.GoRuntimeFamily.NONE &&
                loadedFamily != neededFamily
            ) {
                VpnRuntimeState.appendLog(
                    LogLevel.INFO,
                    "Смена нативного Go-ядра (${loadedFamily.label} → ${neededFamily.label}) — перезапуск изолированного VPN-процесса…"
                )
                MasqueVpnService.requestStopAndExitForSwitch(appContext, profile.id)
                waitForVpnProcessExit(appContext, maxWaitMs = 1_600L)
                VpnRuntimeState.onVpnProcessExitedForSwitch()
            }

            MasqueVpnService.startConnect(appContext, profile.id)
        }
    }

    fun handleCoreSwitchReadyFromVpn(context: Context, pendingProfileId: Long) {
        val appContext = context.applicationContext
        activeLaunchJob?.cancel()
        activeLaunchJob = launcherScope.launch {
            waitForVpnProcessExit(appContext, maxWaitMs = 1_600L)
            VpnRuntimeState.onVpnProcessExitedForSwitch()
            MasqueVpnService.startConnect(appContext, pendingProfileId)
        }
    }

    /**
     * Rewrites `vpn_start_payload.json` with the latest DataStore/Room settings without interrupting
     * an active tunnel, so any background auto-reconnect or service restore picks up new settings.
     */
    fun syncStartPayloadOnDisk(context: Context) {
        val appContext = context.applicationContext
        val app = appContext as? MasqueVpnApp ?: return
        launcherScope.launch {
            val repository = app.repository
            val profile = repository.getActiveProfileNow() ?: return@launch
            val settings = repository.getCoreSettingsNow()
            val splitMode = repository.getSplitTunnelModeNow()
            val splitPackages = repository.getSelectedSplitPackagesNow()
            VpnProcessIpc.writeStartPayload(
                appContext,
                VpnProcessIpc.StartPayload(
                    profileId = profile.id,
                    profile = profile.toCoreProfile(),
                    settings = settings,
                    splitMode = splitMode,
                    splitPackages = splitPackages
                )
            )
        }
    }

    fun stopDisconnect(context: Context) {
        val appContext = context.applicationContext
        activeLaunchJob?.cancel()
        activeLaunchJob = null
        (appContext as? MasqueVpnApp)?.let { app ->
            launcherScope.launch {
                runCatching { app.repository.setShouldRestoreVpn(false) }
            }
        }
        MasqueVpnService.startDisconnect(appContext)
    }

    fun forceReset(context: Context) {
        val appContext = context.applicationContext
        activeLaunchJob?.cancel()
        activeLaunchJob = null
        (appContext as? MasqueVpnApp)?.let { app ->
            launcherScope.launch {
                runCatching { app.repository.setShouldRestoreVpn(false) }
            }
        }
        VpnRuntimeState.forceResetToDisconnected()
        MasqueVpnService.startDisconnect(appContext)
    }

    private suspend fun waitForVpnProcessExit(context: Context, maxWaitMs: Long) {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            if (!VpnProcessIpc.isVpnProcessAlive(context)) {
                delay(120L) // Brief kernel teardown grace window before spawning fresh :vpn
                return
            }
            delay(80L)
        }
    }
}
