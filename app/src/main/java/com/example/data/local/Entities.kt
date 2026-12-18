package com.example.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "subscriptions")
data class SubscriptionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val url: String,
    val autoUpdateEnabled: Boolean = true,
    /** Interval specified by the subscription itself (HTTP header, URL query, or payload metadata), in minutes. */
    val serverIntervalMinutes: Int? = null,
    /** Source of the active interval: http_header, url_param, payload_meta, manual_fallback. */
    val intervalSource: String = "manual_fallback",
    /** Fallback interval in minutes when subscription does not declare one (or override if enabled). */
    val fallbackIntervalMinutes: Int = 360,
    val overrideServerInterval: Boolean = false,
    val lastUpdatedMs: Long = 0L,
    val nextScheduledUpdateMs: Long = 0L,
    val lastSyncStatus: String = "Ожидание синхронизации",
    val lastSyncError: String? = null,
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    val totalBytes: Long? = null,
    val expireEpochSeconds: Long? = null,
    val supportUrl: String? = null,
    val webPageUrl: String? = null,
    val nodeCount: Int = 0
) {
    fun effectiveIntervalMinutes(): Int {
        val raw = if (!overrideServerInterval && serverIntervalMinutes != null && serverIntervalMinutes > 0) {
            serverIntervalMinutes
        } else {
            fallbackIntervalMinutes
        }
        return raw.coerceIn(15, 7 * 24 * 60)
    }
}

@Entity(
    tableName = "masque_profiles",
    foreignKeys = [
        ForeignKey(
            entity = SubscriptionEntity::class,
            parentColumns = ["id"],
            childColumns = ["subscriptionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["subscriptionId"])]
)
data class MasqueProfileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val subscriptionId: Long? = null,
    val stableKey: String,
    val name: String,
    val serverHost: String,
    val serverPort: Int = 443,
    val sni: String = "",
    val connectIpPath: String = "/.well-known/masque/ip/*/*/",
    val transport: String = "auto",
    val clientIpv4: String = "10.8.0.2/24",
    val clientIpv6: String = "",
    val mtu: Int = 1280,
    val dnsServers: String = "1.1.1.1, 9.9.9.9",
    val authUsername: String = "",
    val authToken: String = "",
    val alpn: String = "",
    val clientCertPem: String = "",
    val clientKeyPem: String = "",
    val caCertPem: String = "",
    val serverPublicKey: String = "",
    val echConfig: String = "",
    val insecureSkipVerify: Boolean = false,
    val rawConfigSource: String = "",
    val protocol: String = "masque",
    val protocolMetaJson: String = "",
    val lastPingMs: Long? = null,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val vpnProtocol: com.example.data.model.VpnProtocol
        get() = com.example.data.model.VpnProtocol.fromCode(protocol)

    val hasMtlsCredentials: Boolean
        get() = clientCertPem.isNotBlank() && clientKeyPem.isNotBlank()

    val hasBasicAuth: Boolean
        get() = authUsername.isNotBlank() && authToken.isNotBlank()

    val hasKeyMaterial: Boolean
        get() = hasMtlsCredentials || hasBasicAuth || clientKeyPem.isNotBlank() || authToken.isNotBlank() || serverPublicKey.isNotBlank()

    val hasEchConfig: Boolean
        get() = echConfig.isNotBlank()

    fun toCoreProfile(): com.example.core.VpnProfileSpec = com.example.core.VpnProfileSpec(
        stableKey = stableKey,
        name = name,
        protocol = protocol,
        serverHost = serverHost,
        serverPort = serverPort,
        sni = sni,
        connectIpPath = connectIpPath,
        transport = transport,
        clientIpv4 = clientIpv4,
        clientIpv6 = clientIpv6,
        mtu = mtu,
        dnsServers = dnsServers,
        authUsername = authUsername,
        authToken = authToken,
        alpn = alpn,
        clientCertPem = clientCertPem,
        clientKeyPem = clientKeyPem,
        caCertPem = caCertPem,
        serverPublicKey = serverPublicKey,
        echConfig = echConfig,
        insecureSkipVerify = insecureSkipVerify,
        protocolMetaJson = protocolMetaJson
    )
}

@Entity(tableName = "split_tunnel_apps")
data class SplitTunnelAppEntity(
    @PrimaryKey val packageName: String,
    val appLabel: String,
    val addedAtMs: Long = System.currentTimeMillis()
)
