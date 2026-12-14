package com.jm.sillydroid.data.runtime

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Test

class HealthProbeTest {
    @Test
    fun `a registered Node PID cannot survive reassignment or a different launch`() {
        val key = newLaunchId()
        val identity = "node:456:789"
        val record = "$identity:${launchProof(key, identity)}"
        val stat = "456 (Node worker) S " + "0 ".repeat(18)
        assertEquals(456, verifiedNodePid(record, key) { stat + "789 0" })
        assertEquals(null, verifiedNodePid(record, key) { stat + "790 0" })
        assertEquals(null, verifiedNodePid(record, newLaunchId()) { error("untrusted PID") })
        assertEquals(null, verifiedNodePid(record.replace("456:", "123:"), key) { error("untrusted PID") })
    }

    @Test
    fun `launch proof uses hmac sha256 over utf8 challenge`() {
        assertEquals(
            "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8",
            launchProof("key", "The quick brown fox jumps over the lazy dog")
        )
        assertTrue(isValidLaunchId(newLaunchId()))
        assertFalse(isValidLaunchId("ABC"))
    }

    @Test
    fun `variant probe rejects unrelated responses and accepts marked authentication challenges`() {
        val secret = "ab".repeat(32)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/foreign") { exchange ->
            exchange.sendResponseHeaders(401, -1)
            exchange.close()
        }
        server.createContext("/owned") { exchange ->
            exchange.responseHeaders.add("X-SillyDroid-Variant", "r6")
            exchange.responseHeaders.add("X-SillyDroid-Launch", launchProof(secret, exchange.requestHeaders.getFirst("X-SillyDroid-Challenge")))
            exchange.sendResponseHeaders(401, -1)
            exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            assertFalse(HealthProbe.isReady("$base/foreign", requireVariant = true, launchId = secret))
            assertFalse(HealthProbe.isReady("$base/owned", requireVariant = true, launchId = "cd".repeat(32)))
            assertFalse(HealthProbe.isReady("$base/owned", requireVariant = true))
            assertTrue(HealthProbe.isReady("$base/owned", requireVariant = true, launchId = secret))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `http responses including authentication and old server fallback are alive`() = runBlocking {
        for (status in listOf(204, 401, 404, 500)) {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/_st/ready") { exchange ->
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
            }
            server.start()
            try {
                assertTrue(HealthProbe.awaitReady("http://127.0.0.1:${server.address.port}/_st/ready"))
            } finally {
                server.stop(0)
            }
        }
    }

    @Test
    fun `cancellation does not wait for blocked http response`() = runBlocking {
        val requestReceived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/_st/ready") { exchange ->
            requestReceived.countDown()
            try {
                releaseResponse.await(5, TimeUnit.SECONDS)
                exchange.sendResponseHeaders(204, -1)
            } finally {
                exchange.close()
            }
        }
        server.start()
        try {
            val job = launch(Dispatchers.Default) {
                HealthProbe.awaitReady("http://127.0.0.1:${server.address.port}/_st/ready")
            }
            assertTrue(requestReceived.await(3, TimeUnit.SECONDS))
            withTimeout(2_000) { job.cancelAndJoin() }
        } finally {
            releaseResponse.countDown()
            server.stop(0)
        }
    }
}
