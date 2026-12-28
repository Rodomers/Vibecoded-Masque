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
import com.example.data.model.MasqueEngineMode
import com.example.data.model.SingBoxLogLevel
import com.example.data.model.SingBoxTunStack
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
        val MASQUE_ENGINE_MODE = stringPreferencesKey("masque_engine_mode")
        val TRANSPORT_MODE = stringPreferencesKey("transport_mode")
        val MTU = intPreferencesKey("mtu")
        val CONGESTION = stringPreferencesKey("congestion")
        val DNS_SERVERS = stringPreferencesKey("dns_servers")
        val ENABLE_ECH = booleanPreferencesKey("enable_ech")
        val ENABLE_IPV6 = booleanPreferencesKey("enable_ipv6")
        val AUTO_RECONNECT = booleanPreferencesKey("auto_reconnect")
        val AUTO_START_ON_BOOT = booleanPreferencesKey("auto_start_on_boot")
        val BACKGROUND_WATCHDOG = booleanPreferencesKey("background_watchdog")
        val MASQUE_KEEPALIVE_SEC = intPreferencesKey("masque_keepalive_sec")
        val SINGBOX_TUN_STACK = stringPreferencesKey("singbox_tun_stack")
        val SINGBOX_TUN_STACK_EXPLICIT = booleanPreferencesKey("singbox_tun_stack_explicit")
        val SINGBOX_STRICT_ROUTE = booleanPreferencesKey("singbox_strict_route")
        val SINGBOX_SNIFFING = booleanPreferencesKey("singbox_sniffing")
        val SINGBOX_LOG_LEVEL = stringPreferencesKey("singbox_log_level")
        val SINGBOX_MUX_ENABLED = booleanPreferencesKey("singbox_mux_enabled")
        val AWG_KEEPALIVE_SEC = intPreferencesKey("awg_keepalive_sec")
        val AWG_OVERRIDE_PROFILE_MTU = booleanPreferencesKey("awg_override_profile_mtu")
        val AWG_OVERRIDE_PROFILE_DNS = booleanPreferencesKey("awg_override_profile_dns")
        val SHOULD_RESTORE_VPN = booleanPreferencesKey("should_restore_vpn")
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

    private fun parseCoreSettings(prefs: Preferences): CoreSettings = CoreSettings(
        coreBackendMode = CoreBackendMode.AUTO,
        mtu = (prefs[Keys.MTU] ?: 1280).coerceIn(1200, 1500),
        dnsServers = prefs[Keys.DNS_SERVERS]?.ifBlank { "1.1.1.1, 9.9.9.9" } ?: "1.1.1.1, 9.9.9.9",
        enableIpv6 = prefs[Keys.ENABLE_IPV6] ?: false,
        autoReconnect = prefs[Keys.AUTO_RECONNECT] ?: true,
        autoStartOnBoot = prefs[Keys.AUTO_START_ON_BOOT] ?: false,
        backgroundWatchdog = prefs[Keys.BACKGROUND_WATCHDOG] ?: true,
        masqueEngineMode = MasqueEngineMode.fromCode(prefs[Keys.MASQUE_ENGINE_MODE]),
        transportMode = TransportMode.fromCode(prefs[Keys.TRANSPORT_MODE]),
        congestionControl = CongestionControl.fromCode(prefs[Keys.CONGESTION]),
        enableEch = prefs[Keys.ENABLE_ECH] ?: true,
        masqueKeepaliveSec = (prefs[Keys.MASQUE_KEEPALIVE_SEC] ?: 20).coerceIn(10, 120),
        singBoxTunStack = run {
            val stored = prefs[Keys.SINGBOX_TUN_STACK]
            val isExplicit = prefs[Keys.SINGBOX_TUN_STACK_EXPLICIT] == true
            if (!isExplicit && (stored.isNullOrBlank() || stored.equals("mixed", ignoreCase = true))) {
                SingBoxTunStack.GVISOR
            } else {
                SingBoxTunStack.fromCode(stored)
            }
        },
        singBoxStrictRoute = prefs[Keys.SINGBOX_STRICT_ROUTE] ?: false,
        singBoxSniffing = prefs[Keys.SINGBOX_SNIFFING] ?: true,
        singBoxLogLevel = SingBoxLogLevel.fromCode(prefs[Keys.SINGBOX_LOG_LEVEL]),
        singBoxMuxEnabled = prefs[Keys.SINGBOX_MUX_ENABLED] ?: false,
        awgKeepaliveSec = (prefs[Keys.AWG_KEEPALIVE_SEC] ?: 25).coerceIn(0, 120),
        awgOverrideProfileMtu = prefs[Keys.AWG_OVERRIDE_PROFILE_MTU] ?: false,
        awgOverrideProfileDns = prefs[Keys.AWG_OVERRIDE_PROFILE_DNS] ?: false
    )

    val coreSettings: Flow<CoreSettings> = context.masqueDataStore.data.map(::parseCoreSettings)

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
        context.masqueDataStore.edit { prefs ->
            val current = parseCoreSettings(prefs)
            val updated = transform(current)
            prefs[Keys.CORE_BACKEND_MODE] = updated.coreBackendMode.code
            prefs[Keys.MASQUE_ENGINE_MODE] = updated.masqueEngineMode.code
            prefs[Keys.TRANSPORT_MODE] = updated.transportMode.code
            prefs[Keys.MTU] = updated.mtu.coerceIn(1200, 1500)
            prefs[Keys.CONGESTION] = updated.congestionControl.code
            prefs[Keys.DNS_SERVERS] = updated.dnsServers.trim()
            prefs[Keys.ENABLE_ECH] = updated.enableEch
            prefs[Keys.ENABLE_IPV6] = updated.enableIpv6
            prefs[Keys.AUTO_RECONNECT] = updated.autoReconnect
            prefs[Keys.AUTO_START_ON_BOOT] = updated.autoStartOnBoot
            prefs[Keys.BACKGROUND_WATCHDOG] = updated.backgroundWatchdog
            prefs[Keys.MASQUE_KEEPALIVE_SEC] = updated.masqueKeepaliveSec.coerceIn(10, 120)
            prefs[Keys.SINGBOX_TUN_STACK] = updated.singBoxTunStack.code
            if (updated.singBoxTunStack != current.singBoxTunStack) {
                prefs[Keys.SINGBOX_TUN_STACK_EXPLICIT] = true
            }
            prefs[Keys.SINGBOX_STRICT_ROUTE] = updated.singBoxStrictRoute
            prefs[Keys.SINGBOX_SNIFFING] = updated.singBoxSniffing
            prefs[Keys.SINGBOX_LOG_LEVEL] = updated.singBoxLogLevel.code
            prefs[Keys.SINGBOX_MUX_ENABLED] = updated.singBoxMuxEnabled
            prefs[Keys.AWG_KEEPALIVE_SEC] = updated.awgKeepaliveSec.coerceIn(0, 120)
            prefs[Keys.AWG_OVERRIDE_PROFILE_MTU] = updated.awgOverrideProfileMtu
            prefs[Keys.AWG_OVERRIDE_PROFILE_DNS] = updated.awgOverrideProfileDns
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
