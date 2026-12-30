package com.tripian.one

import com.google.gson.Gson
import com.tripian.one.api.misc.model.ConfigListResponse
import com.tripian.one.api.users.model.Device
import com.tripian.one.api.users.model.RefreshTokenResponse
import com.tripian.one.api.users.model.Token
import com.tripian.one.network.TConfig
import com.tripian.one.util.PreferencesOne
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Covers [TokenManager.checkToken] failure handling: what a failed refresh response does to the
 * stored session, the retry counters and the caller of [TRPRest.getConfigList].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TokenRefreshFailureTest {

    private val server: MockWebServer get() = SharedMockServer.instance
    private val gson = Gson()
    private lateinit var trpRest: TRPRest

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        SharedMockServer.resetQueuedResponses()

        val fakeContext = FakeContext(FakeSharedPreferences())
        TConfig.appContext = fakeContext
        PreferencesOne.pref = FakeSharedPreferences()

        trpRest = TRPRest(
            fakeContext,
            server.url("/").toString(),
            "test-api-key",
            Device(
                deviceId = "device-id",
                bundleId = "com.tripian.test",
                osVersion = "16",
                deviceOs = "android"
            )
        )
        TokenManagerTestSupport.reset()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        TokenManagerTestSupport.reset()
        SharedMockServer.drainRecordedRequests()
    }

    private fun expiredToken(refreshToken: String? = "refresh-stale", tokenType: String? = "Bearer") = Token().apply {
        idToken = "stale"
        this.tokenType = tokenType
        this.refreshToken = refreshToken
        expiresIn = 0
    }

    private fun refreshTokenBodyWithoutSessionFields(newIdToken: String): String {
        val response = RefreshTokenResponse().apply {
            success = true
            status = 200
            data = Token().apply {
                idToken = newIdToken
                expiresIn = 3600
            }
        }
        return gson.toJson(response)
    }

    private fun refreshTokenBody(newIdToken: String, refreshToken: String = "refresh-new"): String {
        val response = RefreshTokenResponse().apply {
            success = true
            status = 200
            data = Token().apply {
                idToken = newIdToken
                tokenType = "Bearer"
                this.refreshToken = refreshToken
                expiresIn = 3600
            }
        }
        return gson.toJson(response)
    }

    private fun callConfigList(): Pair<ConfigListResponse?, Throwable?> {
        val latch = CountDownLatch(1)
        var result: ConfigListResponse? = null
        var error: Throwable? = null
        trpRest.getConfigList(
            success = { result = it; latch.countDown() },
            error = { error = it; latch.countDown() }
        )
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        return result to error
    }

    @Test
    fun testRefreshResponseWithoutRefreshTokenKeepsPreviousOneForNextRefresh() {
        TokenManager.tokenReceived(expiredToken(refreshToken = "refresh-stale"))

        server.enqueue(MockResponse().setResponseCode(200).setBody(refreshTokenBodyWithoutSessionFields("fresh-1")))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":200,"success":true,"message":"","data":{"mapboxAccessToken":"x"}}"""))

        val (firstResult, firstError) = callConfigList()
        assertNotNull(firstResult)
        assertNull(firstError)

        val firstRefreshRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(firstRefreshRequest)
        assertTrue(firstRefreshRequest!!.body.readUtf8().contains("refresh-stale"))
        assertEquals("Bearer stale", firstRefreshRequest.getHeader("Authorization"))
        server.takeRequest(5, TimeUnit.SECONDS)

        assertEquals("Bearer", TokenManager.token?.tokenType)
        assertEquals("refresh-stale", TokenManager.token?.refreshToken)

        TokenManagerTestSupport.setLastRefreshFailureTime(0L)
        val stillExpired = TokenManager.token!!.apply { expiresIn = 0 }
        TokenManager.tokenReceived(stillExpired)

        server.enqueue(MockResponse().setResponseCode(200).setBody(refreshTokenBody("fresh-2")))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":200,"success":true,"message":"","data":{"mapboxAccessToken":"x"}}"""))

        val (secondResult, secondError) = callConfigList()
        assertNotNull(secondResult)
        assertNull(secondError)

        val secondRefreshRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(secondRefreshRequest)
        assertTrue(secondRefreshRequest!!.body.readUtf8().contains("refresh-stale"))
    }

    @Test
    fun testRefreshResponseWithNullDataKeepsTokenAndReportsError() {
        TokenManager.tokenReceived(expiredToken())

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":200,"success":true}"""))

        val (result, error) = callConfigList()

        assertNull(result)
        assertNotNull(error)
        assertEquals("stale", TokenManager.token?.idToken)
        assertEquals(0, TokenManagerTestSupport.consecutiveRefreshFailures())
    }

    @Test
    fun testIoExceptionOnRefreshLeavesSessionAndCountersUntouched() {
        TokenManager.tokenReceived(expiredToken())
        val loginTimeBefore = TokenManagerTestSupport.rawLoginTime()

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        val (result, error) = callConfigList()

        assertNull(result)
        assertNotNull(error)
        assertEquals("stale", TokenManager.token?.idToken)
        assertEquals(loginTimeBefore, TokenManagerTestSupport.rawLoginTime())
        assertEquals(0, TokenManagerTestSupport.consecutiveRefreshFailures())
        assertEquals(0L, TokenManagerTestSupport.lastRefreshFailureTime())
    }

    @Test
    fun testTwoConsecutiveOfflineRefreshFailuresDoNotClearTokenOrTriggerLightLogin() {
        TokenManager.tokenReceived(expiredToken())

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val (firstResult, firstError) = callConfigList()
        assertNull(firstResult)
        assertNotNull(firstError)

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val (secondResult, secondError) = callConfigList()
        assertNull(secondResult)
        assertNotNull(secondError)

        assertEquals("stale", TokenManager.token?.idToken)
        assertEquals(0, TokenManagerTestSupport.consecutiveRefreshFailures())

        var recorded = server.takeRequest(50, TimeUnit.MILLISECONDS)
        while (recorded != null) {
            assertTrue(recorded.path?.contains("light-register-login") != true)
            recorded = server.takeRequest(50, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun testSuccessfulRefreshAdvancesLoginTime() {
        TokenManager.tokenReceived(expiredToken())
        val loginTimeBefore = TokenManagerTestSupport.rawLoginTime()

        server.enqueue(MockResponse().setResponseCode(200).setBody(refreshTokenBody("fresh-after-refresh")))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":200,"success":true,"message":"","data":{"mapboxAccessToken":"x"}}"""))

        val (result, error) = callConfigList()

        assertNotNull(result)
        assertNull(error)
        assertTrue(TokenManagerTestSupport.rawLoginTime() > loginTimeBefore)
    }

    @Test
    fun testClearResetsLoginTimeToZero() {
        TokenManager.tokenReceived(expiredToken())
        assertTrue(TokenManagerTestSupport.rawLoginTime() > 0L)

        TokenManager.clear()

        assertEquals(0L, TokenManagerTestSupport.rawLoginTime())
    }

    @Test
    fun testTwoConsecutiveServerErrorsOnRefreshTriggerLightLogin() {
        TokenManager.tokenReceived(expiredToken())

        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        val (firstResult, firstError) = callConfigList()
        assertNull(firstResult)
        assertNotNull(firstError)
        assertEquals(1, TokenManagerTestSupport.consecutiveRefreshFailures())
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

        TokenManagerTestSupport.setLastRefreshFailureTime(0L)

        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                gson.toJson(
                    com.tripian.one.api.users.model.LoginResponse().apply {
                        success = true
                        status = 200
                        data = Token().apply {
                            idToken = "guest-token"
                            tokenType = "Bearer"
                            refreshToken = "guest-refresh"
                            expiresIn = 3600
                        }
                    }
                )
            )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":200,"success":true,"message":"","data":{"mapboxAccessToken":"x"}}"""))

        val (secondResult, secondError) = callConfigList()
        assertNotNull(secondResult)
        assertNull(secondError)
        assertEquals("guest-token", TokenManager.token?.idToken)
        assertEquals(0, TokenManagerTestSupport.consecutiveRefreshFailures())

        val refreshRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(refreshRequest)
        assertTrue(refreshRequest!!.path!!.startsWith("/auth/refresh-token"))

        val lightLoginRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(lightLoginRequest)
        assertTrue(lightLoginRequest!!.path!!.startsWith("/auth/light-register-login"))

        val configRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(configRequest)
        assertTrue(configRequest!!.path!!.startsWith("/misc/config-list"))
    }

    /** A 400 from auth/refresh-token is not a fatal auth error, so it counts toward the retry limit instead of clearing the session. */
    @Test
    fun testBadRequestOnRefreshIncrementsFailureCountWithoutClearingToken() {
        TokenManager.tokenReceived(expiredToken())

        server.enqueue(MockResponse().setResponseCode(400).setBody("{}"))
        val (result, error) = callConfigList()

        assertNull(result)
        assertNotNull(error)
        assertEquals(1, TokenManagerTestSupport.consecutiveRefreshFailures())
        assertEquals("stale", TokenManager.token?.idToken)
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
    }

    /** A second consecutive 400 on refresh reaches [TokenManager]'s failure limit and falls back to an auto light login. */
    @Test
    fun testTwoConsecutiveBadRequestsOnRefreshTriggerLightLogin() {
        TokenManager.tokenReceived(expiredToken())

        server.enqueue(MockResponse().setResponseCode(400).setBody("{}"))
        val (firstResult, firstError) = callConfigList()
        assertNull(firstResult)
        assertNotNull(firstError)
        assertEquals(1, TokenManagerTestSupport.consecutiveRefreshFailures())
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

        TokenManagerTestSupport.setLastRefreshFailureTime(0L)

        server.enqueue(MockResponse().setResponseCode(400).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        val (secondResult, secondError) = callConfigList()
        assertNull(secondResult)
        assertNotNull(secondError)
        assertEquals(0, TokenManagerTestSupport.consecutiveRefreshFailures())

        val refreshRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(refreshRequest)
        assertTrue(refreshRequest!!.path!!.startsWith("/auth/refresh-token"))

        val lightLoginRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(lightLoginRequest)
        assertTrue(lightLoginRequest!!.path!!.startsWith("/auth/light-register-login"))
    }

    /** A failing light login still resets the failure counter even though the session stays untouched for a non-4xx response. */
    @Test
    fun testLightLoginFailureAfterTwoRefreshFailuresResetsFailureCount() {
        TokenManager.tokenReceived(expiredToken())

        server.enqueue(MockResponse().setResponseCode(400).setBody("{}"))
        val (firstResult, firstError) = callConfigList()
        assertNull(firstResult)
        assertNotNull(firstError)
        assertEquals(1, TokenManagerTestSupport.consecutiveRefreshFailures())
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

        TokenManagerTestSupport.setLastRefreshFailureTime(0L)

        server.enqueue(MockResponse().setResponseCode(400).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))

        val (secondResult, secondError) = callConfigList()
        assertNull(secondResult)
        assertNotNull(secondError)
        assertEquals(0, TokenManagerTestSupport.consecutiveRefreshFailures())
        assertEquals("stale", TokenManager.token?.idToken)

        val refreshRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(refreshRequest)
        assertTrue(refreshRequest!!.path!!.startsWith("/auth/refresh-token"))

        val lightLoginRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(lightLoginRequest)
        assertTrue(lightLoginRequest!!.path!!.startsWith("/auth/light-register-login"))
    }

    /**
     * Simulates a logout happening while a refresh is in flight: the dispatcher clears
     * [TokenManager] before handing back the refresh response, so by the time the caller
     * resumes there is no session left to attach the refreshed token to.
     */
    @Test
    fun testLogoutDuringInFlightRefreshDiscardsRefreshedToken() {
        TokenManager.tokenReceived(expiredToken())

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.path?.startsWith("/auth/refresh-token") == true) {
                    TokenManager.clear()
                    MockResponse().setResponseCode(200).setBody(refreshTokenBody("fresh-after-logout"))
                } else {
                    MockResponse().setResponseCode(200)
                        .setBody("""{"status":200,"success":true,"message":"","data":{"mapboxAccessToken":"x"}}""")
                }
            }
        }

        callConfigList()

        assertNull(TokenManager.token)
        assertEquals("", PreferencesOne.getString(PreferencesOne.Keys.USER_LOGIN))
    }
}
