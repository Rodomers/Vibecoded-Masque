package com.example

import android.app.Application
import com.example.core.MasqueCoreEngine
import com.example.core.MasqueCoreRegistry
import com.example.data.local.MasqueDatabase
import com.example.data.local.MasquePreferences
import com.example.data.repository.CoreUpdateChecker
import com.example.data.repository.MasqueRepository
import com.example.data.model.LogLevel
import com.example.data.subscription.SubscriptionFetcher
import com.example.data.subscription.SubscriptionScheduler
import com.example.vpn.VpnCrashLoopGuard
import com.example.vpn.VpnQuickSettingsTileService
import com.example.vpn.VpnRuntimeState
import com.example.widget.VpnWidgetUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MasqueVpnApp : Application() {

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
        VpnRuntimeState.init(this) { ctx ->
            VpnQuickSettingsTileService.requestSync(ctx)
            VpnWidgetUpdater.updateAll(ctx)
        }
        database = MasqueDatabase.getInstance(this)
        preferences = MasquePreferences(this)
        coreEngine = MasqueCoreRegistry.createActiveEngine(this)
        repository = MasqueRepository(
            database = database,
            preferences = preferences,
            subscriptionFetcher = SubscriptionFetcher(),
            subscriptionScheduler = SubscriptionScheduler(this),
            coreUpdateChecker = CoreUpdateChecker()
        )
        // If the previous process died inside native JNI code, immediately disable auto-restore
        // so the user can always open VbPN safely and switch profiles or cores.
        if (VpnCrashLoopGuard.hasUncleanNativeCrash(this)) {
            val crashed = VpnCrashLoopGuard.consumeUncleanNativeCrash(this) ?: "VPN"
            VpnRuntimeState.appendLog(
                LogLevel.ERROR,
                "Предыдущий запуск $crashed завершился аварийно — автоподключение сброшено для безопасного входа."
            )
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { repository.setShouldRestoreVpn(false) }
            }
        }
    }
}
