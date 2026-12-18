package com.example.data.subscription

import com.example.data.local.MasqueProfileEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

class SubscriptionFetcher {

    companion object {
        private const val MAX_BODY_BYTES = 2 * 1024 * 1024 // 2 MB cap against oversized payloads
        private const val USER_AGENT = "MasqueVPN/1.0 (Android; Xray/sing-box/MASQUE)"
        private val SUB_PATH_REGEX = Regex("(?i)/sub/")
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    suspend fun fetchSubscription(
        url: String,
        subscriptionId: Long
    ): Result<ParsedSubscriptionPayload> = withContext(Dispatchers.IO) {
        runCatching {
            validateSubscriptionUrl(url)

            val primaryResult = runCatching { fetchSingleEndpoint(url, subscriptionId) }

            // 3x-ui panels expose `/sub/<token>` (Base64 URI list: VLESS, VMess, Trojan, SS, Hy2, TUIC, WG)
            // alongside `/json/<token>` (full Xray JSON array including MASQUE outbounds).
            // When given a `/sub/` URL, opportunistically fetch the sibling `/json/` endpoint and merge all keys!
            val siblingJsonUrl = buildSibling3xuiJsonUrl(url)
            val siblingResult = if (siblingJsonUrl != null) {
                runCatching { fetchSingleEndpoint(siblingJsonUrl, subscriptionId) }.getOrNull()
            } else null

            val primary = primaryResult.getOrNull()
            val merged = when {
                primary != null && siblingResult != null -> mergePayloads(primary, siblingResult)
                primary != null -> primary
                siblingResult != null -> siblingResult
                else -> throw primaryResult.exceptionOrNull()
                    ?: IOException("Не удалось загрузить подписку")
            }

            if (merged.profiles.isEmpty()) {
                throw IOException(
                    "Подписка получена, но не найдены поддерживаемые узлы (MASQUE, VLESS, VMess, Trojan, SS, Hysteria2, TUIC, WireGuard/AmneziaWG, JSON, YAML)."
                )
            }
            merged
        }
    }

    private fun fetchSingleEndpoint(
        url: String,
        subscriptionId: Long
    ): ParsedSubscriptionPayload {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json, text/plain, application/yaml, */*")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}: ${response.message.ifBlank { "Ошибка сервера подписки" }}")
            }

            val responseBody = response.body
                ?: throw IOException("Пустой ответ от сервера подписки")

            val contentLength = responseBody.contentLength()
            if (contentLength > MAX_BODY_BYTES) {
                throw IOException("Ответ подписки превышает лимит 2 МБ")
            }

            val bytes = responseBody.byteStream().use { stream ->
                val buffer = ByteArray(8192)
                val out = java.io.ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val read = stream.read(buffer)
                    if (read == -1) break
                    total += read
                    if (total > MAX_BODY_BYTES) {
                        throw IOException("Ответ подписки превышает лимит 2 МБ")
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }

            val bodyString = bytes.toString(Charsets.UTF_8)
            val headerMap = mutableMapOf<String, String>()
            for (i in 0 until response.headers.size) {
                headerMap[response.headers.name(i)] = response.headers.value(i)
            }

            return MasqueConfigParser.parseSubscriptionResponse(
                sourceUrl = url,
                headers = headerMap,
                rawBody = bodyString,
                subscriptionId = subscriptionId
            )
        }
    }

    private fun mergePayloads(
        primary: ParsedSubscriptionPayload,
        sibling: ParsedSubscriptionPayload
    ): ParsedSubscriptionPayload {
        val mergedMap = LinkedHashMap<String, MasqueProfileEntity>()
        // Put JSON sibling first if it carries MASQUE or full Xray outbounds, then primary URIs
        sibling.profiles.forEach { mergedMap[it.stableKey] = it }
        primary.profiles.forEach { mergedMap.putIfAbsent(it.stableKey, it) }

        return primary.copy(
            title = primary.title ?: sibling.title,
            intervalMinutes = primary.intervalMinutes ?: sibling.intervalMinutes,
            intervalSource = if (primary.intervalMinutes != null) primary.intervalSource else sibling.intervalSource,
            userInfo = primary.userInfo ?: sibling.userInfo,
            supportUrl = primary.supportUrl ?: sibling.supportUrl,
            webPageUrl = primary.webPageUrl ?: sibling.webPageUrl,
            profiles = mergedMap.values.toList()
        )
    }

    internal fun buildSibling3xuiJsonUrl(rawUrl: String): String? {
        return runCatching {
            val uri = URI(rawUrl.trim())
            val path = uri.rawPath.orEmpty()
            if (!SUB_PATH_REGEX.containsMatchIn(path)) return@runCatching null
            val replaced = SUB_PATH_REGEX.replaceFirst(rawUrl.trim(), "/json/")
            if (replaced != rawUrl.trim()) replaced else null
        }.getOrNull()
    }

    fun validateSubscriptionUrl(rawUrl: String) {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) {
            throw IllegalArgumentException("URL подписки не может быть пустым")
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw IllegalArgumentException("Некорректный формат URL подписки")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            throw IllegalArgumentException("Поддерживаются только протоколы https:// и http://")
        }
        val host = uri.host
        if (host.isNullOrBlank()) {
            throw IllegalArgumentException("В URL подписки отсутствует домен или IP-адрес сервера")
        }
    }
}
