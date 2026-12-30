package com.tripian.one

import com.google.gson.Gson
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Covers [TokenManager] expiry: a restored token whose login time lies further back than its
 * lifetime is treated as expired, and reading the restored token keeps the persisted login time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TokenExpiryTest {

    private val server: MockWebServer get() = SharedMockServer.instance
    private val gson = Gson()
    private lateinit var trpRest: TRPRest
    private lateinit var fakePrefs: FakeSharedPreferences

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        SharedMockServer.resetQueuedResponses()

        fakePrefs = FakeSharedPreferences()
        val fakeContext = FakeContext(fakePrefs)
        TConfig.appContext = fakeContext
        PreferencesOne.pref = fakePrefs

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
        PreferencesOne.pref = fakePrefs
        TokenManagerTestSupport.reset()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        TokenManagerTestSupport.reset()
        SharedMockServer.drainRecordedRequests()
    }

    private fun storeColdStartToken(expiresIn: Int, loginTimeMillisAgo: Long) {
        val token = Token().apply {
            idToken = "cold-start-token"
            tokenType = "Bearer"
            refreshToken = "cold-start-refresh"
            this.expiresIn = expiresIn
        }
        PreferencesOne.setString(PreferencesOne.Keys.USER_LOGIN, gson.toJson(token))
        PreferencesOne.setLong(
            PreferencesOne.Keys.USER_LOGIN_TIME,
            System.currentTimeMillis() - loginTimeMillisAgo
        )
        TokenManagerTestSupport.forgetCachedFields()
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
    fun testTokenRestoredFromPrefsPastExpiryTriggersRefreshBeforeConfigList() {
        storeColdStartToken(expiresIn = 3600, loginTimeMillisAgo = TimeUnit.HOURS.toMillis(2))

        server.enqueue(MockResponse().setResponseCode(200).setBody(refreshTokenBody("refreshed-after-cold-start")))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"status":200,"success":true,"message":"","data":{"mapboxAccessToken":"x","googlePlacesApiKey":"y"}}"""
            )
        )

        val latch = CountDownLatch(1)
        trpRest.getConfigList(success = { latch.countDown() }, error = { latch.countDown() })

        assertTrue(latch.await(5, TimeUnit.SECONDS))

        val refreshRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(refreshRequest)
        assertTrue(refreshRequest!!.path!!.startsWith("/auth/refresh-token"))

        val configRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(configRequest)
        assertEquals("Bearer refreshed-after-cold-start", configRequest!!.getHeader("Authorization"))
    }

    @Test
    fun testRestoringTokenFromPrefsDoesNotRewriteLoginTime() {
        val loginTimeMillisAgo = TimeUnit.HOURS.toMillis(2)
        storeColdStartToken(expiresIn = 3600, loginTimeMillisAgo = loginTimeMillisAgo)

        val expectedLoginTime = fakePrefs.getLong(PreferencesOne.Keys.USER_LOGIN_TIME, -1L)

        val restoredToken = TokenManager.token
        assertNotNull(restoredToken)
        assertEquals("cold-start-token", restoredToken?.idToken)

        val loginTimeAfterRead = fakePrefs.getLong(PreferencesOne.Keys.USER_LOGIN_TIME, -1L)
        assertEquals(expectedLoginTime, loginTimeAfterRead)
    }
}
