package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.data.model.CongestionControl
import com.example.data.model.CoreBackendMode
import com.example.data.model.CoreSettings
import com.example.data.model.SplitTunnelMode
import com.example.data.model.ThemeMode
import com.example.data.model.TransportMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.masqueDataStore: DataStore<Preferences> by preferencesDataStore(name = "masque_prefs")

class MasquePreferences(private val context: Context) {

    private object Keys {
        val ACTIVE_PROFILE_ID = longPreferencesKey("active_profile_id")
        val SPLIT_MODE = stringPreferencesKey("split_mode")
        val CORE_BACKEND_MODE = stringPreferencesKey("core_backend_mode")
        val TRANSPORT_MODE = stringPreferencesKey("transport_mode")
        val MTU = intPreferencesKey("mtu")
        val CONGESTION = stringPreferencesKey("congestion")
        val DNS_SERVERS = stringPreferencesKey("dns_servers")
        val ENABLE_ECH = booleanPreferencesKey("enable_ech")
        val ENABLE_IPV6 = booleanPreferencesKey("enable_ipv6")
        val AUTO_RECONNECT = booleanPreferencesKey("auto_reconnect")
        val AUTO_START_ON_BOOT = booleanPreferencesKey("auto_start_on_boot")
        val SHOULD_RESTORE_VPN = booleanPreferencesKey("should_restore_vpn")
        val UPSTREAM_CORE_REPO = stringPreferencesKey("upstream_core_repo")
        val THEME_MODE = stringPreferencesKey("theme_mode")
    }

    val themeMode: Flow<ThemeMode> = context.masqueDataStore.data.map { prefs ->
        ThemeMode.fromCode(prefs[Keys.THEME_MODE])
    }

    val activeProfileId: Flow<Long?> = context.masqueDataStore.data.map { prefs ->
        prefs[Keys.ACTIVE_PROFILE_ID]?.takeIf { it > 0L }
    }

    val splitTunnelMode: Flow<SplitTunnelMode> = context.masqueDataStore.data.map { prefs ->
        SplitTunnelMode.fromCode(prefs[Keys.SPLIT_MODE])
    }

    val coreSettings: Flow<CoreSettings> = context.masqueDataStore.data.map { prefs ->
        CoreSettings(
            coreBackendMode = CoreBackendMode.fromCode(prefs[Keys.CORE_BACKEND_MODE]),
            transportMode = TransportMode.fromCode(prefs[Keys.TRANSPORT_MODE]),
            mtu = (prefs[Keys.MTU] ?: 1280).coerceIn(1200, 1500),
            congestionControl = CongestionControl.fromCode(prefs[Keys.CONGESTION]),
            dnsServers = prefs[Keys.DNS_SERVERS]?.ifBlank { "1.1.1.1, 9.9.9.9" } ?: "1.1.1.1, 9.9.9.9",
            enableEch = prefs[Keys.ENABLE_ECH] ?: true,
            enableIpv6 = prefs[Keys.ENABLE_IPV6] ?: false,
            autoReconnect = prefs[Keys.AUTO_RECONNECT] ?: true,
            autoStartOnBoot = prefs[Keys.AUTO_START_ON_BOOT] ?: false,
            upstreamCoreRepo = prefs[Keys.UPSTREAM_CORE_REPO]
                ?.trim()
                ?.takeIf { it.isNotBlank() && !it.equals("tianfie/masque-vpn-mvp", ignoreCase = true) }
                ?: "Next1971/masque-vpn"
        )
    }

    suspend fun setActiveProfileId(id: Long?) {
        context.masqueDataStore.edit { prefs ->
            if (id == null || id <= 0L) {
                prefs.remove(Keys.ACTIVE_PROFILE_ID)
            } else {
                prefs[Keys.ACTIVE_PROFILE_ID] = id
            }
        }
    }

    suspend fun getActiveProfileIdNow(): Long? = activeProfileId.first()

    suspend fun setSplitTunnelMode(mode: SplitTunnelMode) {
        context.masqueDataStore.edit { it[Keys.SPLIT_MODE] = mode.code }
    }

    suspend fun getSplitTunnelModeNow(): SplitTunnelMode = splitTunnelMode.first()

    suspend fun updateCoreSettings(transform: (CoreSettings) -> CoreSettings) {
        val current = coreSettings.first()
        val updated = transform(current)
        context.masqueDataStore.edit { prefs ->
            prefs[Keys.CORE_BACKEND_MODE] = updated.coreBackendMode.code
            prefs[Keys.TRANSPORT_MODE] = updated.transportMode.code
            prefs[Keys.MTU] = updated.mtu.coerceIn(1200, 1500)
            prefs[Keys.CONGESTION] = updated.congestionControl.code
            prefs[Keys.DNS_SERVERS] = updated.dnsServers.trim()
            prefs[Keys.ENABLE_ECH] = updated.enableEch
            prefs[Keys.ENABLE_IPV6] = updated.enableIpv6
            prefs[Keys.AUTO_RECONNECT] = updated.autoReconnect
            prefs[Keys.AUTO_START_ON_BOOT] = updated.autoStartOnBoot
            prefs[Keys.UPSTREAM_CORE_REPO] = updated.upstreamCoreRepo.trim().ifBlank { "Next1971/masque-vpn" }
        }
    }

    suspend fun getCoreSettingsNow(): CoreSettings = coreSettings.first()

    suspend fun setShouldRestoreVpn(shouldRestore: Boolean) {
        context.masqueDataStore.edit { it[Keys.SHOULD_RESTORE_VPN] = shouldRestore }
    }

    suspend fun getShouldRestoreVpnNow(): Boolean =
        context.masqueDataStore.data.map { it[Keys.SHOULD_RESTORE_VPN] ?: false }.first()

    suspend fun setThemeMode(mode: ThemeMode) {
        context.masqueDataStore.edit { it[Keys.THEME_MODE] = mode.code }
    }
}
