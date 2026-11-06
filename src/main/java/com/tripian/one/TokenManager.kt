package com.tripian.one

import com.google.gson.Gson
import com.tripian.one.api.users.TUsers
import com.tripian.one.api.users.model.RefreshTokenResponse
import com.tripian.one.api.users.model.Token
import com.tripian.one.util.PreferencesOne
import com.tripian.one.api.users.model.LightLoginRequest
import com.tripian.one.network.TConfig
import com.tripian.one.util.TLogger
import com.tripian.one.util.exception.TokenFailException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException

object TokenManager {
    private val users: TUsers by lazy { TUsers() }

    private val gson = Gson()

    // Ardışık hata sayacı
    private var consecutiveRefreshFailures = 0

    // Son hata zamanı (bekleme kontrolü için)
    private var lastRefreshFailureTime = 0L

    // Bekleme süresi (ms)
    private const val REFRESH_RETRY_DELAY = 5000L

    // Max ardışık hata sayısı
    private const val MAX_CONSECUTIVE_FAILURES = 2

    private const val EXPIRY_MARGIN_SECONDS = 40

    // Concurrent request senkronizasyonu için Mutex
    private val refreshMutex = Mutex()

    private var loginTime: Long = 0L
        get() {
            if (field == 0L) {
                val time = PreferencesOne.getLong(PreferencesOne.Keys.USER_LOGIN_TIME, 0L)

                field = time
            }

            return field
        }

    var token: Token? = null
        get() {
            if (field == null) {
                field = storedToken()
            }

            return field
        }
        set(value) {
            field = value

            if (value != null) {
                val receivedAt = System.currentTimeMillis()
                // Save to device
                PreferencesOne.setString(PreferencesOne.Keys.USER_LOGIN, gson.toJson(value))
                PreferencesOne.setLong(PreferencesOne.Keys.USER_LOGIN_TIME, receivedAt)
                loginTime = receivedAt

                // This pref data used UserBasePresenter class for header
                value.idToken?.let { PreferencesOne.setString(PreferencesOne.Keys.ACCESS_TOKEN, it) }
                value.refreshToken?.let { PreferencesOne.setString(PreferencesOne.Keys.REFRESH_TOKEN, it) }
                value.tokenType?.let { PreferencesOne.setString(PreferencesOne.Keys.TOKEN_TYPE, it) }
            } else {
                PreferencesOne.deleteKey(PreferencesOne.Keys.USER_LOGIN)
                PreferencesOne.deleteKey(PreferencesOne.Keys.USER_LOGIN_TIME)
                loginTime = 0L
            }
        }

    /** Restores the persisted session without touching its stored login time. */
    private fun storedToken(): Token? {
        val infoJson = PreferencesOne.getString(PreferencesOne.Keys.USER_LOGIN)

        return if (infoJson.isNullOrEmpty()) null else gson.fromJson(infoJson, Token::class.java)
    }

    private fun isAccessTokenExpired(): Boolean {
        TLogger.log("TokenManager.isRefreshTokenExpired idToken: ${token?.idToken}")
        TLogger.log("TokenManager.isRefreshTokenExpired refreshToken: ${token?.refreshToken}")
        TLogger.log("TokenManager.isRefreshTokenExpired refreshTokenExpiresAt: ${token?.expiresIn}")

        // Check for null first before accessing
        if (token == null || token?.expiresIn == null) {
            return true
        }

        val elapsedSeconds = (System.currentTimeMillis() - loginTime) / 1000
        val isExpired = elapsedSeconds >= token!!.expiresIn!! - EXPIRY_MARGIN_SECONDS
        TLogger.log("TokenManager.isRefreshTokenExpired isExpired: $isExpired")
        return isExpired
    }

