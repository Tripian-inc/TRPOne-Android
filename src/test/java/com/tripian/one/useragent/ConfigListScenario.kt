package com.tripian.one.useragent

import android.content.Context
import com.google.gson.Gson
import com.tripian.one.TRPRest
import com.tripian.one.TokenManager
import com.tripian.one.api.users.model.Device
import com.tripian.one.api.users.model.Token
import com.tripian.one.util.PreferencesOne
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * What a host app does on start: build [TRPRest] with a stored session ("fresh", "expired" or
 * "none") and fetch the config list. Run through [FreshSdkClassLoader].
 */
class ConfigListScenario(
    private val context: Context,
    private val url: String,
    private val constructorArguments: Int,
    private val sdkVersion: String?,
    private val storedSession: String,
) : Callable<Map<String, String?>> {

    override fun call(): Map<String, String?> {
        val device = Device(deviceId = "device-id", bundleId = "com.example.host", osVersion = "14", deviceOs = "android")
        val rest = if (constructorArguments == 4) {
            TRPRest(context, url, "test-api-key", device)
        } else {
            TRPRest(context, url, "test-api-key", device, sdkVersion)
        }
        storeSession()

        val latch = CountDownLatch(1)
        var outcome = "timeout"
        var failure: String? = null
        rest.getConfigList(
            success = { outcome = "success"; latch.countDown() },
            error = { outcome = "error"; failure = it.toString(); latch.countDown() },
        )
        latch.await(10, TimeUnit.SECONDS)

        return mapOf("outcome" to outcome, "error" to failure, "idToken" to TokenManager.token?.idToken)
    }

    private fun storeSession() {
        if (storedSession == "none") return
        val token = Token().apply {
            idToken = "stored"
            tokenType = "Bearer"
            refreshToken = "refresh-stored"
            expiresIn = 3600
        }
        val age = if (storedSession == "expired") TimeUnit.HOURS.toMillis(2) else 0L
        PreferencesOne.setString(PreferencesOne.Keys.USER_LOGIN, Gson().toJson(token))
        PreferencesOne.setLong(PreferencesOne.Keys.USER_LOGIN_TIME, System.currentTimeMillis() - age)
    }
}
