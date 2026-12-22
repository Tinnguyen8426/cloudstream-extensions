package com.subtitlesuite.util

import java.util.concurrent.TimeUnit

/**
 * One shared OkHttp client per distinct read timeout.
 *
 * Every `OkHttpClient` owns a connection pool, a dispatcher executor and thread
 * bookkeeping; building one per subtitle session (or per AI call) leaks threads
 * and memory across episodes on a 1 GB device. The keyed cache is tiny and
 * bounded, and clients are immutable in OkHttp, so sharing is safe.
 */
object SharedHttp {
    private const val MAX_CLIENTS = 4

    private val clients = object : LinkedHashMap<Long, okhttp3.OkHttpClient>(MAX_CLIENTS + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, okhttp3.OkHttpClient>?): Boolean =
            size > MAX_CLIENTS
    }

    @Synchronized
    fun client(readTimeoutSec: Long): okhttp3.OkHttpClient {
        val key = readTimeoutSec.coerceAtLeast(1L)
        clients[key]?.let { return it }
        val built = okhttp3.OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(key, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        clients[key] = built
        return built
    }
}
