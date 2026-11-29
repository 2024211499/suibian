package com.suibian.app.data.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import retrofit2.HttpException
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Tag

interface AccountApi {
    @POST("v1/auth/register")
    suspend fun register(@Body credentials: AccountCredentials): AccountResponse

    @POST("v1/auth/login")
    suspend fun login(@Body credentials: AccountCredentials): AccountResponse

    @GET("v1/auth/me")
    suspend fun me(@Tag session: AccountSession): AccountUser

    @POST("v1/auth/logout")
    suspend fun logout(@Tag session: AccountSession): Response<Unit>
}

@Serializable
class AccountCredentials(val username: String, val password: String)

@Serializable
class AccountResponse(
    @SerialName("access_token") private val token: String,
    @SerialName("token_type") private val tokenType: String,
    @SerialName("expires_in") private val expiresIn: Long,
    private val user: AccountUser,
) {
    internal fun session(now: Long, origin: HttpUrl): AccountSession {
        require(tokenType.equals("bearer", ignoreCase = true) && token.isNotBlank() && expiresIn in 1..86_400)
        return AccountSession(token, user.username, now + expiresIn * 1_000, user.id, origin)
    }
}

@Serializable
class AccountUser(val username: String, val id: String? = null)

internal fun HttpException.rateLimitMessage(): String {
    val retryAfter = response()?.headers()?.get("Retry-After")?.toLongOrNull()?.takeIf { it > 0 }
    return retryAfter?.let { "请求太频繁，请在 ${it} 秒后重试" } ?: "请求太频繁，请稍后重试"
}
