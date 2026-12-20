package com.example

import android.app.Application
import com.example.core.MasqueCoreEngine
import com.example.core.MasqueCoreRegistry
import com.example.data.local.MasqueDatabase
import com.example.data.local.MasquePreferences
import com.example.data.model.LogLevel
import com.example.data.model.VpnConnectionState
import com.example.data.repository.CoreUpdateChecker
import com.example.data.repository.MasqueRepository
import com.example.data.subscription.SubscriptionFetcher
import com.example.data.subscription.SubscriptionScheduler
import com.example.util.CrashReportStore
import com.example.vpn.VpnConnectionLauncher
import com.example.vpn.VpnCrashLoopGuard
import com.example.vpn.VpnProcessIpc
import com.example.vpn.VpnQuickSettingsTileService
import com.example.vpn.VpnRuntimeState
import com.example.widget.VpnWidgetUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MasqueVpnApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var database: MasqueDatabase
        private set

    lateinit var preferences: MasquePreferences
        private set

    lateinit var coreEngine: MasqueCoreEngine
        private set

    lateinit var repository: MasqueRepository
        private set

    override fun onCreate() {
        super.onCreate()
        val processName = VpnProcessIpc.getCurrentProcessName(this)
        CrashReportStore.installUncaughtHandler(this, processName)

        // Core registry never triggers native JNI static initializers (Class.forName(..., false, ...))
        coreEngine = MasqueCoreRegistry.createActiveEngine(
            context = this,
            singBoxAarName = BuildConfig.SINGBOX_AAR_NAME,
            singBoxBundledVersion = BuildConfig.SINGBOX_BUNDLED_VERSION,
            xrayAarName = BuildConfig.XRAY_AAR_NAME,
            xrayBundledVersion = BuildConfig.XRAY_BUNDLED_VERSION,
            xraySkippedAarName = BuildConfig.XRAY_SKIPPED_AAR_NAME,
            singBoxSkippedAarName = BuildConfig.SINGBOX_SKIPPED_AAR_NAME
        )

        // Isolated `:vpn` process: NEVER open Room DB, DataStore, WorkManager, or UI widgets here!
        if (VpnProcessIpc.isVpnProcess(this)) {
            return
        }

        database = MasqueDatabase.getInstance(this)
        preferences = MasquePreferences(this)
        repository = MasqueRepository(
            database = database,
            preferences = preferences,
            subscriptionFetcher = SubscriptionFetcher(),
            subscriptionScheduler = SubscriptionScheduler(this),
            coreUpdateChecker = CoreUpdateChecker(this)
        )

        VpnRuntimeState.init(
            context = this,
            onExternalUiSync = { ctx ->
                VpnQuickSettingsTileService.requestSync(ctx)
                VpnWidgetUpdater.updateAll(ctx)
                val state = VpnRuntimeState.connectionState.value
                if (state == VpnConnectionState.CONNECTED) {
                    appScope.launch { runCatching { repository.setShouldRestoreVpn(true) } }
                } else if (state == VpnConnectionState.ERROR) {
                    appScope.launch { runCatching { repository.setShouldRestoreVpn(false) } }
                }
            },
            onCoreSwitchReady = { ctx, pendingProfileId ->
                VpnConnectionLauncher.handleCoreSwitchReadyFromVpn(ctx, pendingProfileId)
            }
        )

        // If the previous `:vpn` process died inside native JNI code, disable auto-restore
        // so the user can always open VbPN safely and switch profiles or cores.
        if (VpnCrashLoopGuard.hasUncleanNativeCrash(this)) {
            val crashed = VpnCrashLoopGuard.consumeUncleanNativeCrash(this) ?: "VPN"
            VpnRuntimeState.appendLog(
                LogLevel.ERROR,
                "Предыдущий запуск $crashed завершился аварийно — автоподключение сброшено для безопасного входа."
            )
            appScope.launch {
                runCatching { repository.setShouldRestoreVpn(false) }
            }
        }
    }
}
