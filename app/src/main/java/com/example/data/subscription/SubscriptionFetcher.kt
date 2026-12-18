package com.example.data.subscription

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
        private const val USER_AGENT = "MasqueVPN/1.0 (Android; MASQUE-RFC9484; H3/H2)"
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

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/plain, application/json, application/yaml, */*")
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

                val parsed = MasqueConfigParser.parseSubscriptionResponse(
                    sourceUrl = url,
                    headers = headerMap,
                    rawBody = bodyString,
                    subscriptionId = subscriptionId
                )

                if (parsed.profiles.isEmpty()) {
                    throw IOException(
                        "Подписка получена, но не найдены совместимые узлы MASQUE (поддерживаются masque://, Base64, JSON и YAML)."
                    )
                }
                parsed
            }
        }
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
