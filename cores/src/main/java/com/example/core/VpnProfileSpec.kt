package com.example.core

import com.example.data.model.VpnProtocol

/**
 * Room-free immutable VPN profile specification consumed by all engines inside `:cores`.
 */
data class VpnProfileSpec(
    val stableKey: String,
    val name: String,
    val protocol: String = "masque",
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
    val protocolMetaJson: String = ""
) {
    val vpnProtocol: VpnProtocol
        get() = VpnProtocol.fromCode(protocol)

    val hasMtlsCredentials: Boolean
        get() = clientCertPem.isNotBlank() && clientKeyPem.isNotBlank()

    val hasBasicAuth: Boolean
        get() = authUsername.isNotBlank() && authToken.isNotBlank()

    val hasKeyMaterial: Boolean
        get() = hasMtlsCredentials || hasBasicAuth || clientKeyPem.isNotBlank() ||
            authToken.isNotBlank() || serverPublicKey.isNotBlank()

    val hasEchConfig: Boolean
        get() = echConfig.isNotBlank()
}
