package com.tripian.one

import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import java.util.concurrent.TimeUnit

/**
 * [TokenManager] caches its internal Retrofit service behind a `by lazy`,
 * binding it to whatever base URL is active the first time any test touches
 * it. All tests therefore share a single [MockWebServer] instance for the
 * lifetime of the JVM so that cached binding never points at a server that a
 * previous test already shut down.
 */
object SharedMockServer {
    val instance: MockWebServer by lazy {
        MockWebServer().apply { start() }
    }

    /**
     * Discards any requests a failing or timing-out test left unconsumed so the
     * next test starts from an empty request queue.
     */
    fun drainRecordedRequests() {
        while (instance.takeRequest(50, TimeUnit.MILLISECONDS) != null) {
        }
    }

    /** Replaces the dispatcher so a previous test's unconsumed enqueued responses cannot leak into the next test. */
    fun resetQueuedResponses() {
        instance.dispatcher = QueueDispatcher()
    }
}
