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
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Covers [TRPRest.getConfigList]: it checks the stored token before calling
 * GET misc/config-list and refreshes it first when it has expired.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConfigListTokenTest {

    private val server: MockWebServer get() = SharedMockServer.instance
    private val gson = Gson()
    private lateinit var trpRest: TRPRest
    private var requestCountBefore = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        SharedMockServer.resetQueuedResponses()
        requestCountBefore = server.requestCount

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
        PreferencesOne.pref = FakeSharedPreferences()
        TokenManagerTestSupport.reset()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        TokenManagerTestSupport.reset()
        SharedMockServer.drainRecordedRequests()
    }

    private fun freshToken() = Token().apply {
        idToken = "abc"
        tokenType = "Bearer"
        refreshToken = "refresh-abc"
        expiresIn = 3600
    }

    private fun configListBody(mapboxAccessToken: String? = "mapbox-token", googlePlacesApiKey: String? = "places-key"): String {
        val json = com.google.gson.JsonObject()
        json.addProperty("status", 200)
        json.addProperty("success", true)
        json.addProperty("message", "")

        val dataObject = com.google.gson.JsonObject()
        dataObject.addProperty("mapboxAccessToken", mapboxAccessToken)
        dataObject.addProperty("googlePlacesApiKey", googlePlacesApiKey)
        json.add("data", dataObject)
        return json.toString()
    }

    private fun refreshTokenBody(newIdToken: String): String {
        val response = RefreshTokenResponse().apply {
            success = true
            status = 200
            data = Token().apply {
                idToken = newIdToken
                tokenType = "Bearer"
                refreshToken = "refresh-new"
                expiresIn = 3600
            }
        }
        return gson.toJson(response)
    }

    @Test
    fun testFreshTokenSkipsRefreshAndSendsAuthorizationHeader() {
        TokenManager.tokenReceived(freshToken())

        server.enqueue(MockResponse().setResponseCode(200).setBody(configListBody()))

        val latch = CountDownLatch(1)
        var result: ConfigListResponse? = null
        trpRest.getConfigList(success = { result = it; latch.countDown() }, error = { latch.countDown() })

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertNotNull(result)

        val request = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(request)
        assertTrue(request!!.path!!.startsWith("/misc/config-list"))
        assertEquals("Bearer abc", request.getHeader("Authorization"))
        assertEquals("test-api-key", request.getHeader("x-api-key"))

        assertEquals(1, server.requestCount - requestCountBefore)
    }

    @Test
    fun testExpiredTokenRefreshesBeforeConfigList() {
        TokenManager.tokenReceived(
            Token().apply {
                idToken = "stale"
                tokenType = "Bearer"
                refreshToken = "refresh-stale"
                expiresIn = 3600
            }
        )
        PreferencesOne.setLong(
            PreferencesOne.Keys.USER_LOGIN_TIME,
            System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2)
        )
        TokenManagerTestSupport.forgetCachedFields()

        server.enqueue(MockResponse().setResponseCode(200).setBody(refreshTokenBody("fresh-after-refresh")))
        server.enqueue(MockResponse().setResponseCode(200).setBody(configListBody()))

        val latch = CountDownLatch(1)
        var result: ConfigListResponse? = null
        trpRest.getConfigList(success = { result = it; latch.countDown() }, error = { latch.countDown() })

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertNotNull(result)

        val refreshRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(refreshRequest)
        assertTrue(refreshRequest!!.path!!.startsWith("/auth/refresh-token"))

        val configRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(configRequest)
        assertTrue(configRequest!!.path!!.startsWith("/misc/config-list"))
        assertEquals("Bearer fresh-after-refresh", configRequest.getHeader("Authorization"))

        assertEquals(2, server.requestCount - requestCountBefore)
    }

    @Test
    fun testNoStoredTokenSendsRequestWithoutAuthorizationHeader() {
        TokenManager.clear()

        server.enqueue(MockResponse().setResponseCode(200).setBody(configListBody()))

        val latch = CountDownLatch(1)
        var result: ConfigListResponse? = null
        var error: Throwable? = null
        trpRest.getConfigList(
            success = { result = it; latch.countDown() },
            error = { error = it; latch.countDown() }
        )

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertNotNull(result)
        assertNull(error)

        val request = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(request)
        assertNull(request!!.getHeader("Authorization"))
        assertEquals("test-api-key", request.getHeader("x-api-key"))

        assertEquals(1, server.requestCount - requestCountBefore)
    }

    @Test
    fun testConfigListForbiddenInvokesErrorAndKeepsToken() {
        TokenManager.tokenReceived(freshToken())

        server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))

        val latch = CountDownLatch(1)
        var error: Throwable? = null
        var result: ConfigListResponse? = null
        trpRest.getConfigList(
            success = { result = it; latch.countDown() },
            error = { error = it; latch.countDown() }
        )

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertNull(result)
        assertNotNull(error)
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))

        assertNotNull(TokenManager.token)
        assertEquals("abc", TokenManager.token?.idToken)
        assertEquals(1, server.requestCount - requestCountBefore)
    }

    @Test
    fun testConfigListWithEmptyKeysStillSucceedsAndKeepsToken() {
        TokenManager.tokenReceived(freshToken())

        server.enqueue(MockResponse().setResponseCode(200).setBody(configListBody(mapboxAccessToken = "", googlePlacesApiKey = "")))

        val latch = CountDownLatch(1)
        var result: ConfigListResponse? = null
        var error: Throwable? = null
        trpRest.getConfigList(
            success = { result = it; latch.countDown() },
            error = { error = it; latch.countDown() }
        )

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertNotNull(result)
        assertNull(error)
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("", result?.data?.mapboxAccessToken)
        assertEquals("", result?.data?.googlePlacesApiKey)

        assertNotNull(TokenManager.token)
        assertFalse(TokenManager.token?.idToken.isNullOrEmpty())
    }
}
