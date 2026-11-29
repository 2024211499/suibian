package com.suibian.app

import com.suibian.app.data.api.AccountCredentials
import com.suibian.app.data.api.AccountResponse
import com.suibian.app.data.api.AccountSession
import com.suibian.app.data.api.AccountUser
import com.suibian.app.data.api.accountKey
import com.suibian.app.data.api.accountRequest
import com.suibian.app.data.api.isProtectedApi
import com.suibian.app.data.api.sessionForRequest
import com.suibian.app.ui.home.HomeState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountContractTest {
    private val api = "https://api.example.test/".toHttpUrl()
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun responseAndCredentialsUseTheServerContract() {
        val session = json.decodeFromString<AccountResponse>(
            """{"access_token":"test-token","token_type":"bearer","expires_in":86400,
                "user":{"id":"1","username":"demo","role":"user"}}""",
        ).session(now = 1_000L, origin = api)
        assertEquals("test-token", session.token)
        assertEquals("demo", session.username)
        assertEquals("1", session.userId)
        assertEquals(accountKey(api, "1"), session.accountKey)
        assertTrue(session.activeAt(86_400_999L))
        assertFalse(session.activeAt(86_401_000L))
        assertEquals("""{"username":"demo","password":"fixture-password"}""",
            json.encodeToString(AccountCredentials("demo", "fixture-password")))
    }

    @Test
    fun tokenGoesOnlyToProtectedEndpointsOnTheConfiguredOrigin() {
        for (path in listOf("v1/parse", "v1/simulate", "v1/replan", "v1/auth/me", "v1/auth/logout")) {
            val request = Request.Builder().url(checkNotNull(api.resolve(path))).build()
            assertTrue(isProtectedApi(request.url, api))
            assertEquals("Bearer test-token", accountRequest(request, api, "test-token").header("Authorization"))
        }
        for (path in listOf("v1/health", "v1/version", "v1/auth/register", "v1/auth/login",
            "https://other.example.test/v1/parse", "http://api.example.test/v1/parse")) {
            val request = Request.Builder().url(checkNotNull(api.resolve(path))).build()
            assertNull(accountRequest(request, api, "test-token").header("Authorization"))
        }
    }

    @Test
    fun onlyStableIdAndCanonicalBaseUrlIdentifyAnAccount() {
        val canonical = "https://api.example.test/team/".toHttpUrl()
        assertEquals(accountKey(canonical, "1"), accountKey("https://API.example.test:443/a/../team/".toHttpUrl(), "1"))
        assertFalse(accountKey(canonical, "1") == accountKey(canonical, "2"))
        assertFalse(accountKey(canonical, "1") == accountKey(api, "1"))
        assertFalse(accountKey(canonical, "1") == accountKey("http://api.example.test/team/".toHttpUrl(), "1"))
    }

    @Test
    fun aLegacySessionCanVerifyItselfBeforeAnyBusinessRequest() {
        val pending = json.decodeFromString<AccountResponse>(
            """{"access_token":"old-token","token_type":"bearer","expires_in":86400,"user":{"username":"demo"}}""",
        ).session(now = 1_000L, origin = api)
        val me = request("v1/auth/me", pending)
        val parse = request("v1/parse", pending)
        assertNull(pending.accountKey)
        assertEquals(pending, sessionForRequest(me, api, pending, now = 2_000))
        assertNull(sessionForRequest(parse, api, pending, now = 2_000))
        val verified = pending.verifiedAs(json.decodeFromString<AccountUser>(
            """{"id":"1","username":"demo","role":"user"}""",
        ), api)
        assertEquals(accountKey(api, "1"), verified.accountKey)
        assertNull(sessionForRequest(me, api, verified, now = 2_000))
        assertEquals(verified, sessionForRequest(request("v1/parse", verified), api, verified, now = 2_000))
    }

    @Test
    fun anOldActivationCannotSendBusinessRequestsOrDeliverRemindersAfterSwitchingBack() {
        val a1 = AccountSession("a-first", "same-name", 10_000, "a", api)
        val b = AccountSession("b-token", "same-name", 10_000, "b", api)
        val a2 = AccountSession("a-next", "same-name", 10_000, "a", api)
        val requestA = request("v1/refresh", a1)
        assertEquals(a1, sessionForRequest(requestA, api, a1, now = 1_000))
        assertNull(sessionForRequest(requestA, api, null, now = 1_000))
        assertNull(sessionForRequest(requestA, api, b, now = 1_000))
        assertNull(sessionForRequest(requestA, api, a2, now = 1_000))
        val aKey = requireNotNull(a1.accountKey)
        assertEquals(aKey, a2.accountKey)
        assertTrue(a1.matchesReminder(aKey, a1.sessionId, now = 1_000))
        assertFalse(b.matchesReminder(aKey, a1.sessionId, now = 1_000))
        assertFalse(a2.matchesReminder(aKey, a1.sessionId, now = 1_000))
        assertFalse(a1.matchesReminder(aKey, a1.sessionId, now = 10_000))
        assertEquals(a1, sessionForRequest(request("v1/auth/logout", a1), api, b, now = 1_000))
    }

    @Test
    fun aLateResponseAndItsCleanupCannotOverwriteTheNewAccountsScreen() = runBlocking {
        val a1 = AccountSession("a-first", "demo-a", 10_000, "a", api)
        val b = AccountSession("b-token", "demo-b", 10_000, "b", api)
        val a2 = AccountSession("a-next", "demo-a", 10_000, "a", api)
        var current = a1
        var screen = HomeState(account = a1, planBusy = true, notice = "A initial")
        val delayedReply = CompletableDeferred<String>()
        val task = launch(start = CoroutineStart.UNDISPATCHED) {
            val reply = delayedReply.await()
            screen = screen.withAccountResult(a1, current, now = 1_000) { it.copy(notice = reply) }
            screen = screen.withAccountResult(a1, current, now = 1_000) { it.copy(planBusy = false) }
        }
        current = b
        screen = HomeState(account = b, notice = "B only")
        assertEquals("B only", screen.withAccountResult(a1, current, now = 1_000) { error("A cannot update B") }.notice)
        current = a2
        screen = HomeState(account = a2, planBusy = true, notice = "A new login")
        delayedReply.complete("A old reply")
        task.join()
        assertEquals("A new login", screen.notice)
        assertTrue(screen.planBusy)
    }

    private fun request(path: String, session: AccountSession): Request =
        Request.Builder().url(requireNotNull(api.resolve(path))).tag(AccountSession::class.java, session).build()
}
