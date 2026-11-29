package com.suibian.app.data.api

import android.content.Context
import android.util.Log
import com.suibian.app.BuildConfig
import com.suibian.app.background.ReminderDelivery
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Request

class AccountSession internal constructor(
    internal val token: String,
    internal val username: String,
    internal val expiresAt: Long,
    userId: String?,
    origin: HttpUrl,
    internal val sessionId: String = UUID.randomUUID().toString(),
) {
    internal val userId = userId?.takeIf { it.isNotBlank() }
    internal val accountKey = this.userId?.let { accountKey(origin, it) }

    internal fun activeAt(now: Long) = now < expiresAt

    internal fun verifiedAs(user: AccountUser, origin: HttpUrl): AccountSession {
        require(!user.id.isNullOrBlank())
        return AccountSession(token, user.username, expiresAt, user.id, origin, sessionId)
    }

    internal fun matchesReminder(owner: String, activation: String, now: Long) =
        accountKey == owner && sessionId == activation && activeAt(now)
}

@Singleton
class AccountSessions @Inject constructor(
    @ApplicationContext context: Context,
    private val reminders: Provider<ReminderDelivery>,
) {
    internal val origin = BuildConfig.API_BASE_URL.toHttpUrl()
    private val storage = context.getSharedPreferences("suibian_account", Context.MODE_PRIVATE)
    private val tokenKey = "$origin/token"
    private val usernameKey = "$origin/username"
    private val expiresKey = "$origin/expires_at"
    private val userIdKey = "$origin/user_id"
    private val sessionIdKey = "$origin/session_id"
    private val current = MutableStateFlow(load())
    private val transitions = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val session = current.asStateFlow()

    internal val credentialsAllowed = origin.isHttps ||
        BuildConfig.DEBUG && origin.host in setOf("127.0.0.1", "localhost", "10.0.2.2", "::1")

    init {
        scope.launch {
            session.collectLatest { account ->
                if (account == null) return@collectLatest
                while (isCurrent(account)) {
                    val remaining = account.expiresAt - System.currentTimeMillis()
                    if (remaining <= 0) break
                    delay(minOf(remaining, 60_000))
                }
                clearIfCurrent(account)
            }
        }
    }

    private fun load(): AccountSession? {
        val token = storage.getString(tokenKey, null) ?: return null
        val username = storage.getString(usernameKey, null) ?: return null
        val sessionId = storage.getString(sessionIdKey, null) ?: UUID.randomUUID().toString()
        return AccountSession(
            token, username, storage.getLong(expiresKey, 0L), storage.getString(userIdKey, null), origin, sessionId,
        )
    }

    internal fun isCurrent(expected: AccountSession): Boolean =
        current.value === expected && expected.activeAt(System.currentTimeMillis())

    /**
     * Orders local writes and system side effects with account transitions. Callers keep network
     * requests outside this lock and use the captured session to validate their results.
     */
    internal suspend fun <T> withAccount(expected: AccountSession, action: suspend (String) -> T): T? =
        transitions.withLock {
            val key = expected.accountKey
            if (key != null && isCurrent(expected)) action(key) else null
        }

    internal suspend fun saveIfCurrent(expected: AccountSession?, next: AccountSession): Boolean =
        withContext(Dispatchers.IO) {
            transitions.withLock {
                if (current.value !== expected || !next.activeAt(System.currentTimeMillis())) return@withLock false
                withContext(NonCancellable) {
                    check(storage.edit().putString(tokenKey, next.token).putString(usernameKey, next.username)
                        .putLong(expiresKey, next.expiresAt).putString(userIdKey, next.userId)
                        .putString(sessionIdKey, next.sessionId).commit())
                    if (expected?.accountKey != null && expected.sessionId != next.sessionId) deactivate(expected)
                    current.value = next
                }
                true
            }
        }

    internal suspend fun clearIfCurrent(expected: AccountSession): Boolean = withContext(Dispatchers.IO) {
        transitions.withLock {
            if (current.value !== expected) return@withLock false
            withContext(NonCancellable) {
                val cleared = storage.edit().remove(tokenKey).remove(usernameKey).remove(expiresKey).remove(userIdKey)
                    .remove(sessionIdKey).commit()
                if (!cleared) Log.w("SuibianAccount", "Could not persist account sign-out")
                current.value = null
                if (expected.accountKey != null) deactivate(expected)
            }
            true
        }
    }

    private suspend fun deactivate(account: AccountSession) {
        try {
            reminders.get().deactivate(account)
        } catch (e: RuntimeException) {
            Log.w("SuibianAlarm", "Could not remove all inactive reminder registrations", e)
        }
    }

    internal fun interceptor(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        if (!isProtectedApi(request.url, origin)) return@Interceptor chain.proceed(request)
        val expected = sessionForRequest(request, origin, current.value, System.currentTimeMillis())
        if (!credentialsAllowed || expected == null) throw IOException("Account session is no longer active")
        val response = chain.proceed(accountRequest(request, origin, expected.token))
        if (response.code == 401) scope.launch { clearIfCurrent(expected) }
        response
    }
}

internal fun accountKey(origin: HttpUrl, userId: String): String =
    MessageDigest.getInstance("SHA-256").digest("$origin\n$userId".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

internal fun isProtectedApi(request: HttpUrl, origin: HttpUrl): Boolean {
    if (request.scheme != origin.scheme || request.host != origin.host || request.port != origin.port ||
        !request.encodedPath.startsWith(origin.encodedPath)
    ) return false
    val path = request.encodedPath.removePrefix(origin.encodedPath)
    return path.startsWith("v1/") && path !in setOf("v1/health", "v1/version", "v1/auth/register", "v1/auth/login")
}

internal fun sessionForRequest(request: Request, origin: HttpUrl, current: AccountSession?, now: Long): AccountSession? {
    if (!isProtectedApi(request.url, origin)) return null
    val expected = request.tag(AccountSession::class.java)?.takeIf { it.activeAt(now) } ?: return null
    val path = request.url.encodedPath.removePrefix(origin.encodedPath)
    return when {
        path == "v1/auth/logout" -> expected
        expected !== current -> null
        path == "v1/auth/me" || expected.accountKey != null -> expected
        else -> null
    }
}

internal fun accountRequest(request: Request, origin: HttpUrl, token: String?): Request =
    if (token == null || !isProtectedApi(request.url, origin)) request
    else request.newBuilder().header("Authorization", "Bearer $token").build()
