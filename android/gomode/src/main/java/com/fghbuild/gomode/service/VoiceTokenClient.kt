// Fetches a host-issued scoped authorization block for standalone voice gateways.
package com.fghbuild.gomode.service

import com.fghbuild.voicegateway.sdk.v3.ServiceAuthorization
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

/** A failed voice token request: [httpStatus] is the status the host answered with, or null for an empty answer. */
class VoiceTokenException(
    message: String,
    val httpStatus: Int? = null,
    /** The answer's raw Retry-After header. */
    val retryAfter: String? = null,
    /** The answer's X-Request-ID header, under which the host logs the request. */
    val requestId: String? = null,
) : Exception(message)

// Unit tests pass an httpClient that answers in test time and run it on their own dispatcher.
class VoiceTokenClient(
    private val httpClient: OkHttpClient = credentialedHTTPClient,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetch(
        endpointURL: String,
        cookie: String?,
        bearerToken: String?,
    ): ServiceAuthorization =
        withContext(ioDispatcher) {
            val request =
                Request
                    .Builder()
                    .url(endpointURL)
                    .apply { if (!cookie.isNullOrBlank()) header("Cookie", cookie) }
                    .apply { if (!bearerToken.isNullOrBlank()) header("Authorization", "Bearer $bearerToken") }
                    .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw VoiceTokenException(
                        "Voice token request failed: HTTP ${response.code}",
                        response.code,
                        response.header("Retry-After"),
                        response.header("X-Request-ID"),
                    )
                }
                val body =
                    response.body.string().ifEmpty {
                        throw VoiceTokenException("Voice token response is empty")
                    }
                json.decodeFromString(ServiceAuthorization.serializer(), body)
            }
        }
}
