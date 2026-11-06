package com.tripian.one

/**
 * Resets [TokenManager]'s private singleton state via reflection so tests do
 * not leak cached tokens, login times or refresh-failure counters into each other.
 */
object TokenManagerTestSupport {

    private fun field(name: String) =
        TokenManager::class.java.getDeclaredField(name).apply { isAccessible = true }

    fun reset() {
        field("token").set(TokenManager, null)
        field("loginTime").set(TokenManager, 0L)
        field("consecutiveRefreshFailures").set(TokenManager, 0)
        field("lastRefreshFailureTime").set(TokenManager, 0L)
    }

    /** Forces the next read of `token`/`loginTime` to go through their getters again. */
    fun forgetCachedFields() {
        field("token").set(TokenManager, null)
        field("loginTime").set(TokenManager, 0L)
    }

    fun rawLoginTime(): Long = field("loginTime").get(TokenManager) as Long

    fun consecutiveRefreshFailures(): Int = field("consecutiveRefreshFailures").get(TokenManager) as Int

    fun lastRefreshFailureTime(): Long = field("lastRefreshFailureTime").get(TokenManager) as Long

    fun setLastRefreshFailureTime(value: Long) {
        field("lastRefreshFailureTime").set(TokenManager, value)
    }
}
