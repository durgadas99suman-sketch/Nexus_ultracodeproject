package com.example

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** Tiny loopback HTTP server for provider tests (JDK built-in; no extra test dependency, no real network). */
object HttpTestSupport {
    fun <T> withServer(handler: (HttpExchange) -> Unit, block: (baseUrl: String) -> T): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            try {
                handler(ex)
            } catch (_: Throwable) {
                // a client that hung up mid-response is expected in these tests
            } finally {
                runCatching { ex.close() }
            }
        }
        // daemon threads: a deliberately "stuck" handler must never keep the test JVM alive
        server.executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        server.start()
        try {
            return block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    fun HttpExchange.respondJson(code: Int, body: String) {
        val bytes = body.toByteArray()
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(code, bytes.size.toLong())
        responseBody.write(bytes)
    }
}
