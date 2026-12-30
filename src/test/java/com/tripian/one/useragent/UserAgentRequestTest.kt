package com.tripian.one.useragent

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Verifies the User-Agent on the requests a server actually receives from a newly started host app. */
@OptIn(ExperimentalCoroutinesApi::class)
class UserAgentRequestTest {

    private val legacy = "TRPCoreKit-Android (com.example.host/6.0.3; Build/162; Android/14; Google Pixel 8)"

    private lateinit var server: MockWebServer
    private val uncaught = LinkedBlockingQueue<Throwable>()
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        server = MockWebServer().apply { start() }
        uncaught.clear()
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.add(e) }
    }

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        server.shutdown()
        Dispatchers.resetMain()
    }

    private fun installed(versionName: String?) = Callable {
        PackageInfo().also {
            it.versionName = versionName
            @Suppress("DEPRECATION")
            it.versionCode = 162
        }
    }

    private fun enqueueConfigList() = server.enqueue(
        MockResponse().setBody("""{"status":200,"success":true,"data":{"mapboxAccessToken":"m"}}""")
    )

    private fun enqueueRefresh() = server.enqueue(
        MockResponse().setBody(
            """{"status":200,"success":true,"data":{"idToken":"renewed","tokenType":"Bearer","refreshToken":"r2","expiresIn":3600}}"""
        )
    )

    private fun call(
        sdkVersion: String? = null,
        constructorArguments: Int = 5,
        session: String = "none",
        packageInfo: Callable<PackageInfo> = installed("6.0.3"),
        manufacturer: String = "Google",
        model: String = "Pixel 8",
    ): Map<String, String?> = DeviceBuild.with(manufacturer, model, "14") {
        FreshSdkClassLoader().configListCall(
            HostContext(packageInfo), server.url("/").toString(), constructorArguments, sdkVersion, session
        )
    }

    private fun received(): RecordedRequest =
        requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "no request reached the server" }

    private fun userAgentOfConfigList(result: Map<String, String?>): String {
        assertEquals(result["error"], "success", result["outcome"])
        val request = received()
        assertTrue(request.path!!.startsWith("/misc/config-list"))
        assertEquals(1, request.headers.values("User-Agent").size)
        return request.getHeader("User-Agent")!!
    }

    @Test
    fun withoutSdkVersionTheUserAgentIsTheOneOfRelease1413() {
        val cases = listOf(4 to null, 5 to null, 5 to "", 5 to " \t\r\n ")
        cases.forEach { (arguments, version) ->
            enqueueConfigList()
            val userAgent = userAgentOfConfigList(call(sdkVersion = version, constructorArguments = arguments))
            assertEquals("$arguments arguments, version '$version'", legacy, userAgent)
        }
    }

    @Test
    fun sdkVersionIsInsertedBeforeTheClosingParenthesis() {
        enqueueConfigList()

        val userAgent = userAgentOfConfigList(call(sdkVersion = "1.0.10"))

        assertEquals(legacy.removeSuffix(")") + "; SDK/1.0.10)", userAgent)
    }

    @Test
    fun hostileSdkVersionsNeverBreakTheRequest() {
        val versions = listOf(
            "1.0 beta 2",
            "1.0\r\nX-Injected: yes",
            "1.0\u0000\u007F\t2",
            "1.0-🚀-sürüm-版",
            "\uD800",
            "9".repeat(8_000),
        )
        versions.forEach { version ->
            enqueueConfigList()
            val result = call(sdkVersion = version)
            assertEquals(result["error"], "success", result["outcome"])
            val request = received()
            val userAgent = request.getHeader("User-Agent")!!
            assertTrue(userAgent.startsWith(legacy.removeSuffix(")") + "; SDK/"))
            assertTrue(userAgent.removePrefix(legacy.removeSuffix(")") + "; SDK/").removeSuffix(")").matches(Regex("[A-Za-z0-9._-]+")))
            assertNull(request.getHeader("X-Injected"))
        }
        assertNull(uncaught.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun missingVersionNameIsReportedAsZero() {
        enqueueConfigList()

        val userAgent = userAgentOfConfigList(call(sdkVersion = "1.0.10", packageInfo = installed(null)))

        assertEquals(
            "TRPCoreKit-Android (com.example.host/0; Build/162; Android/14; Google Pixel 8; SDK/1.0.10)",
            userAgent,
        )
    }

    @Test
    fun unknownPackageIsReportedAsVersionZeroAndBuildZero() {
        enqueueConfigList()

        val userAgent = userAgentOfConfigList(
            call(packageInfo = { throw PackageManager.NameNotFoundException() })
        )

        assertEquals("TRPCoreKit-Android (com.example.host/0; Build/0; Android/14; Google Pixel 8)", userAgent)
    }

    @Test
    fun freshSessionSendsTheUserAgentWithoutRefreshing() {
        enqueueConfigList()

        val result = call(sdkVersion = "1.0.10", session = "fresh")

        assertEquals(result["error"], "success", result["outcome"])
        val request = received()
        assertEquals("Bearer stored", request.getHeader("Authorization"))
        assertEquals(legacy.removeSuffix(")") + "; SDK/1.0.10)", request.getHeader("User-Agent"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun expiredSessionSendsTheUserAgentOnRefreshAndConfigList() {
        enqueueRefresh()
        enqueueConfigList()

        val result = call(sdkVersion = "1.0.10", session = "expired")

        assertEquals(result["error"], "success", result["outcome"])
        val refresh = received()
        val configList = received()
        assertTrue(refresh.path!!.startsWith("/auth/refresh-token"))
        assertTrue(configList.path!!.startsWith("/misc/config-list"))
        assertEquals("Bearer renewed", configList.getHeader("Authorization"))
        listOf(refresh, configList).forEach {
            assertEquals(legacy.removeSuffix(")") + "; SDK/1.0.10)", it.getHeader("User-Agent"))
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun rejectedConfigListForcesARefreshAndRetriesWithTheSameUserAgent() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("{}"))
        enqueueRefresh()
        enqueueConfigList()

        val result = call(sdkVersion = "1.0.10", session = "fresh")

        assertEquals(result["error"], "success", result["outcome"])
        val requests = List(3) { received() }
        assertEquals(
            listOf("/misc/config-list", "/auth/refresh-token", "/misc/config-list"),
            requests.map { it.requestUrl!!.encodedPath },
        )
        assertEquals("Bearer stored", requests[0].getHeader("Authorization"))
        assertEquals("Bearer renewed", requests[2].getHeader("Authorization"))
        requests.forEach {
            assertEquals(legacy.removeSuffix(")") + "; SDK/1.0.10)", it.getHeader("User-Agent"))
        }
    }

    private fun assertRequestGoesOut(result: Map<String, String?>) {
        val crash = uncaught.poll(2, TimeUnit.SECONDS)
        assertEquals(
            "error callback: ${result["error"]}; uncaught on a background thread: $crash; requests received: ${server.requestCount}",
            Triple("success", null, 1),
            Triple(result["outcome"], crash?.javaClass?.simpleName, server.requestCount),
        )
    }

    @Test
    fun nonAsciiVersionNameDoesNotBreakTheRequestWithoutSdkVersion() {
        enqueueConfigList()
        assertRequestGoesOut(call(packageInfo = installed("6.0.3-sürüm")))
    }

    @Test
    fun nonAsciiVersionNameDoesNotBreakTheRequestWithSdkVersion() {
        enqueueConfigList()
        assertRequestGoesOut(call(sdkVersion = "1.0.10", packageInfo = installed("6.0.3-sürüm")))
    }

    @Test
    fun nonAsciiDeviceModelDoesNotBreakTheRequestWithoutSdkVersion() {
        enqueueConfigList()
        assertRequestGoesOut(call(manufacturer = "小米", model = "Redmi Note"))
    }

    @Test
    fun nonAsciiDeviceModelDoesNotBreakTheRequestWithSdkVersion() {
        enqueueConfigList()
        assertRequestGoesOut(call(sdkVersion = "1.0.10", manufacturer = "小米", model = "Redmi Note"))
    }
}
