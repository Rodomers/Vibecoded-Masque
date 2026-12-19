package com.example

import android.app.Application
import com.example.core.MasqueCoreEngine
import com.example.core.MasqueCoreRegistry
import com.example.data.local.MasqueDatabase
import com.example.data.local.MasquePreferences
import com.example.data.repository.CoreUpdateChecker
import com.example.data.repository.MasqueRepository
import com.example.data.subscription.SubscriptionFetcher
import com.example.data.subscription.SubscriptionScheduler
import com.example.vpn.VpnQuickSettingsTileService
import com.example.vpn.VpnRuntimeState
import com.example.widget.VpnWidgetUpdater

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
    }
}
