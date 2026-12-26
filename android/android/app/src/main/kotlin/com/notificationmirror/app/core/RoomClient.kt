package com.notificationmirror.app.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.util.concurrent.TimeUnit

class InsecureUrlException(message: String) : IllegalArgumentException(message)

sealed interface CreateRoomResult {
    data class Ok(val response: CreateRoomResponse) : CreateRoomResult

    data object RateLimited : CreateRoomResult

    data object Failed : CreateRoomResult
}

enum class DeleteResult { Ok, Failed }

/** REST operations the session needs. Implemented by [RoomClient]; faked in tests. */
interface RoomApi {
    fun create(req: CreateRoomRequest): CreateRoomResult

    fun delete(code: String, hostToken: String): DeleteResult
}

/** OkHttp REST client for `POST /api/rooms` and `DELETE /api/rooms/:code`. Blocking. */
class RoomClient private constructor(client: OkHttpClient, private val base: HttpUrl) : RoomApi {
    /** Production constructor: only `https://` base URLs (Req 18.1). */
    constructor(client: OkHttpClient, baseUrl: String) : this(client, requireScheme(baseUrl, "https", loopbackOnly = false))

    // The whole call is bounded by callTimeout; the per-phase timeouts must not end it earlier.
    private val createClient = client.withTimeout(CREATE_TIMEOUT_MS)
    private val deleteClient = client.withTimeout(DELETE_TIMEOUT_MS)

    private fun OkHttpClient.withTimeout(ms: Long): OkHttpClient =
        newBuilder()
            .callTimeout(ms, TimeUnit.MILLISECONDS)
            .connectTimeout(ms, TimeUnit.MILLISECONDS)
            .readTimeout(ms, TimeUnit.MILLISECONDS)
            .writeTimeout(ms, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()

    override fun create(req: CreateRoomRequest): CreateRoomResult {
        val request =
            Request.Builder()
                .url(base.newBuilder().addPathSegments("api/rooms").build())
                .header("Accept", "application/json")
                .post(Wire.createRoomBody(req).toRequestBody(JSON))
                .build()
        return try {
            createClient.newCall(request).execute().use { response ->
                when (response.code) {
                    201 -> Wire.parseCreateRoomResponse(response.body.string())?.let { CreateRoomResult.Ok(it) }
                        ?: CreateRoomResult.Failed
                    429 -> CreateRoomResult.RateLimited
                    else -> CreateRoomResult.Failed
                }
            }
        } catch (_: Exception) {
            CreateRoomResult.Failed // network error, timeout or unreadable body; never retried
        }
    }

    override fun delete(code: String, hostToken: String): DeleteResult {
        val request =
            Request.Builder()
                .url(base.newBuilder().addPathSegments("api/rooms").addPathSegment(code).build())
                .header("Authorization", "Bearer $hostToken")
                .delete()
                .build()
        return try {
            deleteClient.newCall(request).execute().use { response ->
                if (response.code == 204 || response.code == 404) DeleteResult.Ok else DeleteResult.Failed
            }
        } catch (_: Exception) {
            DeleteResult.Failed
        }
    }

    companion object {
        const val CREATE_TIMEOUT_MS = 15_000L
        const val DELETE_TIMEOUT_MS = 10_000L
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /** JVM integration tests only: accepts `http://127.0.0.1[:port]` (Req 18.7). The app never calls it. */
        fun forLoopbackTest(client: OkHttpClient, baseUrl: String): RoomClient =
            RoomClient(client, requireScheme(baseUrl, "http", loopbackOnly = true))

        internal fun requireScheme(url: String, scheme: String, loopbackOnly: Boolean): HttpUrl {
            checkUrl(url, scheme, loopbackOnly)
            return url.toHttpUrl()
        }
    }
}

/** Validates scheme (and loopback host when required) before any connection is made. */
internal fun checkUrl(url: String, scheme: String, loopbackOnly: Boolean) {
    val uri =
        try {
            URI(url)
        } catch (_: Exception) {
            throw InsecureUrlException("invalid relay URL")
        }
    if (uri.scheme == null || !uri.scheme.equals(scheme, ignoreCase = false)) {
        throw InsecureUrlException("insecure or invalid relay URL: scheme must be $scheme")
    }
    if (uri.host.isNullOrEmpty()) throw InsecureUrlException("invalid relay URL: no host")
    if (loopbackOnly && uri.host != "127.0.0.1") throw InsecureUrlException("test URL must use 127.0.0.1")
    if (uri.rawUserInfo != null) throw InsecureUrlException("invalid relay URL: user info not allowed")
}
