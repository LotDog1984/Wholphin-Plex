package com.github.damontecres.wholphin.plex

import android.os.Build
import com.github.damontecres.wholphin.BuildConfig
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Identifies this app to Plex
 */
data class PlexClientInfo(
    val clientIdentifier: String,
    val deviceName: String,
    val product: String = "Wholphin",
    val version: String = BuildConfig.VERSION_NAME,
    val platform: String = "Android",
    val platformVersion: String = Build.VERSION.RELEASE ?: "",
    val device: String = Build.MODEL ?: "Android",
) {
    fun headers(token: String?): Map<String, String> =
        buildMap {
            put("Accept", "application/json")
            put("X-Plex-Client-Identifier", clientIdentifier)
            put("X-Plex-Product", product)
            put("X-Plex-Version", version)
            put("X-Plex-Platform", platform)
            put("X-Plex-Platform-Version", platformVersion)
            put("X-Plex-Device", device)
            put("X-Plex-Device-Name", deviceName)
            put("X-Plex-Provides", "player")
            if (!token.isNullOrBlank()) put("X-Plex-Token", token)
        }

    /** Same as [headers] but as query parameters, for URLs handed to players that cannot send headers */
    fun queryParams(token: String?): Map<String, String> = headers(token) - "Accept"
}

class PlexHttpException(
    val code: Int,
    message: String,
) : IOException(message)

/**
 * Minimal HTTP client for a Plex Media Server or plex.tv
 */
class PlexClient(
    private val httpClient: OkHttpClient,
    val clientInfo: PlexClientInfo,
) {
    fun url(
        baseUrl: String,
        path: String,
        params: Map<String, String?> = emptyMap(),
    ): HttpUrl {
        val base = baseUrl.trimEnd('/')
        val (rawPath, rawQuery) = path.split('?', limit = 2).let { it[0] to it.getOrNull(1) }
        val builder = (base + (if (rawPath.startsWith("/")) rawPath else "/$rawPath")).toHttpUrl().newBuilder()
        rawQuery?.let { q ->
            q.split('&').filter { it.isNotBlank() }.forEach { pair ->
                val (k, v) = pair.split('=', limit = 2).let { it[0] to it.getOrNull(1) }
                builder.addEncodedQueryParameter(k, v)
            }
        }
        params.forEach { (k, v) -> if (v != null) builder.addQueryParameter(k, v) }
        return builder.build()
    }

    fun execute(
        method: String,
        url: HttpUrl,
        token: String?,
        body: String? = null,
        timeoutSeconds: Long? = null,
    ): String {
        val request =
            Request
                .Builder()
                .url(url)
                .apply {
                    clientInfo.headers(token).forEach { (k, v) -> header(k, v) }
                    val requestBody =
                        when {
                            body != null -> body.toRequestBody()
                            method == "POST" || method == "PUT" -> ByteArray(0).toRequestBody()
                            else -> null
                        }
                    method(method, requestBody)
                }.build()
        val client =
            if (timeoutSeconds != null) {
                httpClient
                    .newBuilder()
                    .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
                    .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
                    .build()
            } else {
                httpClient
            }
        client.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) {
                throw PlexHttpException(response.code, "Plex returned HTTP ${response.code} for ${url.encodedPath}")
            }
            return text
        }
    }

    fun get(
        baseUrl: String,
        token: String?,
        path: String,
        params: Map<String, String?> = emptyMap(),
        timeoutSeconds: Long? = null,
    ): JsonObject {
        val text = execute("GET", url(baseUrl, path, params), token, timeoutSeconds = timeoutSeconds)
        return if (text.isBlank()) JsonObject(emptyMap()) else parsePlexContainer(text)
    }

    fun send(
        method: String,
        baseUrl: String,
        token: String?,
        path: String,
        params: Map<String, String?> = emptyMap(),
    ): String = execute(method, url(baseUrl, path, params), token)

    companion object {
        fun defaultHttpClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
    }
}