    suspend fun checkToken(forceRefresh: Boolean = false) {
        // Token info control
        TLogger.log("TokenManager.checkToken started (forceRefresh=$forceRefresh)")

        if (forceRefresh || isAccessTokenExpired()) {
            // refreshToken yoksa API çağrısı yapma
            if (token?.refreshToken.isNullOrEmpty()) {
                TLogger.log("TokenManager.checkToken - No refresh token available, skipping refresh")
                return
            }

            // forceRefresh path icin staleIdToken'i lock'tan once yakala:
            // baska bir concurrent istek bizden once refresh ettiyse idToken
            // degisir ve tekrar refresh atmayiz.
            val staleIdToken = token?.idToken

            // Mutex ile senkronize et - concurrent request'lerde tek refresh
            refreshMutex.withLock {
                // Double-check: Mutex beklerken baska thread refresh yapmis olabilir
                val alreadyRefreshed = if (forceRefresh) {
                    token?.idToken != staleIdToken
                } else {
                    !isAccessTokenExpired()
                }
                if (alreadyRefreshed) {
                    TLogger.log("TokenManager.checkToken - Token already refreshed by another request")
                    return
                }

                // Son hatadan sonra bekleme kontrolü
                val timeSinceLastFailure = System.currentTimeMillis() - lastRefreshFailureTime
                if (lastRefreshFailureTime > 0 && timeSinceLastFailure < REFRESH_RETRY_DELAY) {
                    val waitTime = REFRESH_RETRY_DELAY - timeSinceLastFailure
                    TLogger.log("TokenManager.checkToken - Waiting ${waitTime}ms before retry")
                    delay(waitTime)
                }

                val res = refreshToken()
                val refreshed = res.getOrNull()?.data

                val current = token
                when {
                    refreshed == null -> {
                        TLogger.log("TokenManager.checkToken refreshToken fail")
                        handleRefreshFailure(res.exceptionOrNull() ?: TokenFailException("RefreshToken returned no token"))
                    }
                    current == null -> {
                        TLogger.log("TokenManager.checkToken - Session ended during refresh, discarding refreshed token")
                    }
                    else -> {
                        TLogger.log("TokenManager.checkToken refreshToken success")
                        token = refreshed.keepingSessionFieldsOf(current)
                        consecutiveRefreshFailures = 0
                        lastRefreshFailureTime = 0L
                    }
                }
            }
        }

        TLogger.log("TokenManager.checkToken ended")
    }

    /**
     * Decides what a failed refresh means for the session: a 401/403 clears it, any other HTTP error
     * counts toward the automatic light login, and a non-HTTP failure, such as a network error or a
     * response without a token, is rethrown without touching the session or the failure counter.
     */
    private suspend fun handleRefreshFailure(failure: Throwable) {
        if (isFatalAuthError(failure)) {
            TLogger.log("TokenManager.checkToken - Fatal auth error (401/403), clearing token")
            clear()
            throw TokenFailException("Token invalid: ${failure.message}")
        }

        if (failure !is HttpException) {
            throw failure
        }

        consecutiveRefreshFailures++
        lastRefreshFailureTime = System.currentTimeMillis()

        if (consecutiveRefreshFailures >= MAX_CONSECUTIVE_FAILURES) {
            TLogger.log("TokenManager.checkToken - Max failures reached, performing auto lightLogin")
            performAutoLightLogin()
            return
        }

        throw failure
    }

    /** Fills a refreshed token's refresh token and token type from [previous] when the response omits them. */
    private fun Token.keepingSessionFieldsOf(previous: Token?): Token = apply {
        if (refreshToken.isNullOrBlank()) refreshToken = previous?.refreshToken
        if (tokenType.isNullOrBlank()) tokenType = previous?.tokenType
    }

    suspend fun refreshToken(): Result<RefreshTokenResponse> {
        return runCatching { users.refreshToken(token?.refreshToken) }
    }

    /**
     * 401 veya 403 hatasi olup olmadigini kontrol eder.
     * Bu hatalar token'in gecersiz oldugunu gosterir ve retry yapilmamalidir.
     */
    private fun isFatalAuthError(exception: Throwable): Boolean {
        if (exception is HttpException) {
            return exception.code() == 401 || exception.code() == 403
        }
        return false
    }

    private fun isClientRejection(exception: Throwable): Boolean =
        exception is HttpException && exception.code() in 400..499

    /**
     * Replaces the session with a device guest session. The current session is cleared only when
     * the backend rejects the light login with an HTTP 4xx; other failures leave it in place.
     */
    private suspend fun performAutoLightLogin() {
        TLogger.log("TokenManager.performAutoLightLogin started")

        try {
            val deviceId = TConfig.device.deviceId
            val uniqueId = "$deviceId@tripianguest.com"

            val request = LightLoginRequest().apply {
                this.uniqueId = uniqueId
                this.device = TConfig.device
            }

            val response = users.lightLogin(request)

            // Token'ı güncelle
            tokenReceived(response.data)

            // Sayaçları sıfırla
            consecutiveRefreshFailures = 0
            lastRefreshFailureTime = 0L

            TLogger.log("TokenManager.performAutoLightLogin success")
        } catch (e: Exception) {
            TLogger.log("TokenManager.performAutoLightLogin failed: ${e.message}")
            consecutiveRefreshFailures = 0
            if (isClientRejection(e)) {
                clear()
            }
            throw TokenFailException("Auto lightLogin failed: ${e.message}")
        }
    }

    fun clear() {
        TLogger.log("token cleared")
        token = null
    }

    fun headerToken() = token?.idToken?.let { "${token?.tokenType} ${token?.idToken}" } ?: run { null }

    fun tokenReceived(data: Token?) {
        token = data
    }
}