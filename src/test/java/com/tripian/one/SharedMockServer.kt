package com.tripian.one

import okhttp3.mockwebserver.MockWebServer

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
}
